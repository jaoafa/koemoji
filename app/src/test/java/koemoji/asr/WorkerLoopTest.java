package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import koemoji.Config;
import koemoji.queue.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 偽のエンジンを差し込んだ Worker の loop(claim、停止と再開、再試行)と reap(回収、期限切れ、孤児)を確かめる。 */
class WorkerLoopTest {
  private static final String ENGINE = "fake";

  private Config c;
  private Db db;
  private Path dir;
  private int aliveBefore;
  private volatile Function<float[], AsrEngine.Result> recognizer = x -> new AsrEngine.Result("hello", 0, 0);
  private final AtomicInteger calls = new AtomicInteger();
  private final CountDownLatch release = new CountDownLatch(1);

  private final AsrEngine engine = new AsrEngine() {
    @Override public Capabilities capabilities() { return new Capabilities(ENGINE, false); }
    @Override public Result recognize(String utteranceId, float[] samples, boolean isFinal) { calls.incrementAndGet(); return recognizer.apply(samples); }
    @Override public void close() {}
  };

  @BeforeEach void setUp() throws Exception {
    dir = koemoji.TestDirs.create("cwworker");
    c = Config.of(Map.of("AUDIO_DIR", dir.resolve("audio").toString(), "QUEUE_DB", dir.resolve("q.db").toString(),
        "WORKER_ENGINES", ENGINE, "ASR_ENGINES", ENGINE, "RETRY_MAX", "2", "RETRY_BACKOFF_MS", "1")::get);
    Files.createDirectories(c.audioDir());
    db = new Db(c);
    aliveBefore = Worker.alive();
  }

  @AfterEach void stopWorkerThreads() throws Exception {
    release.countDown();
    Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("asr-" + ENGINE)).forEach(Thread::interrupt);
    await(() -> Worker.alive() == aliveBefore);
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) fail("condition not met within 10 s");
      Thread.sleep(20);
    }
  }

  private Worker startWorker() throws Exception {
    var worker = Worker.start(c, db, (name, config) -> engine);
    await(() -> Worker.alive() == aliveBefore + 1);
    return worker;
  }

  /** ASR_MIN_PEAK を超える振幅の録音を作り、その長さのバイト数を返す。 */
  private static long writeAudio(Path file) throws Exception {
    var b = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < 1600; i++) b.putShort((short) 16000);
    Files.write(file, b.array());
    return b.capacity();
  }

  private String enqueueFinal(String utterance) throws Exception {
    Path audio = c.audioDir().resolve(utterance + ".pcm");
    db.enqueue(utterance, 1, true, audio.toString(), writeAudio(audio), ENGINE);
    return audio.toString();
  }

  private void sql(String statement) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + c.queueDb()); var s = connection.createStatement()) {
      s.executeUpdate(statement);
    }
  }

  @Test void claimedJobIsCompletedWithTheEngineText() throws Exception {
    startWorker();
    enqueueFinal("u1");
    await(() -> !db.pollDone().isEmpty());
    var done = db.pollDone().getFirst();
    assertEquals("completed", done.status());
    assertEquals("hello", done.text());
    assertEquals("u1", done.utteranceId());
  }

  @Test void noJobIsClaimedWhileClaimsAreStoppedAndProcessingResumesAfterwards() throws Exception {
    var worker = startWorker();
    worker.stopClaims();
    enqueueFinal("u1");
    Thread.sleep(500);
    assertEquals(0, calls.get());
    assertEquals(Map.of(ENGINE + "|queued", 1L), db.counts());
    worker.resumeClaims();
    await(() -> !db.pollDone().isEmpty());
    assertEquals(1, calls.get());
  }

  @Test void workerIsIdleOnlyWhileNoJobIsBeingProcessed() throws Exception {
    var started = new CountDownLatch(1);
    recognizer = x -> {
      started.countDown();
      try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      return new AsrEngine.Result("done", 0, 0);
    };
    var worker = startWorker();
    await(worker::isIdle);  // 空のキューの claim 中は、一瞬だけ idle でなくなる
    enqueueFinal("u1");
    assertTrue(started.await(10, TimeUnit.SECONDS));
    assertFalse(worker.isIdle());
    release.countDown();
    await(() -> worker.isIdle() && !db.pollDone().isEmpty());
    assertEquals("done", db.pollDone().getFirst().text());
  }

  @Test void failingFinalJobIsRetriedUpToRetryMaxAndThenLeftFailed() throws Exception {
    recognizer = x -> { throw new IllegalStateException("boom"); };
    startWorker();
    enqueueFinal("u1");
    await(() -> db.pollDone().stream().anyMatch(d -> d.status().equals("failed")));
    assertEquals(3, calls.get());
    assertEquals(1, db.pollDone().size());
  }

  @Test void reapRequeuesStaleProcessingJobsAndFailsTheOnesThatUsedUpTheirRetries() throws Exception {
    enqueueFinal("retryable");
    enqueueFinal("exhausted");
    db.claim("w", ENGINE);
    db.claim("w", ENGINE);
    long stale = System.currentTimeMillis() - 10 * 60_000;
    sql("UPDATE jobs SET started_at=" + stale);
    sql("UPDATE jobs SET retry_count=2 WHERE utterance_id='exhausted'");

    Worker.reap(c, db);

    assertEquals(Map.of(ENGINE + "|queued", 1L, ENGINE + "|failed", 1L), db.counts());
    var job = db.claim("w2", ENGINE).orElseThrow();
    assertEquals("retryable", job.utteranceId());
    assertEquals(1, job.retryCount());
  }

  @Test void reapDeletesOnlyUtterancesWhoseFinalsAreOlderThanTheTtl() throws Exception {
    String old = enqueueFinal("old");
    String recent = enqueueFinal("recent");
    var oldJob = db.claim("w", ENGINE).orElseThrow();
    var recentJob = db.claim("w", ENGINE).orElseThrow();
    db.complete(oldJob.id(), "w", "a");
    db.complete(recentJob.id(), "w", "b");
    sql("UPDATE jobs SET completed_at=" + (System.currentTimeMillis() - 31 * 60_000) + " WHERE utterance_id='old'");

    Worker.reap(c, db);

    assertFalse(Files.exists(Path.of(old)), old);
    assertTrue(Files.exists(Path.of(recent)), recent);
    assertEquals(Map.of(ENGINE + "|completed", 1L), db.counts());
  }

  @Test void reapKeepsDeletingWhenOneExpiredFileCannotBeRemoved() throws Exception {
    Path stuck = Files.createDirectory(c.audioDir().resolve("stuck.pcm"));
    Files.writeString(stuck.resolve("child"), "x");
    db.enqueue("stuck", 1, true, stuck.toString(), 1, ENGINE);
    String removable = enqueueFinal("removable");
    var first = db.claim("w", ENGINE).orElseThrow();
    var second = db.claim("w", ENGINE).orElseThrow();
    db.complete(first.id(), "w", "a");
    db.complete(second.id(), "w", "b");
    sql("UPDATE jobs SET completed_at=" + (System.currentTimeMillis() - 31 * 60_000));

    Worker.reap(c, db);

    assertFalse(Files.exists(Path.of(removable)), removable);
    assertTrue(Files.isDirectory(stuck));
  }

  @Test void reapRemovesOnlyOldFilesThatNoJobReferences() throws Exception {
    Path orphan = c.audioDir().resolve("orphan.pcm"), fresh = c.audioDir().resolve("fresh.pcm");
    Files.writeString(orphan, "x");
    Files.writeString(fresh, "x");
    String referenced = enqueueFinal("pending");
    FileTime twoHoursAgo = FileTime.fromMillis(System.currentTimeMillis() - 2 * 3_600_000);
    Files.setLastModifiedTime(orphan, twoHoursAgo);
    Files.setLastModifiedTime(Path.of(referenced), twoHoursAgo);

    Worker.reap(c, db);

    assertFalse(Files.exists(orphan));
    assertTrue(Files.exists(fresh));
    assertTrue(Files.exists(Path.of(referenced)));
  }

  @Test void aResultThatCannotBeSavedIsNotRecognizedAgain() throws Exception {
    sql("CREATE TRIGGER busy BEFORE UPDATE ON jobs WHEN NEW.status='completed' BEGIN SELECT RAISE(ABORT, 'test failure'); END");
    startWorker();
    enqueueFinal("u1");
    await(() -> calls.get() == 1);
    Thread.sleep(300);
    sql("DROP TRIGGER busy");

    await(() -> !db.pollDone().isEmpty());
    assertEquals(1, calls.get());
  }

  @Test void aWorkerKilledByAnErrorLeavesItsJobToTheReaper() throws Exception {
    var started = new CountDownLatch(1);
    recognizer = x -> {
      started.countDown();
      try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      return new AsrEngine.Result("done", 0, 0);
    };
    var worker = startWorker();
    enqueueFinal("u1");
    assertTrue(started.await(10, TimeUnit.SECONDS));
    worker.crashed = true;

    worker.shutdown(db);

    assertEquals(Map.of(ENGINE + "|processing", 1L), db.counts());
  }
}
