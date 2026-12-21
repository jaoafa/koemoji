package koemoji.e2e;

import club.minnced.discord.jdave.interop.JDaveSessionFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.audio.hooks.ConnectionListener;
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;

/** 発話側の Bot。ボイスチャンネルへの出入りと、固定音声の再生を行う。 */
final class Speaker implements AutoCloseable {
  private final JDA jda;
  private final Guild guild;
  private final long koemojiId;
  private final List<byte[]> fixture;
  private final java.util.Map<String, Long> engineChannels;
  private final ConcurrentLinkedQueue<byte[]> playing = new ConcurrentLinkedQueue<>();
  final ConnectionTimeline timeline = new ConnectionTimeline();
  final Transcripts transcripts;

  Speaker(Env env) throws Exception {
    koemojiId = env.getLong("E2E_KOEMOJI_USER_ID");
    engineChannels = env.engineChannels();
    transcripts = new Transcripts(java.util.Set.copyOf(engineChannels.values()), koemojiId);
    fixture = Wav.frames(Wav.fixture());
    jda = JDABuilder.createLight(env.get("E2E_SPEAKER_TOKEN"),
            GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE)
        .setAudioModuleConfig(new AudioModuleConfig().withDaveSessionFactory(new DaveObserver(new JDaveSessionFactory())))
        .addEventListeners(transcripts)
        .build().awaitReady();
    guild = jda.getGuildById(env.getLong("E2E_GUILD_ID"));
    if (guild == null) throw new IllegalStateException("The speaker bot cannot see the guild E2E_GUILD_ID");
    var audio = guild.getAudioManager();
    audio.setSendingHandler(new AudioSendHandler() {
      @Override public boolean canProvide() { return !playing.isEmpty(); }

      @Override public java.nio.ByteBuffer provide20MsAudio() {
        byte[] frame = playing.poll();
        return frame == null ? null : java.nio.ByteBuffer.wrap(frame);
      }
    });
    audio.setConnectionListener(new ConnectionListener() {
      @Override public void onStatusChange(ConnectionStatus status) { timeline.onStatus(status); }
    });
  }

  /** エンジン名から、その文字起こしの投稿先チャンネルの ID への対応。 */
  java.util.Map<String, Long> engineChannels() { return engineChannels; }

  AudioChannel channel(long id) {
    AudioChannel ch = guild.getChannelById(AudioChannel.class, id);
    if (ch == null) throw new IllegalStateException("Voice channel " + id + " is not visible to the speaker bot");
    return ch;
  }

  /** 入室、または別のチャンネルへの移動。接続が CONNECTED になるまで待つ。 */
  void join(AudioChannel channel, Duration timeout) throws InterruptedException {
    timeline.expectJoin();
    guild.getAudioManager().openAudioConnection(channel);
    await(timeout, "join " + channel.getId(), () -> {
      var current = guild.getSelfMember().getVoiceState().getChannel();
      return current != null && current.getIdLong() == channel.getIdLong()
          && guild.getAudioManager().getConnectionStatus() == ConnectionStatus.CONNECTED;
    });
  }

  void leave(Duration timeout) throws InterruptedException {
    timeline.expectLeave();
    guild.getAudioManager().closeAudioConnection();
    await(timeout, "leave", () -> guild.getAudioManager().getConnectionStatus() == ConnectionStatus.NOT_CONNECTED);
  }

  boolean connected() { return guild.getAudioManager().getConnectionStatus() == ConnectionStatus.CONNECTED; }

  /** koemoji が今いるボイスチャンネルの ID。いなければ 0。 */
  long koemojiChannelId() {
    var member = guild.getMemberById(koemojiId);
    var channel = member == null ? null : member.getVoiceState().getChannel();
    return channel == null ? 0 : channel.getIdLong();
  }

  /** 固定音声を、最初から最後まで送るようキューに積む。 */
  void play() { playing.addAll(fixture); }

  /** 条件が成り立つまで待つ。待つ間に接続が異常になったら、期限を待たずに失敗する。 */
  void await(Duration timeout, String what, java.util.function.BooleanSupplier condition) throws InterruptedException {
    Instant end = Instant.now().plus(timeout);
    while (!condition.getAsBoolean()) {
      if (!timeline.abnormal().isEmpty()) throw new IllegalStateException("Speaker connection broke while waiting for " + what + ": " + timeline.abnormal());
      if (Instant.now().isAfter(end)) throw new IllegalStateException("Timed out waiting for " + what);
      Thread.sleep(100);
    }
  }

  @Override public void close() throws InterruptedException {
    jda.shutdown();
    if (!jda.awaitShutdown(10, TimeUnit.SECONDS)) jda.shutdownNow();
  }
}
