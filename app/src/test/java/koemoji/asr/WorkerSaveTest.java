package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WorkerSaveTest {
  @Test void aFailedSaveIsRetriedWithoutGivingUpTheResult() throws Exception {
    var calls = new AtomicInteger();
    Worker.save(() -> { if (calls.incrementAndGet() < 3) throw new IllegalStateException("busy"); }, 1, 1);
    assertEquals(3, calls.get());
  }

  @Test void aSaveThatKeepsFailingIsReportedAfterTheLastAttempt() {
    var calls = new AtomicInteger();
    assertThrows(IllegalStateException.class, () -> Worker.save(() -> { calls.incrementAndGet(); throw new IllegalStateException("busy"); }, 1, 1));
    assertEquals(5, calls.get());
  }
}
