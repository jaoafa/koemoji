package koemoji;

import koemoji.asr.Worker;
import koemoji.capture.Bot;
import koemoji.queue.Db;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 外部 updater がプロセスを置き換える前に、アプリケーション内の処理を drain する。 */
public final class UpdateDrain {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UpdateDrain.class);

  public enum Phase { RUNNING, DRAINING, READY, FAILED }

  public record Status(Phase phase, long pendingJobs, long unappliedResults, long transcriptInflight,
      int activeWorkers, long activePipelines) {}

  private static final long MAX_DRAIN_MS = 60_000;
  /** updater は capture が READY になった後に、worker の drain を最大 65 秒待つ。その間にリースが切れて録音が再開しないよう、これより十分長くする。 */
  static final long READY_LEASE_MS = 120_000;

  private final Db db;
  private final Bot bot;
  private final Worker worker;
  private final long maxDrainMs;
  private final long readyLeaseMs;
  private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.RUNNING);
  private volatile long drainStartedAt;
  private volatile long readyAt;

  public UpdateDrain(Db db, Bot bot, Worker worker) { this(db, bot, worker, MAX_DRAIN_MS, READY_LEASE_MS); }

  UpdateDrain(Db db, Bot bot, Worker worker, long maxDrainMs, long readyLeaseMs) {
    this.db = db;
    this.bot = bot;
    this.worker = worker;
    this.maxDrainMs = maxDrainMs;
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
    drainStartedAt = System.nanoTime();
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
    try {
      awaitReady();
    } catch (RuntimeException e) {  // DRAINING のまま残すと、録音が止まったままになる
      log.warn("drain failed; resuming", e);
      cancel();
    }
  }

  private void awaitReady() {
    while (phase.get() == Phase.DRAINING) {
      if ((System.nanoTime() - drainStartedAt) / 1_000_000 >= maxDrainMs) {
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
            readyAt = System.nanoTime();
            return;
          }
        }
      }
      try { Thread.sleep(100); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); cancel(); return; }
    }
  }

  public void maintain() {
    if (phase.get() == Phase.READY && (System.nanoTime() - readyAt) / 1_000_000 >= readyLeaseMs) cancel();
  }
}
