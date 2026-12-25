package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ModelTableTest {
  private static final String H = "a".repeat(64);

  @Test void enginesAndDirectoriesAreDerivedFromTheTable() {
    assertEquals(Map.of(
        "sensevoice", "sensevoice",
        "reazon-ja-en", "sherpa-onnx-zipformer-ja-en-reazonspeech-2025-01-17",
        "reazon-ja", "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01",
        "qwen3-asr", "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
        "whisper-small", "sherpa-onnx-whisper-small",
        "whisper-turbo", "sherpa-onnx-whisper-turbo",
        "parakeet-ja", "sherpa-onnx-nemo-parakeet-tdt_ctc-0.6b-ja-35000-int8-20261225",
        "dolphin-small", "sherpa-onnx-dolphin-small-ctc-multi-lang-int8-2025-04-02"), SherpaEngine.DIRS);
  }

  @Test void theVadFileIsInTheTableButIsNotAnEngine() {
    assertFalse(SherpaEngine.DIRS.containsKey(ModelTable.VAD));
    var vad = ModelTable.ALL.get(ModelTable.VAD);
    assertEquals("silero_vad.onnx", vad.dir());
    assertEquals("silero_vad.onnx", vad.archive());
  }

  @Test void parseSkipsCommentsAndBlankLines() {
    var t = ModelTable.parse("# name\\tdir\n\nx\td\ta\t" + H + "\n");
    assertEquals(Map.of("x", new ModelTable.Entry("d", "a", H)), t);
  }

  @Test void parseReportsTheLineOfAWrongColumnCount() {
    var e = assertThrows(IllegalStateException.class, () -> ModelTable.parse("# c\nx\td\t" + H + "\n"));
    assertEquals("models.tsv line 2: expected 4 tab-separated columns but found 3", e.getMessage());
  }

  @Test void parseRejectsAMalformedHash() {
    var e = assertThrows(IllegalStateException.class, () -> ModelTable.parse("x\td\ta\tABC\n"));
    assertEquals("models.tsv line 1: sha256 must be 64 lowercase hex digits: ABC", e.getMessage());
  }

  @Test void parseRejectsADuplicateName() {
    var e = assertThrows(IllegalStateException.class, () -> ModelTable.parse("x\td\ta\t" + H + "\nx\te\tb\t" + H + "\n"));
    assertEquals("models.tsv line 2: duplicate name: x", e.getMessage());
  }
}
