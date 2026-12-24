package koemoji.capture;

import static org.junit.jupiter.api.Assertions.*;

import koemoji.Config;
import koemoji.queue.Db;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** partial の登録間隔がエンジンごとに変わることを、注入した時計と常に発話とみなす VAD で確かめる(モデルは要らない)。 */
class UserPipelinePartialIntervalTest {
  private static final int PACKET_BYTES = 3840;  // 20 ms

  private final AtomicLong clock = new AtomicLong(1_000_000);
  private final List<String> utts = new ArrayList<>();
  private Db db;
  private UserPipeline p;
  private java.util.function.Consumer<String> onUtterance = utts::add;

  private void start(Map<String, String> extra) throws Exception {
    var tmp = koemoji.TestDirs.create("cwpartial");
    var env = new java.util.HashMap<>(Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString(),
        "ASR_ENGINES", "a,b"));
    env.putAll(extra);
    var c = Config.of(env::get);
    Files.createDirectories(c.audioDir());
    db = new Db(c);
    p = new UserPipeline(c, db, "u", onUtterance, new UserPipeline.VadDetector() {
      @Override public float compute(float[] samples) { return 1f; }
      @Override public void reset() {}
      @Override public void release() {}
    }, clock::get);
  }

  private void speak(int seconds) {
    for (int i = 0; i < seconds * 50; i++) {
      clock.addAndGet(20);
      p.accept(new byte[PACKET_BYTES]);
      p.tick();
    }
  }

  private long jobs(String engine) {
    return db.counts().entrySet().stream().filter(e -> e.getKey().startsWith(engine + "|")).mapToLong(Map.Entry::getValue).sum();
  }

  @Test void aFailedRegistrationIsRetriedOnTheNextRevision() throws Exception {
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    onUtterance = id -> {
      if (attempts.incrementAndGet() == 1) throw new IllegalStateException("database is locked");
      utts.add(id);
    };
    start(Map.of());

    speak(10);

    assertEquals(1, utts.size());
    assertEquals(2, attempts.get());
  }

  @Test void eachEngineGetsPartialsAtItsOwnInterval() throws Exception {
    start(Map.of("ASR_PARTIAL_MS_BY_ENGINE", "a:500"));
    speak(10);
    p.close();
    assertEquals(1, utts.size());
    assertEquals(19, jobs("a") - 1);  // 0.5 秒ごと。最後の 1 件は final
    assertEquals(4, jobs("b") - 1);   // 既定の 2 秒ごと
  }

  @Test void enginesWithoutAnOverrideShareThePipelineInterval() throws Exception {
    start(Map.of());
    speak(10);
    p.close();
    assertEquals(4, jobs("a") - 1);
    assertEquals(4, jobs("b") - 1);
  }

  @Test void aShortUtteranceThatAlreadyHasAPartialIsClosedWithAFinal() throws Exception {
    start(Map.of("ASR_PARTIAL_MS_BY_ENGINE", "a:500"));
    for (int i = 0; i < 8; i++) {
      clock.addAndGet(20);
      p.accept(new byte[PACKET_BYTES]);
    }
    clock.addAndGet(500);
    p.tick();
    clock.addAndGet(1000);
    p.tick();
    assertEquals(1, utts.size());
    assertEquals(2, jobs("a"));
    assertEquals(1, jobs("b"));
    var fin = db.claim("w", "a").orElseThrow();
    assertTrue(fin.isFinal());
    assertEquals(2, fin.revision());
    assertTrue(Files.exists(java.nio.file.Path.of(fin.audioPath())));
  }

  @Test void theFinalJobHasTheSameRevisionForEveryEngineAndFollowsAllPartials() throws Exception {
    start(Map.of("ASR_PARTIAL_MS_BY_ENGINE", "a:500"));
    speak(10);
    p.close();
    var a = db.claim("w", "a").orElseThrow();
    var b = db.claim("w", "b").orElseThrow();
    assertTrue(a.isFinal() && b.isFinal());
    assertEquals(24, a.revision());  // 19 + 4 回の partial の次
    assertEquals(a.revision(), b.revision());
  }
}
