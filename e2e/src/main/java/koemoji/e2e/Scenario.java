package koemoji.e2e;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** シナリオの手順 1〜5 と、手順 6 の発話側の退出。koemoji の起動、停止、停止後の確認は e2e/run.sh が行う。koemoji は Bot の入退室では移動しないので、追従は BotVoiceTest が確かめる。 */
final class Scenario {
  private static final Logger log = LoggerFactory.getLogger(Scenario.class);

  static final Path OUT = Path.of("e2e/out");
  static final Duration KOEMOJI_JOINS = Duration.ofSeconds(60);
  static final Duration TRANSCRIPT = Duration.ofSeconds(90);
  static final Duration CONNECT = Duration.ofSeconds(30);
  /** DAVE の epoch 遷移の完了は検出していないので、接続完了の後に固定時間だけ待つ。 */
  static final Duration EPOCH_SETTLE = Duration.ofSeconds(5);
  static final Duration HOLD = Duration.ofSeconds(10);
  static final int REJOIN_COUNT = 3;

  private Scenario() {}

  static void run(Env env) throws Exception {
    long voice1 = env.getLong("E2E_VOICE_CHANNEL_ID");
    var voice2 = env.optionalLong("E2E_VOICE_CHANNEL_2_ID");  // 2 つ目のチャンネルがないギルドでは、移動の手順だけを飛ばす
    try (var speaker = new Speaker(env)) {
      try {
        steps(speaker, voice1, voice2);
      } finally {
        try { speaker.transcripts.write(OUT.resolve("transcripts.json")); }
        catch (java.io.IOException e) { log.warn("could not write transcripts.json", e); }  // シナリオの失敗を隠さない
        log.info("speaker connection maintained: {}", speaker.timeline.abnormal().isEmpty());
      }
    }
  }

  private static void steps(Speaker speaker, long voice1, java.util.OptionalLong voice2) throws Exception {
    step("1: join voice channel 1 and see koemoji there");
    speaker.join(speaker.channel(voice1), CONNECT);
    speaker.await(KOEMOJI_JOINS, "koemoji in the voice channel", () -> speaker.koemojiChannelId() == voice1);
    Thread.sleep(EPOCH_SETTLE.toMillis());

    step("2: play the fixture and wait for the transcript");
    playAndExpectTranscript(speaker);

    step("3: leave and rejoin " + REJOIN_COUNT + " times, then move to voice channel 2 and back");
    for (int i = 0; i < REJOIN_COUNT; i++) {
      speaker.leave(CONNECT);
      speaker.join(speaker.channel(voice1), CONNECT);
      Thread.sleep(EPOCH_SETTLE.toMillis());
    }
    if (voice2.isPresent()) {
      // JDA の openAudioConnection による直接の移動は DISCONNECTED_KICKED_FROM_CHANNEL になるので、退出してから入る
      speaker.leave(CONNECT);
      speaker.join(speaker.channel(voice2.getAsLong()), CONNECT);
      Thread.sleep(EPOCH_SETTLE.toMillis());
      speaker.leave(CONNECT);
      speaker.join(speaker.channel(voice1), CONNECT);
      Thread.sleep(EPOCH_SETTLE.toMillis());
    } else {
      log.warn("E2E_VOICE_CHANNEL_2_ID is not set; skipping the move to the second voice channel");
    }

    step("4: the speaker connection stays up");
    Thread.sleep(HOLD.toMillis());
    if (!speaker.timeline.abnormal().isEmpty() || !speaker.connected())
      throw new IllegalStateException("Speaker connection was not maintained: " + speaker.timeline.abnormal());

    step("5: play the fixture again and wait for the transcript");
    playAndExpectTranscript(speaker);

    step("6: leave");
    speaker.leave(CONNECT);
  }

  /** 固定音声を 1 回再生し、すべてのエンジンの投稿先に、それぞれの文字起こしが届くことを確かめる。 */
  private static void playAndExpectTranscript(Speaker speaker) throws InterruptedException {
    Instant since = Instant.now();
    speaker.play();
    var missing = speaker.transcripts.await(since, TRANSCRIPT);
    var engines = speaker.engineChannels().entrySet().stream().filter(e -> missing.contains(e.getValue())).map(java.util.Map.Entry::getKey).toList();
    if (!engines.isEmpty()) throw new IllegalStateException("No matching transcript within " + TRANSCRIPT.toSeconds() + "s for engines " + engines);
    log.info("transcripts arrived for engines {}", speaker.engineChannels().keySet());
  }

  private static void step(String name) { log.info("step {}", name); }
}
