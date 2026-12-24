package koemoji.e2e;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class JudgeTest {
  @Test void fullSentencePasses() {
    assertTrue(Judge.passes("今日はとても良い天気ですので、公園へ散歩に行きます。"));
  }

  @Test void theRecordedResultOfEveryEnginePassesWithOneWordToSpare() {
    // reazon-ja と parakeet-ja の実際の結果から、判定語を 1 つ誤認識した場合
    assertTrue(Judge.passes("とてもよい天気ですので公園へ歩きに行きます"));
    assertTrue(Judge.passes("きょうはとてもよい天気ですので公演へ散歩にきます"));
  }

  @Test void atLeastMinMatchesPassAndFewerFail() {
    assertTrue(Judge.passes("今日は天気が良いので公園"));
    assertFalse(Judge.passes("今日は天気が良い"));
    assertFalse(Judge.passes(""));
  }

  @Test void aTranscriptCutAfterTheFirstHalfFails() {
    assertFalse(Judge.passes("今日はとても良い天気ですので"));
  }

  @Test void whitespaceAndPunctuationInsideAWordDoNotMatter() {
    assertTrue(Judge.passes("今 日、は 天。気 で 公 園 へ"));
  }

  @Test void fullWidthAndHalfWidthFormsAreEquivalent() {
    assertTrue(Judge.passes("今日 天気 公園"));
    assertTrue(Judge.passes("今日！天気？公園"));
  }
}
