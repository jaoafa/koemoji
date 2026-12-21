package koemoji;

import koemoji.asr.Worker;
import koemoji.queue.Db;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 外部 updater がプロセスを置き換える前に、アプリケーション内の処理を drain する。 */
public final class UpdateDrain {
  public enum Phase { RUNNING, DRAINING, READY, FAILED }

  public record Status(Phase phase, long pendingJobs, long unappliedResults, long transcriptInflight,
      int activeWorkers, long activePipelines) {}

  /** capture 側 (Bot)。drain の失敗は beginDrain の戻り値で、その drain ごとに伝える。 */
  public interface Capture {
    boolean beginDrain();
    void resumeDrain();
    long transcriptInflight();
    long activePipelines();
  }

  public interface Claims {
    void stopClaims();
    void resumeClaims();
    boolean isIdle();
  }

  private static final long MAX_DRAIN_MS = 60_000;
  /** updater は capture が READY になった後に、worker の drain を最大 65 秒待つ。その間にリースが切れて録音が再開しないよう、これより十分長くする。 */
  static final long READY_LEASE_MS = 120_000;

  private final Db db;
  private final Capture bot;
  private final Claims worker;
  private final LongSupplier nanoClock;
  private final long readyLeaseMs;
  private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.RUNNING);
  private volatile long drainStartedAt;
  private volatile long readyAt;

  public UpdateDrain(Db db, Capture bot, Claims worker) {
    this(db, bot, worker, System::nanoTime, READY_LEASE_MS);
  }

  UpdateDrain(Db db, Capture bot, Claims worker, LongSupplier nanoClock, long readyLeaseMs) {
    this.db = db;
    this.bot = bot;
    this.worker = worker;
    this.nanoClock = nanoClock;
    this.readyLeaseMs = readyLeaseMs;
    Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().name("update-drain-lease").unstarted(r))
        .scheduleWithFixedDelay(this::maintain, 1, 1, TimeUnit.SECONDS);
  }

  public Status status() {
    return new Status(phase.get(), db.pendingJobCount(), db.unappliedResultCount(),
        bot == null ? 0 : bot.transcriptInflight(), Worker.alive(), bot == null ? 0 : bot.activePipelines());
  }

  /** @return drain を始められたなら true。すでに drain 中または READY のとき、またはこの drain の発話の final を登録できなかったときは false。 */
  public synchronized boolean begin() {
    Phase current = phase.get();
    if (current != Phase.RUNNING && current != Phase.FAILED) return false;
    phase.set(Phase.DRAINING);
    drainStartedAt = nanoClock.getAsLong();
    if (bot != null && !bot.beginDrain()) {
      phase.set(Phase.FAILED);
      bot.resumeDrain();
      if (worker != null) worker.resumeClaims();
      return false;
    }
    Thread.ofPlatform().daemon().name("update-drain").start(this::run);
    return true;
  }

  public synchronized boolean cancel() {
    Phase current = phase.get();
    if (current == Phase.RUNNING) return false;
    phase.set(Phase.RUNNING);
    if (bot != null) bot.resumeDrain();
    if (worker != null) worker.resumeClaims();
    return true;
  }

  private void run() {
    while (phase.get() == Phase.DRAINING) {
      if ((nanoClock.getAsLong() - drainStartedAt) / 1_000_000 >= MAX_DRAIN_MS) {
        cancel();
        return;
      }
      Status current = status();
      if (current.pendingJobs() == 0 && current.unappliedResults() == 0 && current.transcriptInflight() == 0) {
        synchronized (this) {
          if (phase.get() != Phase.DRAINING) return;
          if (worker != null) worker.stopClaims();
          if (worker == null || worker.isIdle()) {
            phase.set(Phase.READY);
            readyAt = nanoClock.getAsLong();
            return;
          }
        }
      }
      try { Thread.sleep(100); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); cancel(); return; }
    }
  }

  public void maintain() {
    if (phase.get() == Phase.READY && (nanoClock.getAsLong() - readyAt) / 1_000_000 >= readyLeaseMs) cancel();
  }
}
