package koemoji.capture;

import static org.junit.jupiter.api.Assertions.*;

import koemoji.Config;
import koemoji.queue.Db;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 48 kHz から 16 kHz へのダウンサンプルを、VAD に渡る窓の波形で確かめる(モデルは要らない)。 */
class UserPipelineResampleTest {
  private static final int PACKET_FRAMES = 960;  // 20 ms
  private static final double AMPLITUDE = 0.5;

  private final AtomicLong clock = new AtomicLong(1_000_000);
  private final List<float[]> windows = new ArrayList<>();
  private UserPipeline p;
  private long frame;

  @BeforeEach void setUp() throws Exception {
    var tmp = Files.createTempDirectory("cwresample");
    var env = Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString(), "ASR_ENGINES", "a");
    var c = Config.of(env::get);
    Files.createDirectories(c.audioDir());
    p = new UserPipeline(c, new Db(c), "u", id -> {}, new UserPipeline.VadDetector() {
      @Override public float compute(float[] samples) { windows.add(samples.clone()); return 1f; }
      @Override public void reset() {}
      @Override public void release() {}
    }, clock::get);
  }

  private static short sample(double hz, long n) {
    return (short) Math.round(AMPLITUDE * 32768 * Math.sin(2 * Math.PI * hz * n / 48000));
  }

  private void feedPacket(java.util.function.LongToIntFunction left) {
    var b = ByteBuffer.allocate(PACKET_FRAMES * 4);
    for (int i = 0; i < PACKET_FRAMES; i++, frame++) {
      short s = (short) left.applyAsInt(frame);
      b.putShort(s).putShort(s);
    }
    clock.addAndGet(20);
    p.accept(b.array());
  }

  private void feedSine(double hz, int packets) {
    for (int i = 0; i < packets; i++) feedPacket(n -> sample(hz, n));
  }

  /** 最初の窓(FIR の立ち上がりを含む)を除いた全窓の RMS。 */
  private double rmsAfterWarmup() {
    double sum = 0;
    long count = 0;
    for (float[] w : windows.subList(1, windows.size())) {
      for (float v : w) { sum += (double) v * v; count++; }
    }
    return Math.sqrt(sum / count);
  }

  /** 同じ入力を、3 サンプルの単純平均で間引いた場合の出力 RMS(FIR との比較の基準)。 */
  private static double boxAverageRms(double hz, int packets) {
    double sum = 0;
    long count = 0;
    int outputs = packets * PACKET_FRAMES / 3;
    for (int k = 512; k < outputs; k++) {
      double v = (sample(hz, 3L * k) + sample(hz, 3L * k + 1) + sample(hz, 3L * k + 2)) / 3.0 / 32768;
      sum += v * v; count++;
    }
    return Math.sqrt(sum / count);
  }

  @Test void aToneAboveTheNewNyquistIsAttenuatedFarMoreThanByAveraging() {
    feedSine(12000, 100);
    assertTrue(windows.size() > 10);
    assertTrue(rmsAfterWarmup() < boxAverageRms(12000, 100) / 10,
        "fir=" + rmsAfterWarmup() + " box=" + boxAverageRms(12000, 100));
  }

  @Test void aSpeechBandToneKeepsItsLevel() {
    feedSine(1000, 100);
    assertEquals(AMPLITUDE / Math.sqrt(2), rmsAfterWarmup(), AMPLITUDE / Math.sqrt(2) * 0.05);
  }

  @Test void nothingFromBeforeASilentGapLeaksIntoTheNextAudio() {
    feedSine(1000, 10);
    int before = windows.size();
    clock.addAndGet(250);
    for (int i = 0; i < 3; i++) feedPacket(n -> 0);
    assertTrue(windows.size() > before);
    for (float[] w : windows.subList(before, windows.size())) {
      for (float v : w) assertEquals(0f, v);
    }
  }
}
