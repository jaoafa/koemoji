package koemoji;

import koemoji.asr.AsrEngine;
import koemoji.asr.AzureMaiStreamingEngine;
import koemoji.asr.Models;
import koemoji.asr.SherpaEngine;
import koemoji.asr.Worker;
import koemoji.capture.Bot;
import koemoji.queue.Db;
import koemoji.replay.Replay;

public final class Main {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Main.class);

  private static final String DOWNLOAD_MODELS = "download-models";

  /** 起動に成功したサービス。capture または worker を動かさないプロセスでは、対応するものが null。 */
  record Started(Bot bot, Worker worker) {}

  public static void main(String[] args) throws Exception {
    String error = subcommandError(args);
    if (error != null) {
      System.err.println(error);
      System.exit(2);
    }
    if (args.length > 0 && args[0].equals(DOWNLOAD_MODELS)) {
      downloadModels();
      return;
    }
    if (args.length > 0) {
      Replay.main(java.util.Arrays.copyOfRange(args, 1, args.length));
      return;
    }
    try {
      run();
    } catch (Throwable t) {
      // JDA とスケジューラのスレッドは非デーモンなので、例外で main が死んでも JVM は終わらない。終了して Docker に再起動させる
      log.error("startup failed; exiting", t);
      System.exit(1);
    }
    Thread.currentThread().join();
  }

  /** 設定が使うモデルを取得して終了する。Discord にも DB にも触れない。 */
  private static void downloadModels() {
    try {
      Config c = Config.fromEnv();
      validate(c);
      Models.ensure(c);
    } catch (Throwable t) {
      log.error("model download failed", t);
      System.exit(1);
    }
    System.exit(0);
  }

  private static void run() throws Exception {
    Config c = Config.fromEnv();
    validate(c);
    Db db = new Db(c);
    if (c.capture()) {
      Models.ensureCapture(c);
      if (c.token() == null || c.token().isBlank()) throw new IllegalStateException("DISCORD_TOKEN is required");
    }
    Started started = start(c, () -> {
      Models.ensureWorkers(c);
      return Worker.start(c, db);
    }, () -> {
      Bot bot = new Bot(c, db);
      bot.start();
      return bot;
    });
    Bot bot = started.bot();
    addShutdownHooks(db, bot, started.worker(), Runtime.getRuntime()::addShutdownHook);
    if (c.healthPort() > 0) new Ops(c, db, () -> bot != null && bot.connected(), new UpdateDrain(db, bot, started.worker()));
  }

  static void addShutdownHooks(Db db, Bot bot, Worker worker, java.util.function.Consumer<Thread> register) {
    if (bot != null) register.accept(new Thread(bot::stop, "shutdown"));
    if (worker != null) register.accept(new Thread(() -> worker.shutdown(db), "worker-shutdown"));
  }

  /** worker を Bot より先に起動する。worker の初期化に失敗したときに、処理するものがないまま Bot だけが VC に残らないようにするため。 */
  static Started start(Config c, java.util.concurrent.Callable<Worker> startWorker, java.util.concurrent.Callable<Bot> startBot) throws Exception {
    Worker worker = c.worker() ? startWorker.call() : null;
    Bot bot = c.capture() ? startBot.call() : null;
    return new Started(bot, worker);
  }

  static String subcommandError(String[] args) {
    if (args.length == 0 || args[0].equals("replay") || args.length == 1 && args[0].equals(DOWNLOAD_MODELS)) return null;
    return "Unknown subcommand: " + String.join(" ", args) + " (known: replay, " + DOWNLOAD_MODELS + ")";
  }

  /** 黙って何もしない、またはジョブが取り残される設定を、起動時に弾く。不正な MODE、空または未知のエンジン、ローカルの worker が担当しないエンジンが対象。 */
  static void validate(Config c) {
    validate(c, System::getenv);
  }

  static void validate(Config c, java.util.function.Function<String, String> env) {
    if (!java.util.Set.of("all", "capture", "worker").contains(c.mode()))
      throw new IllegalStateException("MODE must be all, capture or worker: " + c.mode());
    if (c.e2e().isPresent() && !c.capture()) throw new IllegalStateException("E2E_MODE requires MODE=all or MODE=capture");
    // 投稿先のないエンジンは E2E で確認できず、ASR_ENGINES にないエンジンの投稿先は使われないので、黙って食い違わせない
    c.e2e().ifPresent(t -> {
      var engines = new java.util.TreeSet<>(c.engines());
      if (!engines.equals(new java.util.TreeSet<>(t.engineChannels().keySet())))
        throw new IllegalStateException("E2E_ENGINE_CHANNELS must name exactly the engines in ASR_ENGINES: " + engines);
    });
    if (c.engines().isEmpty()) throw new IllegalStateException("ASR_ENGINES must name at least one engine");
    var seen = new java.util.HashSet<String>();
    for (String e : c.engines())
      if (!seen.add(e)) throw new IllegalStateException("ASR_ENGINES must not name an engine twice: " + e);
    if (c.worker() && c.workerEngines().isEmpty()) throw new IllegalStateException("WORKER_ENGINES must name at least one worker (count >= 1)");
    if (c.maxUtteranceMs() <= 0) throw new IllegalStateException("MAX_UTTERANCE_MS must be positive: " + c.maxUtteranceMs());
    if (c.maxUtteranceMs() > AsrEngine.MAX_INPUT_SECONDS * 1000)
      throw new IllegalStateException("MAX_UTTERANCE_MS must be at most " + AsrEngine.MAX_INPUT_SECONDS * 1000 + ": " + c.maxUtteranceMs());
    if (!Float.isFinite(c.vadThreshold()) || c.vadThreshold() < 0 || c.vadThreshold() > 1)
      throw new IllegalStateException("VAD_THRESHOLD must be a finite number in [0, 1]: " + c.vadThreshold());
    requirePositive("PARTIAL_INTERVAL_MS", c.partialMs());
    requirePositive("ASR_THREADS", c.asrThreads());
    requireNotNegative("AUDIO_TTL_MIN", c.audioTtlMin());
    requirePositive("FAILED_AUDIO_TTL_MIN", c.failedAudioTtlMin());
    requireNotNegative("RETRY_BACKOFF_MS", c.retryBackoffMs());
    requireNotNegative("RETRY_MAX", c.retryMax());
    requireNotNegative("VAD_START_MS", c.vadStartMs());
    requireNotNegative("MIN_UTTERANCE_MS", c.minUtteranceMs());
    requireNotNegative("VAD_PREROLL_MS", c.prerollMs());
    if (c.vadEndSilenceMs() <= 0) throw new IllegalStateException("VAD_END_SILENCE_MS must be positive: " + c.vadEndSilenceMs());
    for (String e : java.util.stream.Stream.concat(c.engines().stream(), c.workerEngines().stream()).toList())
      if (!AsrEngine.known().contains(e)) throw new IllegalStateException("Unknown engine: " + e + " (known: " + AsrEngine.known() + ")");
    if (c.worker() && java.util.Collections.frequency(c.workerEngines(), AzureMaiStreamingEngine.NAME) > 1)
      throw new IllegalStateException("WORKER_ENGINES must run " + AzureMaiStreamingEngine.NAME + " on a single thread (its WebSocket session follows one thread)");
    if (c.capture() && c.worker())
      for (String e : c.engines())
        if (!c.workerEngines().contains(e)) throw new IllegalStateException("No worker for engine " + e + " (add it to WORKER_ENGINES)");
    if (c.worker() && c.workerEngines().contains(AzureMaiStreamingEngine.NAME)) AzureMaiStreamingEngine.requireEnv(env);
    if (c.padMs() < 0) throw new IllegalStateException("ASR_PAD_MS must not be negative: " + c.padMs());
    for (var e : c.padMsByEngine().entrySet())
      if (e.getValue() < 0) throw new IllegalStateException("ASR_PAD_MS_BY_ENGINE must not be negative: " + e.getKey() + ":" + e.getValue());
    requireKnownEngines("ASR_PAD_MS_BY_ENGINE", c.padMsByEngine().keySet());
    requireKnownEngines("ASR_NORMALIZE_ENGINES", c.normalizeEngines());
    float target = c.normalizeTargetDbfs(), maxGain = c.normalizeMaxGainDb(), peak = c.normalizePeak();
    if (!Float.isFinite(target) || target > 0) throw new IllegalStateException("ASR_NORMALIZE_TARGET_DBFS must be a finite number <= 0: " + target);
    if (!Float.isFinite(maxGain) || maxGain < 0) throw new IllegalStateException("ASR_NORMALIZE_MAX_GAIN_DB must be a finite number >= 0: " + maxGain);
    if (!Float.isFinite(peak) || peak <= 0 || peak > 1) throw new IllegalStateException("ASR_NORMALIZE_PEAK must be in (0, 1]: " + peak);
    requireKnownEngines("ASR_DECODING_METHOD_BY_ENGINE", c.decodingMethodByEngine().keySet());
    requireKnownEngines("ASR_BLANK_PENALTY_BY_ENGINE", c.blankPenaltyByEngine().keySet());
    requireKnownEngines("ASR_MIN_AVG_LOG_PROB_BY_ENGINE", c.minAvgLogProbByEngine().keySet());
    requireKnownEngines("ASR_PARTIAL_MS_BY_ENGINE", c.partialMsByEngine().keySet());
    rejectStreamingEngine("ASR_PAD_MS_BY_ENGINE", c.padMsByEngine().keySet());
    rejectStreamingEngine("ASR_NORMALIZE_ENGINES", c.normalizeEngines());
    rejectStreamingEngine("ASR_MIN_AVG_LOG_PROB_BY_ENGINE", c.minAvgLogProbByEngine().keySet());
    // SherpaEngine を作るのは worker だけなので、capture だけのノードや ASR_ENGINES にだけ挙げたエンジンは対象にしない
    for (String e : c.worker() ? c.workerEngines().stream().distinct().toList() : java.util.List.<String>of()) {
      try {
        SherpaEngine.requireDecoding(e, c.decodingMethodFor(e));
        SherpaEngine.requireBlankPenalty(e, c.blankPenaltyFor(e));
      }
      catch (IllegalArgumentException ex) { throw new IllegalStateException(ex.getMessage(), ex); }
    }
  }

  private static void requirePositive(String variable, int v) {
    if (v <= 0) throw new IllegalStateException(variable + " must be positive: " + v);
  }

  private static void requireNotNegative(String variable, int v) {
    if (v < 0) throw new IllegalStateException(variable + " must not be negative: " + v);
  }

  /** 続きだけを送るストリーミングのエンジンには、前処理も信頼度の判定も掛からないので、黙って無視されないよう弾く。 */
  private static void rejectStreamingEngine(String variable, java.util.Collection<String> names) {
    if (names.contains(AzureMaiStreamingEngine.NAME))
      throw new IllegalStateException(variable + " must not name " + AzureMaiStreamingEngine.NAME
          + " (padding, normalization and confidence filtering do not apply to it)");
  }

  private static void requireKnownEngines(String variable, java.util.Collection<String> names) {
    for (String e : names)
      if (!AsrEngine.known().contains(e))
        throw new IllegalStateException("Unknown engine: " + e + " in " + variable + " (known: " + AsrEngine.known() + ")");
  }
}
