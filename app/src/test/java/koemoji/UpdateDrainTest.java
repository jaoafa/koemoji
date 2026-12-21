package koemoji;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import koemoji.queue.Db;
import org.junit.jupiter.api.Test;

class UpdateDrainTest {
  private static Db db() throws Exception {
    var tmp = Files.createTempDirectory("koemoji-update-drain");
    var env = new HashMap<String, String>();
    env.put("MODE", "capture");
    env.put("AUDIO_DIR", tmp.resolve("audio").toString());
    env.put("QUEUE_DB", tmp.resolve("q.db").toString());
    return new Db(Config.of(env::get));
  }

  private static final class FakeCapture implements UpdateDrain.Capture {
    final ArrayDeque<Boolean> results;
    int resumed;

    FakeCapture(Boolean... results) { this.results = new ArrayDeque<>(List.of(results)); }

    @Override public boolean beginDrain() { return results.remove(); }
    @Override public void resumeDrain() { resumed++; }
    @Override public long transcriptInflight() { return 0; }
    @Override public long activePipelines() { return 0; }
  }

  private static final class IdleClaims implements UpdateDrain.Claims {
    @Override public void stopClaims() {}
    @Override public void resumeClaims() {}
    @Override public boolean isIdle() { return true; }
  }

  private static boolean waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) return true;
      Thread.sleep(20);
    }
    return condition.getAsBoolean();
  }

  @Test void aFailedDrainDoesNotStopTheNextBeginFromSucceeding() throws Exception {
    var capture = new FakeCapture(false, true);
    var drain = new UpdateDrain(db(), capture, new IdleClaims());

    assertFalse(drain.begin());
    assertEquals(UpdateDrain.Phase.FAILED, drain.status().phase());
    assertEquals(1, capture.resumed);

    assertTrue(drain.begin());
    assertTrue(waitFor(() -> drain.status().phase() == UpdateDrain.Phase.READY));
  }

  @Test void cancelReturnsAFailedDrainToRunning() throws Exception {
    var drain = new UpdateDrain(db(), new FakeCapture(false), new IdleClaims());
    assertFalse(drain.begin());

    assertTrue(drain.cancel());
    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
  }

  @Test void beginIsRefusedWhileAnotherDrainIsInProgress() throws Exception {
    var drain = new UpdateDrain(db(), new FakeCapture(true), new IdleClaims());
    assertTrue(drain.begin());

    assertFalse(drain.begin());
  }

  @Test void readyReturnsToRunningOnlyAfterTheLeaseExpires() throws Exception {
    var now = new AtomicLong();
    var drain = new UpdateDrain(db(), new FakeCapture(true), new IdleClaims(), now::get, 1_000);
    assertTrue(drain.begin());
    assertTrue(waitFor(() -> drain.status().phase() == UpdateDrain.Phase.READY));

    now.addAndGet(999_000_000L);
    drain.maintain();
    assertEquals(UpdateDrain.Phase.READY, drain.status().phase());

    now.addAndGet(1_000_000L);
    drain.maintain();
    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
  }

  @Test void theReadyLeaseOutlastsTheUpdatersWorkerDrainWait() {
    assertTrue(UpdateDrain.READY_LEASE_MS > 65_000);
  }
}
