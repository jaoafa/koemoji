package koemoji.capture;

import koemoji.Config;
import koemoji.queue.Db;

import com.k2fsa.sherpa.onnx.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * ユーザーごとの音声パイプライン。48 kHz ステレオ big-endian PCM を 16 kHz モノラルにし、Silero VAD で発話を検出して発話ファイル(追記のみの s16le)へ書き、partial/final のジョブをキューへ登録する。
 * 音声は JDA のスレッド、tick() はスケジューラのスレッドから呼ばれるため、メソッドはすべて synchronized にしている。
 */
public final class UserPipeline implements Closeable {
  public static final int WIN = 512;           // 16 kHz での Silero のウィンドウ長 (32 ms)
  private static final int WIN_MS = 32;
  private static final int GAP_MS = 200;

  private static final int PCM_BYTES_PER_MS = 192;  // 48 kHz ステレオ 16 bit

  private final Config c;
  private final Db db;
  private final LongSupplier clock;
  /** DB への書き込みを順に実行する。音声受信スレッドを DB のロック待ちで止めないため。 */
  private final Executor writer;
  private final BiConsumer<String, Long> onUtterance;
  private final VadDetector vad;
  private final float[] win = new float[WIN];
  private int winFill;
  private final ArrayDeque<short[]> preroll = new ArrayDeque<>();
  private final short[] cur = new short[WIN];

  private static final int DECIMATE = 3;       // 48 kHz から 16 kHz へ
  private static final int FIR_TAPS = 96;
  /** 16 kHz の Nyquist(8 kHz)より上を落とす低域通過。間引く前に落とさないと、8 kHz 以上の成分が折り返す。 */
  private static final float[] FIR = lowPass(FIR_TAPS, 7200.0 / 48000.0);
  private final float[] history = new float[FIR_TAPS];  // 48 kHz モノラルの直近のサンプル(循環)
  private int historyPos, phase;

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UserPipeline.class);
  private final String name;
  private final Long userId;
  private float maxProb;
  private int winCount;
  private int speechRun, silenceRun;
  private String utt;
  private long utteranceStartedAtMs;
  private Path path;
  OutputStream out;
  private long bytes;
  private int rev;
  private AtomicBoolean registered;
  private long lastAudioMs;
  private static final class Partial {
    long at;
    long bytes;

    Partial(long at) { this.at = at; }
  }

  /** 間隔がエンジンごとに違うので、直前の partial の登録時刻と、そのとき書き出し済みだったバイト数はエンジンごとに持つ。 */
  private final Map<String, Partial> partials = new HashMap<>();
  private long driftMs, lastPacketMs;
  private boolean closed;

  public UserPipeline(Config c, Db db, String name, Consumer<String> onUtterance) {
    this(c, db, name, onUtterance, silero(c));
  }

  static UserPipeline withUtteranceStartTime(Config c, Db db, String name, long userId, BiConsumer<String, Long> onUtterance, Executor writer) {
    return new UserPipeline(c, db, name, userId, onUtterance, silero(c), System::currentTimeMillis, writer);
  }

  UserPipeline(Config c, Db db, String name, Consumer<String> onUtterance, VadDetector vad) {
    this(c, db, name, onUtterance, vad, System::currentTimeMillis);
  }

  UserPipeline(Config c, Db db, String name, Consumer<String> onUtterance, VadDetector vad, LongSupplier clock) {
    this(c, db, name, null, (id, startedAtMs) -> onUtterance.accept(id), vad, clock, Runnable::run);
  }

  UserPipeline(Config c, Db db, String name, long userId, Consumer<String> onUtterance, VadDetector vad, LongSupplier clock) {
    this(c, db, name, userId, (id, startedAtMs) -> onUtterance.accept(id), vad, clock, Runnable::run);
  }

  UserPipeline(Config c, Db db, String name, Long userId, BiConsumer<String, Long> onUtterance, VadDetector vad, LongSupplier clock, Executor writer) {
    this.name = name; this.writer = writer; this.userId = userId; this.c = c; this.db = db; this.onUtterance = onUtterance;
    this.vad = vad; this.clock = clock;
  }

  private static VadDetector silero(Config c) {
    var silero = SileroVadModelConfig.builder().setModel(c.vadModel().toString()).setThreshold(c.vadThreshold())
        .setWindowSize(WIN).build();
    var model = new Vad(VadModelConfig.builder().setSileroVadModelConfig(silero).setSampleRate(16000).setNumThreads(1).setDebug(false).build());
    return new VadDetector() {
      @Override public float compute(float[] samples) { return model.compute(samples); }
      @Override public void reset() { model.reset(); }
      @Override public void release() { model.release(); }
    };
  }

  /** @param pcm 48 kHz ステレオ 16 bit の big-endian(JDA の出力形式) */
  public synchronized void accept(byte[] pcm) {
    if (closed) return;  // VAD はネイティブで close() が解放するため、遅れて届いたパケットで触らない
    long now = clock.getAsLong();
    if (now - lastAudioMs > GAP_MS) { winFill = 0; Arrays.fill(history, 0f); historyPos = 0; phase = 0; }  // 無音の間、Discord は何も送ってこない
    else if (utt != null) driftMs = Math.max(0, driftMs + (now - lastAudioMs) - lastPacketMs);  // 復号に失敗したパケットは届かず、遅れが戻らずに残る
    lastAudioMs = now;
    lastPacketMs = pcm.length / PCM_BYTES_PER_MS;
    ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.BIG_ENDIAN);
    while (b.remaining() >= 4) {
      history[historyPos] = (b.getShort() + b.getShort()) * 0.5f;
      historyPos = (historyPos + 1) % FIR_TAPS;
      if (++phase == DECIMATE) {
        phase = 0;
        short s = decimated();
        win[winFill] = s / 32768f; cur[winFill] = s;
        if (++winFill == WIN) { winFill = 0; window(); }
      }
    }
  }

  /** 最新のサンプルから過去へ FIR を掛けた、16 kHz の 1 サンプル。 */
  private short decimated() {
    float acc = 0;
    for (int k = 0, i = historyPos; k < FIR_TAPS; k++) {
      i = i == 0 ? FIR_TAPS - 1 : i - 1;
      acc += FIR[k] * history[i];
    }
    return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(acc)));
  }

  /** Hamming 窓付きの sinc。cutoff は標本化周波数に対する比で、係数の合計(DC ゲイン)が 1 になる。 */
  private static float[] lowPass(int taps, double cutoff) {
    double[] h = new double[taps];
    double sum = 0, mid = (taps - 1) / 2.0;
    for (int n = 0; n < taps; n++) {
      double x = n - mid;
      double sinc = x == 0 ? 2 * cutoff : Math.sin(2 * Math.PI * cutoff * x) / (Math.PI * x);
      h[n] = sinc * (0.54 - 0.46 * Math.cos(2 * Math.PI * n / (taps - 1)));
      sum += h[n];
    }
    float[] out = new float[taps];
    for (int n = 0; n < taps; n++) out[n] = (float) (h[n] / sum);
    return out;
  }

  private void window() {
    float prob = vad.compute(win);
    maxProb = Math.max(maxProb, prob);
    if (++winCount % 150 == 0) { log.info("vad {}: maxProb={} (threshold {})", name, maxProb, c.vadThreshold()); maxProb = 0; }
    boolean speech = prob >= c.vadThreshold();
    if (utt == null) {
      preroll.addLast(cur.clone());
      while (preroll.size() > Math.max(c.prerollMs() / WIN_MS, c.vadStartMs() / WIN_MS)) preroll.removeFirst();
      speechRun = speech ? speechRun + 1 : 0;
      if (speechRun >= Math.max(1, c.vadStartMs() / WIN_MS)) {
        if (begin()) for (short[] w : preroll) write(w);
        preroll.clear();
        speechRun = 0;
      }
      return;
    }
    write(cur);
    if (utt == null) return;  // 書き込みに失敗して発話を閉じ済み
    silenceRun = speech ? 0 : silenceRun + 1;
    if (silenceRun * WIN_MS >= c.vadEndSilenceMs()) finish();
    else if (bytes >= c.maxUtteranceMs() * 32L) { finish(); begin(); }  // 続きは新しい発話として扱う
  }

  /** @return 発話ファイルを作れなかったら false(開いたままのものは残らない) */
  private boolean begin() {
    String id = UUID.randomUUID().toString();
    Path p = c.audioDir().resolve(id + ".pcm");
    try { out = new BufferedOutputStream(new FileOutputStream(p.toFile())); }
    catch (IOException e) { log.warn("cannot create {}; dropping this utterance", p, e); return false; }
    utt = id; path = p; utteranceStartedAtMs = clock.getAsLong();
    bytes = 0; rev = 0; silenceRun = 0; speechRun = 0; driftMs = 0;
    registered = new AtomicBoolean();
    partials.clear();
    return true;
  }

  private void write(short[] w) {
    if (utt == null) return;
    try {
      var bb = ByteBuffer.allocate(w.length * 2).order(ByteOrder.LITTLE_ENDIAN);
      bb.asShortBuffer().put(w);
      out.write(bb.array());
      bytes += bb.capacity();
    } catch (IOException e) { abort(e); }
  }

  /**
   * ディスク障害時は、パケットのたびに失敗しないよう、書き込みをやめて次の発話を待つ。
   * partial をすでにキューへ登録していれば、書き出し済みの先頭部分に対する final で発話を閉じ、通常の経路で行とファイルを回収する。
   * 登録していなければ、ファイルを参照するものがないので削除する。
   * @return final を登録できた(または登録するものがなかった)なら true になる
   */
  private CompletableFuture<Boolean> abort(IOException e) {
    log.warn("utterance file failed; closing utterance {}", utt, e);
    try { out.close(); } catch (IOException ignored) {}
    try {
      if (rev > 0) { bytes = flushedBytes(); return enqueueAll(true); }
      path.toFile().delete();
      return CompletableFuture.completedFuture(true);
    } finally {
      utt = null; speechRun = 0;
      vad.reset();
    }
  }

  /** @return この発話の final を登録できた(または登録するものがなかった)なら true になる */
  private CompletableFuture<Boolean> finish() {
    try { out.close(); } catch (IOException e) { return abort(e); }
    try {
      if (bytes >= c.minUtteranceMs() * 32L || rev > 0) return enqueueAll(true);  // partial 登録済みなら、final で閉じないと表示側が待ち続ける
      path.toFile().delete();
      return CompletableFuture.completedFuture(true);
    } finally {
      utt = null; speechRun = 0;
      vad.reset();
    }
  }

  /** 設定されたエンジンごとに 1 つずつジョブを登録する(エンジン間の比較用)。リビジョンはエンジン間で共通。 */
  private CompletableFuture<Boolean> enqueueAll(boolean fin) {
    if (fin) log.info("utterance {} user {} audio_ms={} est_lost_ms={}", utt, name, bytes / 32, driftMs);
    return submit(fin, c.engines());
  }

  private CompletableFuture<Boolean> submit(boolean fin, List<String> engines) {
    String id = utt, file = path.toString();
    long length = bytes, startedAtMs = utteranceStartedAtMs;
    int revision = ++rev;
    AtomicBoolean done = registered;
    return CompletableFuture.supplyAsync(() -> {
      try {
        if (!done.get()) {  // ジョブより先に発話を通知する。失敗したら次のリビジョンでやり直す
          onUtterance.accept(id, startedAtMs);
          done.set(true);
        }
        db.enqueueAll(id, revision, fin, file, length, engines, userId);
        return true;
      } catch (RuntimeException e) {
        log.warn("enqueue failed; dropping utterance {} revision {}", id, revision, e);
        return false;
      }
    }, writer);
  }

  /** どれかのエンジンへ partial を登録した時点までのバイト数の最大値。そこまでは書き出し済みなので、書き込み失敗時の final はこの長さで閉じてよい。 */
  private long flushedBytes() {
    return partials.values().stream().mapToLong(st -> st.bytes).max().orElse(0);
  }

  /** 定期的に呼ばれる。エンジンごとの間隔で partial のジョブを登録し、ユーザーのパケットが途絶えたら発話を終える。 */
  public synchronized void tick() {
    if (utt == null) return;
    long now = clock.getAsLong();
    if (now - lastAudioMs >= c.vadEndSilenceMs()) { finish(); return; }
    boolean flushed = false;
    for (String e : c.engines()) {
      Partial state = partials.computeIfAbsent(e, k -> new Partial(utteranceStartedAtMs));
      if (now - state.at < c.partialMsFor(e) || bytes <= state.bytes) continue;
      if (!flushed) {
        try { out.flush(); } catch (IOException ex) { abort(ex); return; }
        flushed = true;
      }
      state.at = now; state.bytes = bytes;
      submit(false, List.of(e));
    }
  }

  /** 発話が開いておらず、idleMs 以上音声が届いていなければ true。パイプラインを解放してよい。 */
  public synchronized boolean idle(long idleMs) {
    return utt == null && clock.getAsLong() - lastAudioMs > idleMs;
  }

  @Override public synchronized void close() {
    closeForDrain();
  }

  /** @return 開いていた発話の final を登録できたなら true。すでに閉じていた、または発話が開いていなかったときも true */
  synchronized boolean closeForDrain() {
    if (closed) return true;
    closed = true;
    try { return utt == null || finish().join(); }
    finally { vad.release(); }
  }

  interface VadDetector {
    float compute(float[] samples);
    void reset();
    void release();
  }
}
