package koemoji;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import koemoji.asr.AsrEngine;
import koemoji.asr.Worker;
import koemoji.queue.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** bot を使わずに、drain の状態遷移(READY、リース、cancel、上限、競合)を、キューと worker だけで確かめる。 */
class UpdateDrainTest {
  private static final long LONG_MS = 600_000;

  private Config c;
  private Db db;
  private int aliveBefore;
  private final AtomicReference<Throwable> background = new AtomicReference<>();

  @BeforeEach void setUp() throws Exception {
    var dir = Files.createTempDirectory("cwdrain");
    c = Config.of(Map.of("AUDIO_DIR", dir.resolve("audio").toString(), "QUEUE_DB", dir.resolve("q.db").toString(),
        "WORKER_ENGINES", "fake", "ASR_ENGINES", "fake", "RETRY_MAX", "2", "RETRY_BACKOFF_MS", "1")::get);
    Files.createDirectories(c.audioDir());
    db = new Db(c);
    aliveBefore = Worker.alive();
  }

  @AfterEach void stopWorkerThreads() throws Exception {
    Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("asr-fake")).forEach(Thread::interrupt);
    await(() -> Worker.alive() == aliveBefore);
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) fail("condition not met within 10 s");
      Thread.sleep(20);
    }
  }

  private void enqueueJob() throws Exception {
    var audio = c.audioDir().resolve("u.pcm");
    var b = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < 1600; i++) b.putShort((short) 16000);
    Files.write(audio, b.array());
    db.enqueue("u", 1, true, audio.toString(), b.capacity(), "fake");
  }

  private Worker startFakeWorker() throws Exception {
    AsrEngine engine = new AsrEngine() {
      @Override public Capabilities capabilities() { return new Capabilities("fake", false, 30, true); }
      @Override public Result recognizePartial(float[] samples) { return recognizeFinal(samples); }
      @Override public Result recognizeFinal(float[] samples) { return new Result("text", 0, 0); }
      @Override public void close() {}
    };
    var worker = Worker.start(c, db, (name, config) -> engine);
    await(() -> Worker.alive() == aliveBefore + 1);
    return worker;
  }

  private UpdateDrain drain(Worker worker, long maxDrainMs, long readyLeaseMs) {
    return new UpdateDrain(db, null, worker, maxDrainMs, readyLeaseMs);
  }

  @Test void theDefaultReadyLeaseOutlastsTheUpdatersWorkerDrainWait() {
    assertTrue(UpdateDrain.READY_LEASE_MS > 65_000);
  }

  @Test void emptyQueueBecomesReadyOnceDrainStarts() throws Exception {
    var drain = drain(null, LONG_MS, LONG_MS);
    assertTrue(drain.begin());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
  }

  @Test void drainWaitsForPendingJobsAndUnappliedResultsBeforeBecomingReady() throws Exception {
    enqueueJob();
    var drain = drain(null, LONG_MS, LONG_MS);
    assertTrue(drain.begin());
    Thread.sleep(300);
    assertEquals(UpdateDrain.Phase.DRAINING, drain.status().phase());
    assertEquals(1, drain.status().pendingJobs());

    var job = db.claim("w", "fake").orElseThrow();
    db.complete(job.id(), "w", "text");
    Thread.sleep(300);
    assertEquals(UpdateDrain.Phase.DRAINING, drain.status().phase());
    assertEquals(1, drain.status().unappliedResults());

    db.markApplied(db.pollDone().stream().map(Db.Done::id).toList());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
  }

  @Test void readyLeaseExpiryReturnsToRunning() throws Exception {
    var drain = drain(null, LONG_MS, 200);
    assertTrue(drain.begin());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
    Thread.sleep(250);
    drain.maintain();
    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
  }

  @Test void readyIsKeptWhileTheLeaseIsValid() throws Exception {
    var drain = drain(null, LONG_MS, LONG_MS);
    assertTrue(drain.begin());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
    drain.maintain();
    assertEquals(UpdateDrain.Phase.READY, drain.status().phase());
  }

  @Test void cancelReturnsToRunningAndTheWorkerClaimsJobsAgain() throws Exception {
    var worker = startFakeWorker();
    var drain = drain(worker, LONG_MS, LONG_MS);
    assertTrue(drain.begin());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
    enqueueJob();
    Thread.sleep(500);
    assertEquals(Map.of("fake|queued", 1L), db.counts());

    assertTrue(drain.cancel());

    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
    await(() -> db.counts().equals(Map.of("fake|completed", 1L)));
  }

  @Test void cancelWhileRunningDoesNothing() {
    assertFalse(drain(null, LONG_MS, LONG_MS).cancel());
  }

  @Test void secondBeginIsRejectedWhileADrainIsInProgress() throws Exception {
    var drain = drain(null, LONG_MS, LONG_MS);
    assertTrue(drain.begin());
    assertFalse(drain.begin());
    await(() -> drain.status().phase() == UpdateDrain.Phase.READY);
    assertFalse(drain.begin());
  }

  @Test void drainThatExceedsTheLimitReturnsToRunningAndTheWorkerClaimsAgain() throws Exception {
    var worker = startFakeWorker();
    enqueueJob();
    var drain = drain(worker, 2_000, LONG_MS);
    assertTrue(drain.begin());
    await(() -> db.counts().equals(Map.of("fake|completed", 1L)));
    assertEquals(UpdateDrain.Phase.DRAINING, drain.status().phase());

    await(() -> drain.status().phase() == UpdateDrain.Phase.RUNNING);

    db.enqueue("v", 1, true, c.audioDir().resolve("u.pcm").toString(), 3200, "fake");
    await(() -> db.counts().equals(Map.of("fake|completed", 2L)));
  }

  @Test void concurrentBeginAndCancelNeverLeaveTheDrainBroken() throws Exception {
    var drain = drain(null, LONG_MS, LONG_MS);
    Runnable begins = () -> { try { for (int i = 0; i < 300; i++) drain.begin(); } catch (Throwable t) { background.set(t); } };
    Runnable cancels = () -> { try { for (int i = 0; i < 300; i++) drain.cancel(); } catch (Throwable t) { background.set(t); } };
    var a = Thread.ofPlatform().start(begins);
    var b = Thread.ofPlatform().start(cancels);
    a.join();
    b.join();
    assertNull(background.get());
    drain.cancel();
    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
    assertTrue(drain.begin());
  }
}
