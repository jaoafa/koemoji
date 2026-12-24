package koemoji;

import static org.junit.jupiter.api.Assertions.*;

import koemoji.asr.AsrEngine;
import koemoji.asr.AzureMaiStreamingEngine;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MainTest {
  private static Config config(Map<String, String> extra) throws Exception {
    var tmp = koemoji.TestDirs.create("cwmain");
    var env = new HashMap<>(extra);
    env.put("AUDIO_DIR", tmp.resolve("audio").toString());
    env.put("QUEUE_DB", tmp.resolve("q.db").toString());
    return Config.of(env::get);
  }

  private static final Map<String, String> AZURE_ENV = Map.of("AZURE_MAI_ENDPOINT", "https://example.services.ai.azure.com",
      "AZURE_MAI_API_KEY", "key", "AZURE_MAI_DEPLOYMENT_NAME", "deployment");

  @Test void onlyTheReplaySubcommandIsKnown() {
    assertNull(Main.subcommandError(new String[] {}));
    assertNull(Main.subcommandError(new String[] {"replay", "--engines", "sensevoice"}));
    assertEquals("Unknown subcommand: reply (known: replay, download-models)", Main.subcommandError(new String[] {"reply"}));
    assertNull(Main.subcommandError(new String[] {"download-models"}));
    assertEquals("Unknown subcommand: download-models x (known: replay, download-models)", Main.subcommandError(new String[] {"download-models", "x"}));
  }

  @Test void validateRejectsTtlAndBackoffThatWouldDeleteOrRetryImmediately() throws Exception {
    for (var bad : Map.of("AUDIO_TTL_MIN", "-1", "FAILED_AUDIO_TTL_MIN", "0", "RETRY_BACKOFF_MS", "-1").entrySet())
      assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of(bad.getKey(), bad.getValue()))), bad.getKey());
  }

  @Test void validateAcceptsDeletingAudioAsSoonAsItIsRecognized() {
    assertDoesNotThrow(() -> Main.validate(config(Map.of("AUDIO_TTL_MIN", "0"))));
  }

  @Test void validateRejectsUnknownEnginesAndEnginesWithoutWorker() throws Exception {
    assertThrows(IllegalStateException.class, () -> Main.validate(config(java.util.Map.of("ASR_ENGINES", "nope"))));
    assertThrows(IllegalStateException.class, () -> Main.validate(config(java.util.Map.of(
        "ASR_ENGINES", "sensevoice,reazon-ja", "WORKER_ENGINES", "sensevoice"))));
    assertDoesNotThrow(() -> Main.validate(config(java.util.Map.of("ASR_ENGINES", "sensevoice,reazon-ja"))));
    assertDoesNotThrow(() -> Main.validate(config(java.util.Map.of(
        "MODE", "capture", "ASR_ENGINES", "sensevoice,reazon-ja", "WORKER_ENGINES", "sensevoice"))));
  }

  @Test void validateRejectsAnUnknownEngineInThePartialIntervalList() throws Exception {
    assertRejected(Map.of("ASR_PARTIAL_MS_BY_ENGINE", "nope:500"),
        "Unknown engine: nope in ASR_PARTIAL_MS_BY_ENGINE (known: " + AsrEngine.known() + ")");
  }

  @Test void validateAcceptsTheAzureEngineOnOneThreadOnly() throws Exception {
    assertDoesNotThrow(() -> Main.validate(config(Map.of("ASR_ENGINES", AzureMaiStreamingEngine.NAME)), AZURE_ENV::get));
    assertRejected(Map.of("ASR_ENGINES", AzureMaiStreamingEngine.NAME, "WORKER_ENGINES", AzureMaiStreamingEngine.NAME + ":2"),
        "WORKER_ENGINES must run " + AzureMaiStreamingEngine.NAME + " on a single thread (its WebSocket session follows one thread)");
  }

  @Test void validateRejectsPerEngineSettingsThatTheStreamingEngineIgnores() throws Exception {
    String n = AzureMaiStreamingEngine.NAME;
    String tail = " must not name " + n + " (padding, normalization and confidence filtering do not apply to it)";
    assertRejected(Map.of("ASR_ENGINES", n, "ASR_PAD_MS_BY_ENGINE", n + ":500"), "ASR_PAD_MS_BY_ENGINE" + tail);
    assertRejected(Map.of("ASR_ENGINES", n, "ASR_NORMALIZE_ENGINES", n), "ASR_NORMALIZE_ENGINES" + tail);
    assertRejected(Map.of("ASR_ENGINES", n, "ASR_MIN_AVG_LOG_PROB_BY_ENGINE", n + ":-1"), "ASR_MIN_AVG_LOG_PROB_BY_ENGINE" + tail);
  }

  @Test void validateRejectsVadThresholdOutsideZeroToOne() throws Exception {
    for (String v : new String[] {"NaN", "-0.1", "1.1", "Infinity"})
      assertRejected(Map.of("VAD_THRESHOLD", v), "VAD_THRESHOLD must be a finite number in [0, 1]: " + Float.parseFloat(v));
    for (String v : new String[] {"0", "0.5", "1"})
      assertDoesNotThrow(() -> Main.validate(config(Map.of("VAD_THRESHOLD", v))));
  }

  @Test void validateRejectsNonPositiveIntervalsAndThreadCounts() throws Exception {
    for (String key : new String[] {"PARTIAL_INTERVAL_MS", "ASR_THREADS"}) {
      assertRejected(Map.of(key, "0"), key + " must be positive: 0");
      assertRejected(Map.of(key, "-3"), key + " must be positive: -3");
      assertDoesNotThrow(() -> Main.validate(config(Map.of(key, "1"))));
    }
  }

  @Test void validateRejectsNegativeValuesWhereZeroIsMeaningful() throws Exception {
    for (String key : new String[] {"RETRY_MAX", "VAD_START_MS", "MIN_UTTERANCE_MS", "VAD_PREROLL_MS"}) {
      assertRejected(Map.of(key, "-1"), key + " must not be negative: -1");
      assertDoesNotThrow(() -> Main.validate(config(Map.of(key, "0"))));
    }
  }

  @Test void validateRejectsAnUtteranceLongerThanTheEnginesAccept() throws Exception {
    assertRejected(Map.of("MAX_UTTERANCE_MS", "30001"), "MAX_UTTERANCE_MS must be at most 30000: 30001");
    assertRejected(Map.of("MAX_UTTERANCE_MS", "0"), "MAX_UTTERANCE_MS must be positive: 0");
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MAX_UTTERANCE_MS", "30000"))));
  }

  @Test void validateRejectsAnEngineNamedTwiceInAsrEnginesButNotRepeatedWorkers() throws Exception {
    assertRejected(Map.of("ASR_ENGINES", "sensevoice,sensevoice"), "ASR_ENGINES must not name an engine twice: sensevoice");
    assertDoesNotThrow(() -> Main.validate(config(Map.of("ASR_ENGINES", "sensevoice", "WORKER_ENGINES", "sensevoice:2"))));
  }

  private static void assertRejected(Map<String, String> env, String message) {
    var e = assertThrows(IllegalStateException.class, () -> Main.validate(config(env), AZURE_ENV::get));
    assertEquals(message, e.getMessage());
  }

  @Test void validateRequiresTheAzureSettingsOnlyWhereTheAzureWorkerRuns() throws Exception {
    var azure = Map.of("ASR_ENGINES", AzureMaiStreamingEngine.NAME);
    for (String key : AZURE_ENV.keySet()) {
      var without = new HashMap<>(AZURE_ENV);
      without.remove(key);
      var e = assertThrows(IllegalStateException.class, () -> Main.validate(config(azure), without::get));
      assertEquals(key + " is required for engine " + AzureMaiStreamingEngine.NAME, e.getMessage());
    }
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", "capture", "ASR_ENGINES", AzureMaiStreamingEngine.NAME)), k -> null));
  }

  @Test void aWorkerThatFailsToStartKeepsTheBotFromStarting() throws Exception {
    var failure = new IllegalStateException("model missing");
    var botStarted = new java.util.concurrent.atomic.AtomicBoolean();
    var thrown = assertThrows(IllegalStateException.class, () -> Main.start(config(Map.of("MODE", "all")),
        () -> { throw failure; }, () -> { botStarted.set(true); return null; }));
    assertSame(failure, thrown);
    assertFalse(botStarted.get());
  }

  @Test void errorsFromTheWorkerStartPropagateUnwrapped() throws Exception {
    var failure = new UnsatisfiedLinkError("native lib");
    var thrown = assertThrows(UnsatisfiedLinkError.class, () -> Main.start(config(Map.of("MODE", "all")),
        () -> { throw failure; }, () -> null));
    assertSame(failure, thrown);
  }

  @Test void theWorkerStartsBeforeTheBot() throws Exception {
    var order = new java.util.ArrayList<String>();
    Main.start(config(Map.of("MODE", "all")), () -> { order.add("worker"); return null; }, () -> { order.add("bot"); return null; });
    assertEquals(java.util.List.of("worker", "bot"), order);
  }

  @Test void onlyTheServicesTheModeRunsAreStarted() throws Exception {
    var order = new java.util.ArrayList<String>();
    Main.start(config(Map.of("MODE", "worker")), () -> { order.add("worker"); return null; }, () -> { order.add("bot"); return null; });
    Main.start(config(Map.of("MODE", "capture")), () -> { order.add("worker"); return null; }, () -> { order.add("bot"); return null; });
    assertEquals(java.util.List.of("worker", "bot"), order);
  }

  @Test void validateRejectsAnUnknownEngineInTheDecodingMethodList() throws Exception {
    assertRejected(Map.of("ASR_DECODING_METHOD_BY_ENGINE", "nope:greedy_search"),
        "Unknown engine: nope in ASR_DECODING_METHOD_BY_ENGINE (known: " + AsrEngine.known() + ")");
  }

  @Test void validateRejectsADecodingMethodTheWorkersCannotRun() throws Exception {
    var unsupported = "Decoding method modified_beam_search is not supported by engine sensevoice (transducer engines only: [reazon-ja, reazon-ja-en])";
    assertRejected(Map.of("ASR_ENGINES", "sensevoice,reazon-ja", "ASR_DECODING_METHOD", "modified_beam_search"), unsupported);
    assertDoesNotThrow(() -> Main.validate(config(Map.of("ASR_ENGINES", "sensevoice,reazon-ja",
        "ASR_DECODING_METHOD_BY_ENGINE", "reazon-ja:modified_beam_search"))));
    assertRejected(Map.of("MODE", "worker", "ASR_ENGINES", "reazon-ja", "WORKER_ENGINES", "sensevoice",
        "ASR_DECODING_METHOD_BY_ENGINE", "sensevoice:modified_beam_search"), unsupported);
  }

  @Test void validateChecksTheDecodingMethodOnlyForEnginesThisProcessRuns() throws Exception {
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", "worker", "ASR_ENGINES", "sensevoice,reazon-ja",
        "WORKER_ENGINES", "reazon-ja", "ASR_DECODING_METHOD", "modified_beam_search"))));
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", "capture", "ASR_ENGINES", "sensevoice",
        "ASR_DECODING_METHOD", "modified_beam_search"))));
  }

  @Test void validateRejectsAnUnknownEngineInTheBlankPenaltyList() throws Exception {
    assertRejected(Map.of("ASR_BLANK_PENALTY_BY_ENGINE", "nope:1.0"),
        "Unknown engine: nope in ASR_BLANK_PENALTY_BY_ENGINE (known: " + AsrEngine.known() + ")");
  }

  @Test void validateRejectsAnUnknownEngineInTheMinAvgLogProbList() throws Exception {
    assertRejected(Map.of("ASR_MIN_AVG_LOG_PROB_BY_ENGINE", "nope:-0.5"),
        "Unknown engine: nope in ASR_MIN_AVG_LOG_PROB_BY_ENGINE (known: " + AsrEngine.known() + ")");
  }

  @Test void validateRejectsABlankPenaltyTheWorkersCannotUse() throws Exception {
    var unsupported = "Blank penalty 1.0 is not supported by engine sensevoice (transducer engines only: [reazon-ja, reazon-ja-en])";
    assertRejected(Map.of("ASR_ENGINES", "sensevoice,reazon-ja", "ASR_BLANK_PENALTY_BY_ENGINE", "sensevoice:1.0"), unsupported);
    assertDoesNotThrow(() -> Main.validate(config(Map.of("ASR_ENGINES", "sensevoice,reazon-ja",
        "ASR_BLANK_PENALTY_BY_ENGINE", "reazon-ja:1.0,sensevoice:0"))));
  }

  @Test void validateChecksTheBlankPenaltyOnlyForEnginesThisProcessRuns() throws Exception {
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", "worker", "ASR_ENGINES", "sensevoice,reazon-ja",
        "WORKER_ENGINES", "reazon-ja", "ASR_BLANK_PENALTY_BY_ENGINE", "sensevoice:1.0"))));
    assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", "capture", "ASR_ENGINES", "sensevoice",
        "ASR_BLANK_PENALTY_BY_ENGINE", "sensevoice:1.0"))));
  }

  @Test void validateRejectsConfigsThatWouldDoNothing() throws Exception {
    assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of("ASR_ENGINES", ","))));
    assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of("MODE", "worker", "WORKER_ENGINES", "sensevoice:0"))));
    assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of("MAX_UTTERANCE_MS", "0"))));
    assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of("VAD_END_SILENCE_MS", "0"))));
  }

  private static void assertRejected(String key, String value, String named) throws Exception {
    var e = assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of(key, value))), key + "=" + value);
    assertTrue(e.getMessage().contains(named), e.getMessage());
  }

  @Test void validateRejectsUnknownEnginesInThePreprocessingSettings() throws Exception {
    assertRejected("ASR_PAD_MS_BY_ENGINE", "nope:100", "ASR_PAD_MS_BY_ENGINE");
    assertRejected("ASR_PAD_MS_BY_ENGINE", "nope:100", "nope");
    assertRejected("ASR_NORMALIZE_ENGINES", "nope", "ASR_NORMALIZE_ENGINES");
    assertRejected("ASR_NORMALIZE_ENGINES", "sensevoice,nope", "nope");
  }

  @Test void validateRejectsNegativePadding() throws Exception {
    assertRejected("ASR_PAD_MS", "-1", "ASR_PAD_MS");
    assertRejected("ASR_PAD_MS_BY_ENGINE", "sensevoice:-5", "ASR_PAD_MS_BY_ENGINE");
    assertRejected("ASR_PAD_MS_BY_ENGINE", "sensevoice:-5", "sensevoice:-5");
  }

  @Test void validateRejectsOutOfRangeNormalizationValues() throws Exception {
    assertRejected("ASR_NORMALIZE_MAX_GAIN_DB", "-1", "ASR_NORMALIZE_MAX_GAIN_DB");
    assertRejected("ASR_NORMALIZE_PEAK", "0", "ASR_NORMALIZE_PEAK");
    assertRejected("ASR_NORMALIZE_PEAK", "1.5", "ASR_NORMALIZE_PEAK");
    assertRejected("ASR_NORMALIZE_TARGET_DBFS", "3", "ASR_NORMALIZE_TARGET_DBFS");
  }

  @Test void validateRejectsNonFiniteNormalizationValues() throws Exception {
    assertRejected("ASR_NORMALIZE_TARGET_DBFS", "NaN", "ASR_NORMALIZE_TARGET_DBFS");
    assertRejected("ASR_NORMALIZE_MAX_GAIN_DB", "Infinity", "ASR_NORMALIZE_MAX_GAIN_DB");
    assertRejected("ASR_NORMALIZE_PEAK", "NaN", "ASR_NORMALIZE_PEAK");
  }

  @Test void validateAcceptsPreprocessingSettings() throws Exception {
    assertDoesNotThrow(() -> Main.validate(config(Map.of(
        "ASR_PAD_MS", "300", "ASR_PAD_MS_BY_ENGINE", "reazon-ja:600,sensevoice:0",
        "ASR_NORMALIZE_ENGINES", "reazon-ja", "ASR_NORMALIZE_TARGET_DBFS", "-23",
        "ASR_NORMALIZE_MAX_GAIN_DB", "0", "ASR_NORMALIZE_PEAK", "1"))));
    assertDoesNotThrow(() -> Main.validate(config(Map.of("ASR_PAD_MS_BY_ENGINE", "whisper-small:100"))));
  }

  @Test void validateRejectsUnknownMode() throws Exception {
    assertThrows(IllegalStateException.class, () -> Main.validate(config(Map.of("MODE", "workers"))));
    for (String m : new String[] {"all", "capture", "worker"}) assertDoesNotThrow(() -> Main.validate(config(Map.of("MODE", m))));
  }

  @Test void validateRejectsE2eModeWithoutCapture() throws Exception {
    var e2e = java.util.Map.of("E2E_MODE", "true", "E2E_GUILD_ID", "1", "E2E_VOICE_CHANNEL_ID", "2", "E2E_ENGINE_CHANNELS", "sensevoice:3");
    Main.validate(config(e2e));
    var worker = new HashMap<>(e2e);
    worker.put("MODE", "worker");
    assertThrows(IllegalStateException.class, () -> Main.validate(config(worker)));
  }

  @Test void validateRequiresAChannelForExactlyTheConfiguredEngines() throws Exception {
    var base = new HashMap<>(java.util.Map.of("E2E_MODE", "true", "E2E_GUILD_ID", "1", "E2E_VOICE_CHANNEL_ID", "2"));
    base.put("ASR_ENGINES", "sensevoice,reazon-ja");
    var both = new HashMap<>(base);
    both.put("E2E_ENGINE_CHANNELS", "sensevoice:3,reazon-ja:4");
    Main.validate(config(both));
    var missing = new HashMap<>(base);
    missing.put("E2E_ENGINE_CHANNELS", "sensevoice:3");
    assertThrows(IllegalStateException.class, () -> Main.validate(config(missing)));
    var extra = new HashMap<>(both);
    extra.put("ASR_ENGINES", "sensevoice");
    extra.put("WORKER_ENGINES", "sensevoice");
    assertThrows(IllegalStateException.class, () -> Main.validate(config(extra)));
  }
}
