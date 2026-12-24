package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import koemoji.queue.Db;
import koemoji.Config;
import org.junit.jupiter.api.Test;

class WorkerTest {
  private static final float TOLERANCE = 1e-6f;

  private static Config of(Map<String, String> env) { return Config.of(env::get); }

  private static float[] filled(float v, int n) {
    float[] x = new float[n];
    Arrays.fill(x, v);
    return x;
  }

  private static void assertAllEqual(float expected, float[] actual) {
    for (int i = 0; i < actual.length; i++) assertEquals(expected, actual[i], TOLERANCE, "sample " + i);
  }

  @Test void slowStartNeedsAWaitStrictlyAboveTheThresholdAndIsOffAtZero() {
    assertFalse(Worker.slowStart(5_000, 5));
    assertTrue(Worker.slowStart(5_001, 5));
    assertFalse(Worker.slowStart(1_000_000, 0));
  }

  @Test void padAddsSilenceToBothEndsAtSixteenSamplesPerMs() {
    float[] out = Worker.pad(new float[] {1f, 2f}, 2);
    assertEquals(2 + 2 * 32, out.length);
    assertEquals(1f, out[32]);
    assertEquals(2f, out[33]);
    assertEquals(0f, out[0]);
    assertEquals(0f, out[out.length - 1]);
  }

  @Test void padOfZeroOrLessLeavesTheAudioUntouched() {
    float[] x = {1f};
    assertSame(x, Worker.pad(x, 0));
    assertSame(x, Worker.pad(x, -5));
  }

  @Test void normalizeAttenuatesLoudAudioToTheTargetRms() {
    assertAllEqual(0.1f, Worker.normalize(filled(0.5f, 100), -20f, 20f, 0.99f, -60f));
  }

  @Test void normalizeAmplifiesQuietAudioToTheTargetRmsWhenTheGainCapAllows() {
    assertAllEqual(0.1f, Worker.normalize(filled(0.01f, 100), -20f, 20f, 0.99f, -60f));
  }

  @Test void normalizeStopsAmplifyingAtTheGainCap() {
    assertAllEqual(0.03f, Worker.normalize(filled(0.003f, 100), -20f, 20f, 0.99f, -60f));
    assertAllEqual(0.01f * (float) Math.pow(10, 6 / 20.0), Worker.normalize(filled(0.01f, 100), -20f, 6f, 0.99f, -60f));
  }

  @Test void normalizeKeepsThePeakAtOrBelowTheLimit() {
    float[] x = new float[100];
    x[0] = 0.5f;
    float[] out = Worker.normalize(x, -20f, 20f, 0.99f, -60f);
    assertEquals(0.99f, out[0], TOLERANCE);
    float max = 0f;
    for (float v : out) max = Math.max(max, Math.abs(v));
    assertTrue(max <= 0.99f + TOLERANCE, "peak " + max);
  }

  @Test void normalizeAmplifiesAudioJustAboveTheSilenceGuard() {
    assertAllEqual(0.01953125f, Worker.normalize(filled(0.001953125f, 100), -20f, 20f, 0.99f, -60f));
  }

  @Test void normalizeLeavesAudioJustBelowTheSilenceGuardUntouched() {
    float[] quiet = filled(0.0009765625f, 100);
    assertSame(quiet, Worker.normalize(quiet, -20f, 20f, 0.99f, -60f));
  }

  @Test void normalizeSilenceGuardFollowsTheThreshold() {
    float[] x = filled(0.01f, 100);
    assertAllEqual(0.1f, Worker.normalize(x, -20f, 20f, 0.99f, -40.1f));
    assertSame(x, Worker.normalize(x, -20f, 20f, 0.99f, -39.9f));
  }

  @Test void normalizeReturnsSilenceAndEmptyAudioAsIs() {
    float[] silence = new float[100];
    assertSame(silence, Worker.normalize(silence, -20f, 20f, 0.99f, -60f));
    float[] empty = new float[0];
    assertSame(empty, Worker.normalize(empty, -20f, 20f, 0.99f, -60f));
  }

  @Test void normalizeDoesNotModifyItsInput() {
    float[] x = filled(0.5f, 100);
    Worker.normalize(x, -20f, 20f, 0.99f, -60f);
    assertArrayEquals(filled(0.5f, 100), x);
  }

  @Test void preprocessUsesTheConfiguredSilenceGuard() {
    float[] quiet = filled(0.01f, 100);
    var amplify = of(Map.of("ASR_NORMALIZE_ENGINES", "sensevoice", "ASR_NORMALIZE_SILENCE_DBFS", "-60"));
    assertAllEqual(0.1f, Worker.preprocess(quiet, amplify, "sensevoice"));
    var guard = of(Map.of("ASR_NORMALIZE_ENGINES", "sensevoice", "ASR_NORMALIZE_SILENCE_DBFS", "-30"));
    assertSame(quiet, Worker.preprocess(quiet, guard, "sensevoice"));
  }

  @Test void preprocessOnlyPadsEnginesWithoutNormalization() {
    var c = of(Map.of("ASR_PAD_MS", "2", "ASR_NORMALIZE_ENGINES", "reazon-ja"));
    float[] x = filled(0.5f, 4);
    assertArrayEquals(Worker.pad(x, 2), Worker.preprocess(x, c, "sensevoice"));
  }

  @Test void preprocessNormalizesBeforePaddingForEnginesWithNormalization() {
    var c = of(Map.of("ASR_PAD_MS", "1", "ASR_NORMALIZE_ENGINES", "reazon-ja"));
    float[] out = Worker.preprocess(filled(0.5f, 4), c, "reazon-ja");
    assertEquals(4 + 2 * 16, out.length);
    for (int i = 0; i < 16; i++) assertEquals(0f, out[i], "leading pad " + i);
    for (int i = 16; i < 20; i++) assertEquals(0.1f, out[i], TOLERANCE, "sample " + i);
    for (int i = 20; i < out.length; i++) assertEquals(0f, out[i], "trailing pad " + i);
  }

  @Test void preprocessPadsEachEngineWithItsOwnLength() {
    var c = of(Map.of("ASR_PAD_MS", "300", "ASR_PAD_MS_BY_ENGINE", "reazon-ja:600"));
    float[] x = filled(0.5f, 4);
    assertEquals(4 + 2 * 9600, Worker.preprocess(x, c, "reazon-ja").length);
    assertEquals(4 + 2 * 4800, Worker.preprocess(x, c, "sensevoice").length);
  }

  @Test void paddingIsCutSoThatTheInputStaysWithinTheEngineLimit() {
    int limit = AsrEngine.MAX_INPUT_SECONDS * 16_000;
    assertEquals(limit, Worker.pad(new float[limit - 1600], 300).length);
    assertEquals(limit, Worker.pad(new float[limit], 300).length);
    assertEquals(16_000 + 2 * 4_800, Worker.pad(new float[16_000], 300).length);
  }

  private static final class RecordingEngine implements AsrEngine {
    final java.util.List<String> calls = new java.util.ArrayList<>();
    final java.util.List<Float> peaks = new java.util.ArrayList<>();
    final Result result;

    RecordingEngine(Result result) { this.result = result; }

    @Override public Capabilities capabilities() { return new Capabilities("recording", false); }
    @Override public Result recognize(String utteranceId, float[] samples, boolean isFinal) { return record(isFinal ? "final" : "partial", samples); }
    @Override public void close() {}

    private Result record(String kind, float[] samples) {
      calls.add(kind);
      peaks.add(Worker.peak(samples));
      return result;
    }
  }

  private static final AsrEngine.Result DISCARDED = new AsrEngine.Result("", 0, 0);

  @Test void peakIsTheLargestAbsoluteSampleAndZeroForEmptyAudio() {
    assertEquals(0f, Worker.peak(new float[0]));
    assertEquals(0.5f, Worker.peak(new float[] {0.25f, -0.5f, 0.1f}));
  }

  @Test void recognizeDiscardsAudioWhosePeakIsBelowTheThresholdWithoutRunningTheEngine() {
    var engine = new RecordingEngine(new AsrEngine.Result("あれ", -1, 2));
    var c = of(Map.of("ASR_MIN_PEAK", "0.25"));
    assertEquals(DISCARDED, Worker.recognize(engine, filled(0.2f, 10), c, "reazon-ja", true));
    assertEquals(DISCARDED, Worker.recognize(engine, filled(-0.2f, 10), c, "reazon-ja", false));
    assertEquals(java.util.List.of(), engine.calls);
  }

  @Test void recognizeKeepsAudioWhosePeakEqualsTheThreshold() {
    var result = new AsrEngine.Result("こんにちは", -1, 5);
    var engine = new RecordingEngine(result);
    assertSame(result, Worker.recognize(engine, filled(0.25f, 10), of(Map.of("ASR_MIN_PEAK", "0.25")), "sensevoice", true));
    assertEquals(java.util.List.of("final"), engine.calls);
  }

  @Test void recognizeWithAZeroPeakThresholdRunsTheEngineOnSilence() {
    var result = new AsrEngine.Result("あ", -1, 1);
    var engine = new RecordingEngine(result);
    assertSame(result, Worker.recognize(engine, new float[10], of(Map.of("ASR_MIN_PEAK", "0")), "sensevoice", false));
    assertEquals(java.util.List.of("partial"), engine.calls);
  }

  @Test void recognizeJudgesThePeakBeforeNormalizationAmplifiesIt() {
    var engine = new RecordingEngine(new AsrEngine.Result("あれ", -1, 2));
    var c = of(Map.of("ASR_NORMALIZE_ENGINES", "sensevoice"));
    assertEquals(DISCARDED, Worker.recognize(engine, filled(0.04f, 100), c, "sensevoice", true));
    assertEquals(java.util.List.of(), engine.calls);
    Worker.recognize(engine, filled(0.06f, 100), c, "sensevoice", true);
    assertEquals(java.util.List.of(0.1f), engine.peaks);
  }

  @Test void recognizeDiscardsOnlyOutputBelowTheEnginesMeanLogProbability() {
    var c = of(Map.of("ASR_MIN_AVG_LOG_PROB_BY_ENGINE", "reazon-ja:-0.5"));
    float[] speech = filled(0.5f, 10);
    var low = new RecordingEngine(new AsrEngine.Result("あれ", -1.01, 2));
    assertEquals(DISCARDED, Worker.recognize(low, speech, c, "reazon-ja", true));
    assertEquals(DISCARDED, Worker.recognize(low, speech, c, "reazon-ja", false));
    assertEquals(java.util.List.of("final", "partial"), low.calls);
    var boundary = new AsrEngine.Result("あれ", -1.0, 2);
    assertSame(boundary, Worker.recognize(new RecordingEngine(boundary), speech, c, "reazon-ja", true));
    var otherEngine = new AsrEngine.Result("あれ", -10, 2);
    assertSame(otherEngine, Worker.recognize(new RecordingEngine(otherEngine), speech, c, "sensevoice", true));
    var unscored = new AsrEngine.Result("あれ", 0, 0);
    assertSame(unscored, Worker.recognize(new RecordingEngine(unscored), speech, c, "reazon-ja", true));
  }

  @Test void preprocessWithoutNewSettingsMatchesThePlainPad() {
    var c = of(Map.of("ASR_PAD_MS", "300"));
    float[] x = filled(0.25f, 8);
    assertArrayEquals(Worker.pad(x, 300), Worker.preprocess(x, c, "sensevoice"));
    assertArrayEquals(Worker.pad(x, 300), Worker.preprocess(x, c, "reazon-ja"));
  }

  private static final Db.Job JOB = new Db.Job(1, "u", 1, true, "/x", 0, 0, 0);

  @Test void aWorkerInTheMiddleOfAClaimIsNotIdle() throws Exception {
    var worker = new Worker();
    var inClaim = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var caller = new Thread(() -> worker.tryClaim(() -> {
      inClaim.countDown();
      try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
      return Optional.empty();
    }));
    caller.start();
    assertTrue(inClaim.await(5, TimeUnit.SECONDS));
    assertFalse(worker.isIdle());
    release.countDown();
    caller.join(5_000);
    assertTrue(worker.isIdle());
  }

  @Test void aClaimedJobKeepsTheWorkerBusyUntilItIsReleased() {
    var worker = new Worker();
    assertEquals(Optional.of(JOB), worker.tryClaim(() -> Optional.of(JOB)));
    assertFalse(worker.isIdle());
  }

  @Test void noClaimIsAttemptedWhileClaimsAreStopped() {
    var worker = new Worker();
    worker.stopClaims();
    assertEquals(Optional.empty(), worker.tryClaim(() -> { throw new AssertionError("claimed while stopped"); }));
    assertTrue(worker.isIdle());
    worker.resumeClaims();
    assertEquals(Optional.of(JOB), worker.tryClaim(() -> Optional.of(JOB)));
  }

  @Test void aFailingClaimDoesNotLeaveTheWorkerBusy() {
    var worker = new Worker();
    assertThrows(IllegalStateException.class, () -> worker.tryClaim(() -> { throw new IllegalStateException("db busy"); }));
    assertTrue(worker.isIdle());
  }

  @Test void inputLongerThanTheEngineLimitIsCutToIt() {
    assertEquals(480_000, Worker.pad(new float[480_256], 300).length);
    assertEquals(480_000, Worker.pad(new float[480_256], 0).length);
  }
}
