package koemoji.asr;

import koemoji.Config;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/** 差し替え可能な ASR バックエンド。サンプルは 16 kHz モノラルで、[-1, 1] の float。 */
public interface AsrEngine extends AutoCloseable {
  /** ASR エンジンが 1 回に受け付ける入力の長さの上限(秒)。 */
  int MAX_INPUT_SECONDS = 30;

  record Result(String text, double logProbabilitySum, int scoredTokenCount) {}

  record Capabilities(String name, boolean nativeStreaming, int maxInputSeconds, boolean punctuation) {}

  Capabilities capabilities();
  Result recognizePartial(float[] samples);
  Result recognizeFinal(float[] samples);

  /** 発話をまたいで状態を持つエンジン向け。{@code utteranceId} は同じ発話のジョブで共通で、replay など不明なときは null。 */
  default Result recognizePartial(String utteranceId, float[] samples) { return recognizePartial(samples); }
  default Result recognizeFinal(String utteranceId, float[] samples) { return recognizeFinal(samples); }

  @Override void close();

  /** static フィールドにしない。SherpaEngine の初期化中にこのインターフェースが初期化され、DIRS が null のまま読まれるため。 */
  static Set<String> known() {
    var names = new TreeSet<>(SherpaEngine.DIRS.keySet());
    names.add(AzureMaiStreamingEngine.NAME);
    return Collections.unmodifiableSet(names);
  }

  static AsrEngine create(String name, Config c) {
    return name.equals(AzureMaiStreamingEngine.NAME) ? new AzureMaiStreamingEngine(c) : new SherpaEngine(name, c);
  }
}
