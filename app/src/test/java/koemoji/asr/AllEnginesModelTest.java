package koemoji.asr;

import static org.junit.jupiter.api.Assertions.assertFalse;

import koemoji.Config;
import koemoji.ModelFixtures;
import java.util.Map;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 通常の CI が実モデルで通さないエンジンを、生成して認識させる。モデルは合計で数 GB あるので、ALL_MODEL_TESTS=1 のときだけ取得して実行する。
 * sherpa-onnx やモデルの版を上げるときに流す。
 */
@EnabledIfEnvironmentVariable(named = "ALL_MODEL_TESTS", matches = "1")
class AllEnginesModelTest {
  @ParameterizedTest
  @ValueSource(strings = {"reazon-ja", "reazon-ja-en", "qwen3-asr", "whisper-small", "whisper-turbo", "dolphin-small"})
  void engineRecognizesJapaneseSpeech(String engine) {
    short[] pcm = ModelFixtures.jaWav();
    float[] samples = new float[pcm.length];
    for (int i = 0; i < pcm.length; i++) samples[i] = pcm[i] / 32768f;
    var c = Config.of(Map.of("MODE", "worker", "WORKER_ENGINES", engine, "ASR_LANGUAGE", "ja")::get);
    Models.ensureWorkers(c);

    try (AsrEngine asr = AsrEngine.create(engine, c)) {
      var text = asr.recognize(null, samples, true).text();
      System.out.println("RESULT " + engine + " " + text);
      assertFalse(text.isBlank(), engine + " recognized no text");
    }
  }
}
