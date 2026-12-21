package koemoji;

import com.k2fsa.sherpa.onnx.WaveReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import koemoji.asr.Models;
import org.junit.jupiter.api.Assumptions;

/** モデルを要するテストの前提。REQUIRE_MODEL_TESTS=1 のときはモデルを取得して必ず動かし(取得できなければ失敗)、そうでなければモデルがないときだけスキップする。必須かどうかの判定はここだけが持つ。 */
public final class ModelFixtures {
  public static final boolean REQUIRED = "1".equals(System.getenv("REQUIRE_MODEL_TESTS"));
  private static final Path SENSEVOICE_WAV = Path.of("data/models/sensevoice/test_wavs/ja.wav");

  private ModelFixtures() {}

  public static void vad() {
    if (REQUIRED) Models.ensureCapture(Config.of(Map.of("MODE", "capture")::get));
    else Assumptions.assumeTrue(Files.exists(Path.of("data/models/silero_vad.onnx")), "model not downloaded: silero_vad.onnx");
  }

  /** {@code c} の worker のエンジンのモデル。{@code dir} は、その取得先のディレクトリ。 */
  public static void workers(Config c, Path dir) {
    if (REQUIRED) Models.ensureWorkers(c);
    else Assumptions.assumeTrue(Files.isDirectory(dir), "model not downloaded: " + dir);
  }

  public static void sensevoice() {
    var c = Config.of(Map.of("MODE", "worker", "WORKER_ENGINES", "sensevoice")::get);
    workers(c, c.modelsDir().resolve("sensevoice"));
  }

  /** sensevoice のアーカイブに入っている日本語の音声(16 kHz モノラル)。 */
  public static short[] jaWav() {
    sensevoice();
    float[] x = new WaveReader(SENSEVOICE_WAV.toString()).getSamples();
    short[] out = new short[x.length];
    for (int i = 0; i < out.length; i++) out[i] = (short) Math.max(-32768, Math.min(32767, Math.round(x[i] * 32768f)));
    return out;
  }
}
