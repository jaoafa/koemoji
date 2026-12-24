package koemoji.asr;

import koemoji.Config;
import koemoji.queue.Db;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.BiFunction;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** SQLite のキューをポーリングする ASR worker の固定数のプールと、TTL 切れの削除・クラッシュ回復を行う reaper。 */
public final class Worker {
  private static final Logger log = LoggerFactory.getLogger(Worker.class);
  private static final long STALE_MS = 5 * 60_000;
  private static final int COMPLETE_ATTEMPTS = 5;

  private static final AtomicInteger alive = new AtomicInteger();
  /** "engine|final|partial" ごとの [ジョブ数, 認識に要したナノ秒]。 */
  private static final Map<String, long[]> stats = new ConcurrentHashMap<>();

  private final AtomicBoolean acceptingClaims = new AtomicBoolean(true);
  private final AtomicInteger activeJobs = new AtomicInteger();

  /** このプロセスの worker_id の接頭辞。 */
  private final String owner = System.getenv().getOrDefault("HOSTNAME", "local") + "-" + ProcessHandle.current().pid() + "-";

  /** Error でプロセスを落とすとき true。原因のジョブが回数を数えずに繰り返されないようにする。 */
  volatile boolean crashed;

  Worker() {}

  public static int alive() { return alive.get(); }
  public static Map<String, long[]> stats() { return stats; }

  public static Worker start(Config c, Db db) { return start(c, db, AsrEngine::create); }

  /** {@code engines} は、エンジン名と設定から、そのエンジンを作る。テストが偽のエンジンを差し込むための口。 */
  public static Worker start(Config c, Db db, BiFunction<String, Config, AsrEngine> engines) {
    Worker worker = new Worker();
    // エンジンはスレッドを起動する前にここで作る。モデルがない・不正な場合に worker のスレッドが黙って落ちず、起動時にプロセスが失敗して再起動ポリシーが働くようにするため。
    for (int i = 0; i < c.workerEngines().size(); i++) {
      String id = worker.owner + i, name = c.workerEngines().get(i);
      AsrEngine engine = engines.apply(name, c);
      Thread.ofPlatform().daemon().name("asr-" + name + "-" + i).start(() -> worker.loop(c, db, id, name, engine));
    }
    var reaper = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().name("reaper").unstarted(r));
    reaper.scheduleWithFixedDelay(() -> {
      try { reap(c, db); } catch (Throwable t) { log.warn("reaper failed", t); }  // Error を放置すると、スケジュールが黙って止まる
    }, 10, 30, TimeUnit.SECONDS);
    return worker;
  }

  /** プロセスの終了時に呼ぶ。処理中のジョブを、reaper の回収を待たずにキューへ戻す。 */
  public void shutdown(Db db) {
    stopClaims();
    if (crashed) return;  // reaper が retry_count を増やして回収する
    int n = db.requeueOwned(owner);
    if (n > 0) log.info("released {} jobs on shutdown", n);
  }

  public void stopClaims() { acceptingClaims.set(false); }
  public void resumeClaims() { acceptingClaims.set(true); }
  public boolean isIdle() { return activeJobs.get() == 0; }

  /** claim の前に activeJobs を加算するので、drain は claim から加算までの隙間で処理中のジョブを見落とさない。ジョブを得たときは、加算を持ち越して呼び出し側が戻す。 */
  Optional<Db.Job> tryClaim(Supplier<Optional<Db.Job>> claim) {
    activeJobs.incrementAndGet();
    boolean claimed = false;
    try {
      if (!acceptingClaims.get()) return Optional.empty();
      Optional<Db.Job> job = claim.get();
      claimed = job.isPresent();
      return job;
    } finally {
      if (!claimed) activeJobs.decrementAndGet();
    }
  }

  private void loop(Config c, Db db, String id, String engineName, AsrEngine engine) {
    boolean up = false;
    long backoff = 1000;
    try (engine) {
      log.info("worker {} ready ({}, pad={} ms, normalize={}, decoding={}, blankPenalty={})", id, engine.capabilities(),
          c.padMsFor(engineName), c.normalizes(engineName), c.decodingMethodFor(engineName), c.blankPenaltyFor(engineName));
      alive.incrementAndGet();
      up = true;
      while (!Thread.currentThread().isInterrupted()) {
        try {
          var job = tryClaim(() -> db.claim(id, engineName));
          if (job.isEmpty()) { Thread.sleep(100); continue; }
          try {
            warnIfSlowStart(c, engineName, job.get());
            run(c, db, id, engine, engineName, job.get());
          } finally { activeJobs.decrementAndGet(); }
          backoff = 1000;
        } catch (InterruptedException e) {
          throw e;
        } catch (Exception e) {
          // 一時的な DB の不調でスレッドを落とさない。'processing' のまま残ったジョブは reaper がキューへ戻す。
          // バックオフにより、障害が続いてもログが溢れないようにする。
          log.warn("worker {} iteration failed; retrying in {} ms", id, backoff, e);
          Thread.sleep(backoff);
          backoff = Math.min(backoff * 2, 30_000);
        }
      }
    } catch (InterruptedException ignored) {
    } catch (Throwable t) {
      // OOM などの Error で、オンラインに見えるのに何も文字起こししない bot を残さない。終了して Docker に再起動させる
      log.error("worker {} died; exiting", id, t);
      crashed = true;
      System.exit(1);
    } finally {
      if (up) alive.decrementAndGet();
    }
  }

  static boolean slowStart(long waitedMs, int thresholdSec) {
    return thresholdSec > 0 && waitedMs > thresholdSec * 1000L;
  }

  private static void warnIfSlowStart(Config c, String engineName, Db.Job j) {
    if (slowStart(j.waitedMs(), c.jobStartWaitWarnSec()))
      log.warn("job {} engine {} utterance {} waited {} ms before start (> {} s)", j.id(), engineName, j.utteranceId(),
          j.waitedMs(), c.jobStartWaitWarnSec());
  }

  private static void run(Config c, Db db, String id, AsrEngine engine, String engineName, Db.Job j) throws InterruptedException {
    AsrEngine.Result result;
    long took;
    try {
      float[] raw = read(j.audioPath(), j.snapshotBytes());
      long t = System.nanoTime();
      result = recognize(engine, raw, c, engineName, j.isFinal(), j.utteranceId());
      took = System.nanoTime() - t;
    } catch (Exception e) {
      log.warn("job {} failed (retry {})", j.id(), j.retryCount(), e);
      db.fail(j, id, String.valueOf(e), c.retryMax(), c.retryBackoffMs());
      return;
    }
    save(() -> db.complete(j.id(), id, result.text(), result.logProbabilitySum(), result.scoredTokenCount()), j.id(), 1000);
    stats.merge(engineName + "|" + (j.isFinal() ? "final" : "partial"), new long[] {1, took},
        (a, b) -> new long[] {a[0] + b[0], a[1] + b[1]});
  }

  /** 認識結果の保存だけをやり直す。失敗として再キューすると、同じ音声をもう一度認識してしまう。 */
  static void save(Runnable complete, long jobId, long backoffMs) throws InterruptedException {
    for (int attempt = 1; ; attempt++) {
      try {
        complete.run();
        return;
      } catch (RuntimeException e) {
        if (attempt >= COMPLETE_ATTEMPTS) throw e;  // processing のまま残り、reaper が回収する
        log.warn("job {} result could not be saved; retrying in {} ms", jobId, backoffMs, e);
        Thread.sleep(backoffMs);
        backoffMs *= 2;
      }
    }
  }

  /**
   * {@code raw} を認識する。ほぼ無音の音声と、エンジンにしきい値があるときの平均対数確率がそれ未満の出力は、
   * 空の結果を返す (表示されない)。ほぼ無音かどうかは正規化の前の音声で判定し、その場合はエンジンを実行しない。
   */
  public static AsrEngine.Result recognize(AsrEngine engine, float[] raw, Config c, String engineName, boolean isFinal) {
    return recognize(engine, raw, c, engineName, isFinal, null);
  }

  /** ストリーミングのエンジンは前回の続きだけを送るため、スナップショットごとに変わる前処理(正規化・前後の無音)は掛けない。 */
  public static AsrEngine.Result recognize(AsrEngine engine, float[] raw, Config c, String engineName, boolean isFinal, String utteranceId) {
    var discarded = new AsrEngine.Result("", 0, 0);
    if (peak(raw) < c.minPeak()) return discarded;
    float[] pcm = engine.capabilities().nativeStreaming() ? raw : preprocess(raw, c, engineName);
    AsrEngine.Result result = engine.recognize(utteranceId, pcm, isFinal);
    boolean lowConfidence = result.scoredTokenCount() > 0
        && result.logProbabilitySum() / result.scoredTokenCount() < c.minAvgLogProbFor(engineName);
    return lowConfidence ? discarded : result;
  }

  public static float peak(float[] x) {
    float max = 0;
    for (float v : x) max = Math.max(max, Math.abs(v));
    return max;
  }

  public static float[] preprocess(float[] x, Config c, String engine) {
    float[] y = c.normalizes(engine) ? normalize(x, c.normalizeTargetDbfs(), c.normalizeMaxGainDb(), c.normalizePeak(), c.normalizeSilenceDbfs()) : x;
    return pad(y, c.padMsFor(engine));
  }

  /** RMS が silenceDbfs 未満の音声は、増幅するとモデルがノイズから文字を出力するため、そのまま返す。 */
  public static float[] normalize(float[] x, float targetDbfs, float maxGainDb, float peak, float silenceDbfs) {
    double sumSquares = 0, maxAbs = 0;
    for (float v : x) {
      sumSquares += (double) v * v;
      maxAbs = Math.max(maxAbs, Math.abs(v));
    }
    if (x.length == 0 || sumSquares == 0) return x;
    double rmsDb = 10 * Math.log10(sumSquares / x.length);
    if (rmsDb < silenceDbfs) return x;
    double gain = Math.min(Math.pow(10, (targetDbfs - rmsDb) / 20), Math.pow(10, maxGainDb / 20.0));
    gain = Math.min(gain, peak / maxAbs);
    float[] out = new float[x.length];
    for (int i = 0; i < out.length; i++) out[i] = (float) (x[i] * gain);
    return out;
  }

  /** 前後に無音を足す。音声が突然始まる・終わると、先頭や末尾の音を落とすモデルがあるため。 */
  public static float[] pad(float[] x, int ms) {
    int max = AsrEngine.MAX_INPUT_SECONDS * 16_000;
    if (x.length > max) return Arrays.copyOf(x, max);  // 発話は VAD の窓の単位で切るので、上限をわずかに超える
    int n = Math.min(ms * 16, (max - x.length) / 2);  // 長い発話は、入力の上限を超えない分だけ足す
    if (n <= 0) return x;
    float[] out = new float[x.length + 2 * n];
    System.arraycopy(x, 0, out, n, x.length);
    return out;
  }

  /** 先頭の bytes バイトだけを読み、伸び続ける録音ファイルを不変のスナップショットとして扱う。 */
  public static float[] read(String path, long bytes) throws IOException {
    byte[] b = new byte[(int) bytes];
    try (var f = new RandomAccessFile(path, "r")) { f.readFully(b); }
    var s = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
    float[] out = new float[s.remaining()];
    for (int i = 0; i < out.length; i++) out[i] = s.get(i) / 32768f;
    return out;
  }

  static void reap(Config c, Db db) throws IOException {
    int n = db.requeueStale(STALE_MS, c.retryMax());
    if (n > 0) log.warn("requeued {} stale jobs", n);
    db.deleteOrphanRoutes(c.failedAudioTtlMin() * 60_000L);
    for (String[] e : db.expired(c.audioTtlMin() * 60_000L, c.failedAudioTtlMin() * 60_000L)) {
      try {
        Files.deleteIfExists(Path.of(e[1]));
        db.deleteUtterance(e[0]);
      } catch (IOException ex) { log.warn("could not delete {}", e[1], ex); }  // 1 ファイルの失敗で残りの削除を止めない
    }
    // 孤児ファイル。どのジョブからも参照されないもの(例: 最初のジョブの登録前に capture が落ちた場合)
    long cutoff = System.currentTimeMillis() - 3_600_000;
    try (var ls = Files.list(c.audioDir())) {
      for (Path p : (Iterable<Path>) ls::iterator) {
        try {
          if (Files.getLastModifiedTime(p).toMillis() < cutoff && !db.knowsPath(p.toString())) Files.deleteIfExists(p);
        } catch (IOException ex) { log.warn("could not clean {}", p, ex); }
      }
    }
  }
}
