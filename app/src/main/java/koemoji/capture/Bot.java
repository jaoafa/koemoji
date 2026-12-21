package koemoji.capture;

import koemoji.Config;
import koemoji.queue.Db;

import java.util.*;
import java.util.concurrent.*;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.UserAudio;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import club.minnced.discord.jdave.interop.JDaveSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Discord 側の処理。自動参加・移動・退出(jaoafa/ChatWatcher 方式)、/register /unregister /join /leave、ユーザーごとの音声取得を担う。認識結果の投稿は {@link Transcripts} が行う。 */
public final class Bot extends ListenerAdapter {
  private static final Logger log = LoggerFactory.getLogger(Bot.class);

  private static final long IDLE_EVICT_MS = 5 * 60_000;

  private final Config c;
  private final Db db;
  private final Map<Long, Handler> handlers = new ConcurrentHashMap<>();
  private final ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
  private volatile JDA jda;
  private volatile Transcripts transcripts;
  private volatile boolean draining;
  private volatile Long e2eGuildId;

  public Bot(Config c, Db db) { this.c = c; this.db = db; }

  public boolean connected() { return jda != null && jda.getStatus() == JDA.Status.CONNECTED; }
  public long activePipelines() { return handlers.values().stream().mapToLong(Handler::size).sum(); }
  public long transcriptInflight() { return transcripts == null ? 0 : transcripts.inflightCount(); }

  /** @return すべてのユーザーの発話を閉じて final を登録できたなら true。失敗はこの drain の結果で、次の drain には持ち越さない */
  public synchronized boolean beginDrain() {
    draining = true;
    boolean succeeded = true;
    for (Handler handler : handlers.values()) succeeded &= handler.drain();
    return succeeded;
  }

  public synchronized void resumeDrain() {
    handlers.values().forEach(Handler::resume);
    draining = false;
  }

  public void start() throws InterruptedException {
    jda = JDABuilder.createLight(c.token(), GatewayIntent.GUILD_VOICE_STATES)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE)
        .setAudioModuleConfig(new AudioModuleConfig().withDaveSessionFactory(new JDaveSessionFactory()))
        .addEventListeners(this).build().awaitReady();
    var guildOnly = net.dv8tion.jda.api.interactions.InteractionContextType.GUILD;
    var admin = DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER);
    jda.updateCommands().addCommands(
        Commands.slash("register", "Enable auto-join and post transcripts in a text channel")
            .addOptions(new OptionData(OptionType.CHANNEL, "channel", "Transcript channel (default: this channel)")
                    .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS), engineOption("ASR engine destination"))
            .setContexts(guildOnly).setDefaultPermissions(admin),
        Commands.slash("unregister", "Disable auto-join and leave the voice channel")
            .addOptions(engineOption("ASR engine destination to remove"))
            .setContexts(guildOnly).setDefaultPermissions(admin),
        Commands.slash("join", "Join a voice channel (default: yours)")
            .addOptions(new OptionData(OptionType.CHANNEL, "channel", "Voice channel to join")
                .setChannelTypes(ChannelType.VOICE, ChannelType.STAGE))
            .setContexts(guildOnly).setDefaultPermissions(admin),
        Commands.slash("leave", "Leave the voice channel")
            .setContexts(guildOnly).setDefaultPermissions(admin)
    ).queue();
    // ChatWatcher はサーバーごとに /chatwatcher を登録していた。koemoji はグローバルコマンドだけを定義するので、古いコマンドを消す
    jda.getGuilds().forEach(g -> g.updateCommands().queue(null, err -> log.warn("could not clear guild commands of {}", g.getId(), err)));
    transcripts = new Transcripts(c, db, id -> jda.getChannelById(MessageChannel.class, id));
    sched.scheduleWithFixedDelay(() -> guard(() -> handlers.values().forEach(Handler::tick)), 100, 100, TimeUnit.MILLISECONDS);
    sched.scheduleWithFixedDelay(() -> guard(transcripts::apply), 250, 250, TimeUnit.MILLISECONDS);
    rejoinAfterRestart();
    c.e2e().ifPresent(this::startE2e);
    log.info("bot ready as {}", jda.getSelfUser().getName());
  }

  private OptionData engineOption(String description) {
    var option = new OptionData(OptionType.STRING, "engine", description, false);
    c.engines().stream().distinct().forEach(engine -> option.addChoice(engine, engine));
    return option;
  }

  private static void guard(Runnable r) { try { r.run(); } catch (Throwable t) { log.warn("tick failed", t); } }

  @Override public void onSlashCommandInteraction(SlashCommandInteractionEvent e) {
    Guild g = e.getGuild();
    if (g == null) return;
    if (draining) { e.reply("The bot is updating; try again shortly.").setEphemeral(true).queue(); return; }
    switch (e.getName()) {
      case "register" -> {
        var opt = e.getOption("channel");
        var selected = opt != null ? opt.getAsChannel() : e.getGuildChannel();
        var bot = g.getSelfMember();
        var engine = e.getOption("engine");
        if (!(selected instanceof GuildMessageChannel channel)
            || !tryRegister(db, g.getIdLong(), channel.getIdLong(), channel.getGuild().getIdLong(),
                bot.hasPermission(channel, Permission.VIEW_CHANNEL),
                bot.hasPermission(channel, Permission.MESSAGE_SEND), engine == null ? null : engine.getAsString())) {
          e.reply("The bot must be able to view and send messages in that text channel.").setEphemeral(true).queue();
          return;
        }
        String target = engine == null ? "the default destination" : "engine `" + engine.getAsString() + "`";
        e.reply("Registered " + target + " for <#" + channel.getId() + ">; the bot now joins voice channels automatically.").queue();
      }
      case "unregister" -> {
        var engine = e.getOption("engine");
        unregisterRoute(g, engine == null ? null : engine.getAsString());
        e.reply(engine == null ? "Unregistered all destinations." : "Unregistered engine `" + engine.getAsString() + "`.").queue();
      }
      case "join" -> {
        if (!db.hasRoutes(g.getIdLong())) { e.reply("Run /register first.").setEphemeral(true).queue(); return; }
        var opt = e.getOption("channel");
        var vs = e.getMember() == null ? null : e.getMember().getVoiceState();
        AudioChannel target = opt != null ? opt.getAsChannel().asAudioChannel() : vs == null ? null : vs.getChannel();
        if (target == null) { e.reply("Join a voice channel or specify one.").setEphemeral(true).queue(); return; }
        try {
          connect(g, target);
          e.reply("Joined " + target.getAsMention()).queue();
        } catch (Exception ex) {
          log.warn("join failed", ex);
          e.reply("Failed to join: " + ex.getMessage()).setEphemeral(true).queue();
        }
      }
      case "leave" -> {
        if (!g.getAudioManager().isConnected()) { e.reply("Not in a voice channel.").setEphemeral(true).queue(); return; }
        disconnect(g);
        e.reply("Left.").queue();
      }
      default -> {}
    }
  }

  /** /register と E2E の起動時の登録が共有する。engine が null なら既定の投稿先。 */
  private static void registerRoute(Db db, long guildId, long channelId, String engine) {
    if (engine == null) db.register(guildId, channelId);
    else db.register(guildId, engine, channelId);
  }

  /** /register の判定と登録。投稿先として使えないチャンネルでは何も登録せず false を返す。 */
  static boolean tryRegister(Db db, long guildId, long channelId, long channelGuildId, boolean canView, boolean canSend, String engine) {
    if (!canRegisterChannel(guildId, channelGuildId, canView, canSend)) return false;
    registerRoute(db, guildId, channelId, engine);
    return true;
  }

  /** /unregister と E2E の終了時の登録解除が共有する。投稿先が 1 つも残らなければ退出する。 */
  private void unregisterRoute(Guild g, String engine) {
    if (engine == null) db.unregister(g.getIdLong());
    else db.unregister(g.getIdLong(), engine);
    if (!db.hasRoutes(g.getIdLong())) disconnect(g);
  }

  static boolean canRegisterChannel(long guildId, long channelGuildId, boolean canView, boolean canSend) {
    return guildId == channelGuildId && canView && canSend;
  }

  private void connect(Guild g, AudioChannel ch) {
    if (!db.hasRoutes(g.getIdLong())) return;
    Handler h = handlers.computeIfAbsent(g.getIdLong(), id -> new Handler(g));
    g.getAudioManager().setReceivingHandler(h);
    g.getAudioManager().openAudioConnection(ch);
  }

  private void disconnect(Guild g) {
    g.getAudioManager().closeAudioConnection();
    g.getAudioManager().setReceivingHandler(null);
    Handler h = handlers.remove(g.getIdLong());
    if (h != null) h.close();
  }

  private static long humans(AudioChannel ch) {
    return ch.getMembers().stream().filter(m -> !m.getUser().isBot()).count();
  }

  private static boolean isAfk(AudioChannel ch) {
    var afk = ch.getGuild().getAfkChannel();
    return afk != null && afk.getIdLong() == ch.getIdLong();
  }

  record Candidate(long channelId, long humans, boolean afk) {}

  /** 起動時の参加先を決める。人間のいる AFK 以外の VC のうち人間が最多のもの。同数なら channelId が小さいもの。 */
  static OptionalLong pickStartupChannel(Collection<Candidate> candidates) {
    return candidates.stream()
        .filter(k -> !k.afk() && k.humans() > 0)
        .min(Comparator.comparingLong(Candidate::humans).reversed().thenComparingLong(Candidate::channelId))
        .map(k -> OptionalLong.of(k.channelId()))
        .orElse(OptionalLong.empty());
  }

  /** 再起動で切れた接続の代わりに、登録済みのサーバーごとに人間の最も多い VC へ参加する。 */
  private void rejoinAfterRestart() {
    if (draining) return;
    for (Guild g : jda.getGuilds()) {
      try {
        if (!db.hasRoutes(g.getIdLong()) || g.getAudioManager().isConnected()) continue;
        var channels = new ArrayList<AudioChannel>(g.getVoiceChannels());
        channels.addAll(g.getStageChannels());
        var candidates = channels.stream().map(ch -> new Candidate(ch.getIdLong(), humans(ch), isAfk(ch))).toList();
        pickStartupChannel(candidates).ifPresent(id -> {
          var ch = g.getChannelById(AudioChannel.class, id);
          log.info("rejoin after restart guild={} channel={} humans={}", g.getId(), id, humans(ch));
          connect(g, ch);
        });
      } catch (Exception ex) {
        log.warn("rejoin failed guild={}", g.getId(), ex);
      }
    }
  }

  /**
   * 実 Discord の E2E テスト用。Bot だけのギルドには自動参加の経路が無いので、起動時に /register と同じ登録をして指定の VC へ参加する。
   * 設定の不備は黙って進めず異常終了する。JDA とスケジューラのスレッドが JVM を生かし続けるので、例外ではなく exit で止める。
   */
  private void startE2e(Config.E2eTarget t) {
    Guild g = jda.getGuildById(t.guildId());
    var voice = g == null ? null : g.getChannelById(AudioChannel.class, t.voiceChannelId());
    if (voice == null || !g.getSelfMember().hasPermission(voice, Permission.VOICE_CONNECT)) {
      log.error("e2e: guild={} or voice channel={} is not usable by the bot", t.guildId(), t.voiceChannelId());
      System.exit(1);
    }
    var self = g.getSelfMember();
    var texts = new LinkedHashMap<String, GuildMessageChannel>();
    t.engineChannels().forEach((engine, id) -> {
      var text = g.getChannelById(GuildMessageChannel.class, id);
      if (text == null || !canRegisterChannel(g.getIdLong(), text.getGuild().getIdLong(),
          self.hasPermission(text, Permission.VIEW_CHANNEL), self.hasPermission(text, Permission.MESSAGE_SEND))) {
        log.error("e2e: text channel={} for engine={} is not usable by the bot", id, engine);
        System.exit(1);
      }
      texts.put(engine, text);
    });
    texts.forEach((engine, text) -> {
      registerRoute(db, g.getIdLong(), text.getIdLong(), engine);
      log.info("e2e: registered guild={} engine={} channel={}", g.getId(), engine, text.getId());
    });
    log.info("e2e: joining voice channel={}", voice.getId());
    connect(g, voice);
    e2eGuildId = g.getIdLong();
  }

  /**
   * SIGTERM で呼ぶ。開いている発話に final を登録し、JDA を止める。
   * drain 中に終了を求められても止まらないよう、beginDrain と同じモニターは取らない。
   */
  public void stop() {
    JDA j = jda;
    if (j == null) return;
    runAll(
        this::unregisterE2e,  // run.sh が必須とするログなので、切断より先に出す
        () -> runAll(List.copyOf(handlers.keySet()).stream().<Runnable>map(id -> () -> closeGuild(j, id)).toArray(Runnable[]::new)),
        sched::shutdownNow,
        j::shutdown);
  }

  private void unregisterE2e() {
    Long id = e2eGuildId;
    if (id == null) return;
    db.unregister(id);
    log.info("e2e: unregistered guild={}", id);
  }

  private void closeGuild(JDA j, long guildId) {
    Guild g = j.getGuildById(guildId);
    if (g != null) { disconnect(g); return; }
    Handler h = handlers.remove(guildId);
    if (h != null) h.close();
  }

  /** どれかの段階が失敗しても、残りの段階を実行する。 */
  static void runAll(Runnable... steps) {
    for (Runnable step : steps) {
      try { step.run(); }
      catch (RuntimeException e) { log.warn("shutdown step failed", e); }
    }
  }

  enum Move { NONE, JOIN, LEAVE }

  /** 人間のボイス状態が変わったときの動作を決める。人数は、変更後の bot のいるチャンネルと参加先チャンネルにいる人間の数。 */
  static Move decide(boolean inChannel, boolean leftBotChannel, boolean joinedAny, boolean joinedAfk, long botChannelHumans, long joinedHumans) {
    boolean joinable = joinedAny && !joinedAfk;
    if (!inChannel) return joinable ? Move.JOIN : Move.NONE;
    if (!leftBotChannel) return Move.NONE;
    if (joinable && joinedHumans > botChannelHumans) return Move.JOIN;
    return botChannelHumans == 0 ? Move.LEAVE : Move.NONE;
  }

  /** どこにも参加していなければ参加し、人間の多いチャンネルへ追従し、最後の人間が抜けたら退出する。 */
  @Override public void onGuildVoiceUpdate(GuildVoiceUpdateEvent e) {
    Guild g = e.getGuild();
    if (e.getMember().getUser().isBot()) {
      if (!draining && e.getMember().equals(g.getSelfMember()) && e.getChannelJoined() == null) disconnect(g);
      return;
    }
    if (draining) return;
    if (!db.hasRoutes(g.getIdLong())) return;
    AudioChannel from = e.getChannelLeft(), to = e.getChannelJoined(), cur = g.getSelfMember().getVoiceState().getChannel();
    switch (decide(cur != null, cur != null && from != null && from.getIdLong() == cur.getIdLong(),
        to != null, to != null && isAfk(to), cur == null ? 0 : humans(cur), to == null ? 0 : humans(to))) {
      case JOIN -> connect(g, to);
      case LEAVE -> disconnect(g);
      case NONE -> {}
    }
  }

  /** JDA の音声を受け取り、ユーザーごとのパイプラインへ振り分ける。 */
  private final class Handler implements AudioReceiveHandler {
    private final Guild guild;
    private final Map<Long, UserPipeline> users = new ConcurrentHashMap<>();
    private final Map<Long, String> usernames = new ConcurrentHashMap<>();
    private boolean accepting = true;

    Handler(Guild g) { this.guild = g; }

    @Override public boolean canReceiveUser() { return true; }

    @Override public synchronized void handleUserAudio(UserAudio ua) {
      if (!accepting) return;
      var user = ua.getUser();
      if (user.isBot() && !c.includeBots()) return;
      long uid = user.getIdLong();
      usernames.computeIfAbsent(uid, k -> user.getName());
      users.computeIfAbsent(uid, k -> UserPipeline.withUtteranceStartTime(c, db, usernames.get(uid), uid,
          (id, startedAtMs) -> transcripts.register(id, guild.getIdLong(), uid, startedAtMs, usernames.get(uid))))
          .accept(ua.getAudioData(1.0));
    }

    void tick() {
      users.values().forEach(p -> {
        try { p.tick(); } catch (Throwable t) { log.warn("tick failed", t); }  // 1 人の失敗で他のユーザーの処理を止めない
      });
      users.values().removeIf(p -> {
        if (!p.idle(IDLE_EVICT_MS)) return false;
        p.close();
        return true;
      });
    }
    synchronized boolean drain() {
      accepting = false;
      boolean succeeded = true;
      for (UserPipeline p : users.values()) {
        try { succeeded &= p.closeForDrain(); }
        catch (Throwable t) { succeeded = false; log.warn("close failed", t); }  // 残りのユーザーも閉じる必要がある
      }
      users.clear();
      return succeeded;
    }
    synchronized void resume() { accepting = true; }
    long size() { return users.size(); }
    void close() { drain(); }
  }
}
