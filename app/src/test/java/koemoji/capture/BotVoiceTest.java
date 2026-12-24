package koemoji.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import koemoji.Config;
import koemoji.ModelFixtures;
import koemoji.TestDirs;
import koemoji.queue.Db;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.audio.UserAudio;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 偽の JDA を使って、自動参加、追従、退出、再起動後の再参加、停止、音声の受け付けを確かめる。 */
class BotVoiceTest {
  final List<String> calls = new ArrayList<>();
  private final Map<Long, Person> people = new HashMap<>();
  private final Map<Long, AudioChannelUnion> channels = new java.util.TreeMap<>();
  private AudioChannelUnion connected;
  private Object receiver;
  Guild guild;
  private SelfMember self;
  Config config;
  Db db;
  Bot bot;
  Long afkChannel;
  private java.nio.file.Path queueDb;

  static final class Person {
    final boolean isBot;
    Long channel;
    Member member;
    Person(boolean isBot) { this.isBot = isBot; }
  }

  interface Answer { Object of(String method, Object[] args); }

  static <T> T fake(Class<T> type, Answer answer) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> switch (method.getName()) {
      case "equals" -> proxy == args[0];
      case "hashCode" -> System.identityHashCode(proxy);
      case "toString" -> type.getSimpleName();
      default -> answer.of(method.getName(), args);
    }));
  }

  Member person(long id, boolean isBot) { return person(Member.class, id, isBot); }

  private <T extends Member> T person(Class<T> type, long id, boolean isBot) {
    var p = new Person(isBot);
    var user = fake(User.class, (m, a) -> switch (m) {
      case "isBot" -> p.isBot;
      case "getIdLong" -> id;
      case "getName" -> "user" + id;
      default -> null;
    });
    var state = fake(GuildVoiceState.class, (m, a) -> m.equals("getChannel") && p.channel != null ? channels.get(p.channel) : null);
    T member = fake(type, (m, a) -> switch (m) {
      case "getUser" -> user;
      case "getGuild" -> guild;
      case "getVoiceState" -> state;
      default -> null;
    });
    p.member = member;
    people.put(id, p);
    return member;
  }

  private AudioChannelUnion channel(long id) {
    var ch = fake(AudioChannelUnion.class, (m, a) -> switch (m) {
      case "getIdLong" -> id;
      case "getId" -> Long.toString(id);
      case "getGuild" -> guild;
      case "getMembers" -> people.values().stream().filter(p -> p.channel != null && p.channel == id).map(p -> p.member).toList();
      default -> null;
    });
    channels.put(id, ch);
    return ch;
  }

  @BeforeEach void setUp() throws Exception {
    var tmp = TestDirs.create("cwvoice");
    var env = Map.of("MODE", "capture", "AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString());
    queueDb = tmp.resolve("q.db");
    config = Config.of(env::get);
    db = new Db(config);
    var audio = fake(AudioManager.class, (m, a) -> {
      switch (m) {
        case "openAudioConnection" -> { connected = (AudioChannelUnion) a[0]; people.get(99L).channel = connected.getIdLong(); calls.add("connect:" + connected.getId()); }
        case "closeAudioConnection" -> { connected = null; people.get(99L).channel = null; calls.add("disconnect"); }
        case "setReceivingHandler" -> receiver = a[0];
        case "getConnectedChannel" -> { return connected; }
        case "isConnected" -> { return connected != null; }
        default -> {}
      }
      return null;
    });
    guild = fake(Guild.class, (m, a) -> switch (m) {
      case "getIdLong" -> 1L;
      case "getId" -> "1";
      case "getAudioManager" -> audio;
      case "getSelfMember" -> self;
      case "getAfkChannel" -> afkChannel == null ? null : fake(VoiceChannel.class, (m2, a2) -> m2.equals("getIdLong") ? afkChannel : null);
      case "getVoiceChannels" -> List.copyOf(channels.values());
      case "getStageChannels" -> List.of();
      case "getChannelById" -> channels.get((Long) a[1]);
      default -> null;
    });
    self = person(SelfMember.class, 99, true);
    channel(10);
    channel(20);
    bot = new Bot(config, db);
    bot.jda = fake(JDA.class, (m, a) -> switch (m) {
      case "getGuilds" -> List.of(guild);
      case "getGuildById" -> guild;
      case "shutdown" -> { calls.add("shutdown"); yield null; }
      default -> null;
    });
    db.register(1, 100);
  }

  /** 入退室のイベントを出さずに、いるチャンネルだけを決める。 */
  void place(Member member, Long channel) {
    people.values().stream().filter(x -> x.member == member).findFirst().orElseThrow().channel = channel;
  }

  void move(Member member, Long to) {
    Person p = people.values().stream().filter(x -> x.member == member).findFirst().orElseThrow();
    var from = p.channel == null ? null : channels.get(p.channel);
    p.channel = to;
    bot.onGuildVoiceUpdate(new GuildVoiceUpdateEvent(bot.jda, 0, member, from));
  }

  @Test void joinsFollowsTheLastHumanAndLeaves() {
    var alice = person(1, false);
    move(alice, 10L);
    move(alice, 20L);
    move(alice, null);

    assertEquals(List.of("connect:10", "connect:20", "disconnect"), calls);
  }

  @Test void ignoresOtherBotsAndUnregisteredGuilds() {
    move(person(2, true), 10L);
    db.unregister(1);
    move(person(1, false), 10L);

    assertEquals(List.of(), calls);
  }

  @Test void rejoinsTheChannelWithHumansAfterARestart() {
    place(person(1, false), 20L);
    bot.syncVoiceChannels();

    assertEquals(List.of("connect:20"), calls);
  }

  @Test void stopClosesTheConnectionAndShutsJdaDown() {
    move(person(1, false), 10L);
    bot.stop();

    assertEquals(List.of("connect:10", "disconnect", "shutdown"), calls);
  }

  private void speak(Member member) {
    ((Bot.Handler) receiver).handleUserAudio(new UserAudio(member.getUser(), new short[1920]));
  }

  @Test void transcribesBotsOnlyWhenIncludeBotsAndEvictsIdlePipelines() throws Exception {
    ModelFixtures.vad();
    var alice = person(1, false);
    var music = person(2, true);
    move(alice, 10L);

    speak(alice);
    speak(music);
    assertEquals(2, bot.activePipelines(), "INCLUDE_BOTS is true by default");

    bot.idleEvictMs = -1;
    bot.tickHandlers();
    assertEquals(0, bot.activePipelines());
  }

  @Test void leavesBotAudioOutWhenIncludeBotsIsFalse() throws Exception {
    ModelFixtures.vad();
    var tmp = TestDirs.create("cwvoice");
    var env = Map.of("MODE", "capture", "INCLUDE_BOTS", "false", "AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString());
    var quiet = new Bot(Config.of(env::get), db);
    quiet.jda = bot.jda;
    bot = quiet;
    var alice = person(1, false);
    move(alice, 10L);

    speak(person(2, true));
    assertEquals(0, bot.activePipelines());
    speak(alice);
    assertEquals(1, bot.activePipelines());
  }

  private void await(java.util.function.BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
  }

  @Test void resumingADrainLeavesAChannelThatLostItsHumansDuringIt() throws Exception {
    var alice = person(1, false);
    move(alice, 10L);
    bot.beginDrain();
    move(alice, null);

    bot.resumeDrain();
    await(() -> calls.contains("disconnect"));

    assertEquals(List.of("connect:10", "disconnect"), calls);
  }

  @Test void resumingADrainStaysInAChannelThatAlreadyHadNoHumans() throws Exception {
    person(1, false);
    move(person(2, true), 10L);
    bot.jda.getGuilds().getFirst().getAudioManager().openAudioConnection(channels.get(10L));
    bot.handlers.put(1L, bot.new Handler(guild));
    bot.beginDrain();

    bot.resumeDrain();
    Thread.sleep(300);

    assertEquals(List.of("connect:10"), calls);
  }

  @Test void transcriptStateIsUsableBeforeJdaStarts() throws Exception {
    var tmp = TestDirs.create("cwvoice");
    var env = Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString());

    assertEquals(0, new Bot(Config.of(env::get), db).transcriptInflight());
  }

  /** 日本語の音声を流して発話を 1 つ開き、無音の判定時間が過ぎるまで待つ。 */
  private void openUtteranceThenSilence() throws Exception {
    ModelFixtures.vad();
    short[] speech = ModelFixtures.jaWav();
    var env = Map.of("MODE", "capture", "VAD_END_SILENCE_MS", "1500",
        "AUDIO_DIR", queueDb.resolveSibling("audio").toString(), "QUEUE_DB", queueDb.toString());
    var eager = new Bot(Config.of(env::get), db);
    eager.jda = bot.jda;
    bot = eager;
    var alice = person(1, false);
    move(alice, 10L);
    for (int from = 0; from + 320 <= speech.length; from += 320) {
      var frame = new short[1920];  // 20 ms の 48 kHz ステレオ
      for (int i = 0; i < 320; i++) java.util.Arrays.fill(frame, i * 6, i * 6 + 6, speech[from + i]);
      ((Bot.Handler) receiver).handleUserAudio(new UserAudio(alice.getUser(), frame));
    }
    Thread.sleep(1600);
  }

  @Test void finishingAnUtteranceDoesNotWaitForTheDatabaseAndDrainDoes() throws Exception {
    openUtteranceThenSilence();
    var drained = new java.util.concurrent.CompletableFuture<Boolean>();
    try (var lock = java.sql.DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = lock.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      long start = System.nanoTime();
      bot.tickHandlers();
      assertTrue(System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(3), "tick waited for the database");
      Thread.ofPlatform().start(() -> drained.complete(bot.beginDrain()));
      Thread.sleep(500);
      assertFalse(drained.isDone(), "drain returned before the job was registered");
      st.execute("COMMIT");
    }
    assertTrue(drained.get(20, java.util.concurrent.TimeUnit.SECONDS));
    assertEquals(1, db.pendingJobCount(), "one utterance");
  }

  @Test void drainFailsWhenPendingWritesDoNotFinish() throws Exception {
    openUtteranceThenSilence();
    bot.flushTimeoutMs = 200;
    try (var lock = java.sql.DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = lock.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      bot.tickHandlers();
      assertFalse(bot.beginDrain());
      st.execute("COMMIT");
    }
  }

  @Test void resumingADrainDoesNotRejoinAChannelLeftByCommand() throws Exception {
    move(person(1, false), 10L);
    var hook = fake(net.dv8tion.jda.api.interactions.InteractionHook.class, (m, a) -> m.equals("sendMessage")
        ? action(net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction.class, true, () -> {}) : null);
    var interaction = fake(net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction.class, (m, a) -> switch (m) {
      case "getGuild" -> guild;
      case "getName" -> "leave";
      case "getHook" -> hook;
      case "deferReply" -> action(net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class, true, () -> {});
      default -> null;
    });
    bot.onSlashCommandInteraction(new net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent(bot.jda, 0, interaction));
    bot.beginDrain();
    bot.resumeDrain();

    bot.syncVoiceChannels();

    assertEquals(List.of("connect:10", "disconnect"), calls);
  }

  @Test void slashCommandsAreDeferredAndTheReasonIsSentEvenIfTheDeferredReplyCannotBeDeleted() {
    var steps = new ArrayList<String>();
    var hook = fake(net.dv8tion.jda.api.interactions.InteractionHook.class, (m, a) -> switch (m) {
      case "deleteOriginal" -> action(net.dv8tion.jda.api.requests.RestAction.class, false, () -> steps.add("delete"));
      case "sendMessage" -> action(net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction.class, true, () -> steps.add("send:" + a[0]));
      default -> null;
    });
    var interaction = fake(net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction.class, (m, a) -> switch (m) {
      case "getGuild" -> guild;
      case "getName" -> "leave";
      case "getHook" -> hook;
      case "deferReply" -> action(net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class, true, () -> steps.add("defer"));
      default -> null;
    });

    bot.onSlashCommandInteraction(new net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent(bot.jda, 0, interaction));

    assertEquals(List.of("defer", "delete", "send:Not in a voice channel."), steps);
  }

  /** queue の呼び出しで、成功か失敗のコールバックを同期的に呼ぶ RestAction。 */
  @SuppressWarnings("unchecked")
  private static <T> T action(Class<T> type, boolean succeeds, Runnable queued) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
      if (!method.getName().equals("queue")) return self;
      queued.run();
      if (args != null && args.length > (succeeds ? 0 : 1)) {
        var callback = (java.util.function.Consumer<Object>) args[succeeds ? 0 : 1];
        if (callback != null) callback.accept(null);
      }
      return null;
    }));
  }
}
