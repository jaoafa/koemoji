package koemoji.asr;

import koemoji.Config;

import net.dv8tion.jda.api.utils.data.DataObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Azure の MAI-Transcribe-2-Streaming(public preview)を、OpenAI Realtime 互換の WebSocket で使うエンジン。
 * 発話ごとに接続を持ち、同じ発話の次のジョブでは前回送った続きだけを送る。commit 済みの接続は次の発話に使い回す。
 * 続きと見なせないとき(別のワーカーが途中のジョブを処理した場合など)は、接続を張り直して先頭から送り直す。
 * 接続はスレッドに固定されるので、このエンジンのワーカーは 1 スレッドにする。
 */
public final class AzureMaiStreamingEngine implements AsrEngine {
  public static final String NAME = "azure-mai-transcribe-2";

  private static final Logger log = LoggerFactory.getLogger(AzureMaiStreamingEngine.class);
  private static final String EVENT = "conversation.item.input_audio_transcription.";
  private static final int CHUNK_SAMPLES = 3200;  // 200 ms
  private static final long SESSION_MAX_MS = 55 * 60_000L;  // サービス側の上限は 1 時間
  private static final long DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
  private static final long DEFAULT_FINAL_TIMEOUT_MS = 30_000;
  private static final int MAX_ACTIVE_UTTERANCES = 32;
  private static final int MAX_IDLE_SESSIONS = 4;

  /** 接続を張って、イベントを受けるリスナーを登録する。テストが偽の接続を差し込むための口。 */
  interface Connector {
    CompletableFuture<WebSocket> connect(WebSocket.Listener listener);
  }

  private final URI uri;
  private final String apiKey, deployment, language;
  private final long connectTimeoutMs, finalTimeoutMs;
  private final HttpClient http = HttpClient.newHttpClient();
  private final Connector connector;

  private final SessionBook<Session> sessions = new SessionBook<>(new SessionBook.Ops<>() {
    @Override public Session open() throws Exception { return AzureMaiStreamingEngine.this.open(); }
    @Override public boolean usable(Session s) { return s.alive() && s.ageMs() < SESSION_MAX_MS; }
    @Override public void close(Session s) { s.close(); }
  }, MAX_ACTIVE_UTTERANCES, MAX_IDLE_SESSIONS);
  private long unnamedUtterances;
  private boolean reusedSession;

  public AzureMaiStreamingEngine(Config c) { this(c, System::getenv); }

  AzureMaiStreamingEngine(Config c, Function<String, String> env) {
    this(c, env, null, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_FINAL_TIMEOUT_MS);
  }

  /** {@code connector} が null なら、{@link HttpClient} の WebSocket で接続する。 */
  AzureMaiStreamingEngine(Config c, Function<String, String> env, Connector connector, long connectTimeoutMs, long finalTimeoutMs) {
    this.connectTimeoutMs = connectTimeoutMs;
    this.finalTimeoutMs = finalTimeoutMs;
    this.uri = realtimeUri(required(env, "AZURE_MAI_ENDPOINT"));
    this.apiKey = required(env, "AZURE_MAI_API_KEY");
    this.deployment = required(env, "AZURE_MAI_DEPLOYMENT_NAME");
    this.language = c.language().isBlank() ? null : c.language().strip();
    this.connector = connector != null ? connector : listener -> http.newWebSocketBuilder().header("api-key", apiKey)
        .connectTimeout(Duration.ofMillis(connectTimeoutMs)).buildAsync(uri, listener);
  }

  /** worker を起動する前に、必須の環境変数がそろっているかを確かめる。値の形式の検査は、コンストラクターが行う。 */
  public static void requireEnv(Function<String, String> env) {
    for (String key : java.util.List.of("AZURE_MAI_ENDPOINT", "AZURE_MAI_API_KEY", "AZURE_MAI_DEPLOYMENT_NAME")) required(env, key);
  }

  private static String required(Function<String, String> env, String key) {
    String v = env.apply(key);
    if (v == null || v.isBlank()) throw new IllegalStateException(key + " is required for engine " + NAME);
    return v.strip();
  }

  /** エンドポイントは認証情報やパスを含まないリソースのルートに限る。API キーを URL に載せない。 */
  static URI realtimeUri(String endpoint) {
    URI u;
    try { u = URI.create(endpoint); }
    catch (IllegalArgumentException e) { throw new IllegalStateException("AZURE_MAI_ENDPOINT is not a valid URL"); }
    String path = u.getPath() == null ? "" : u.getPath();
    if (!("https".equals(u.getScheme()) || "wss".equals(u.getScheme())) || u.getHost() == null || u.getUserInfo() != null
        || !(path.isEmpty() || path.equals("/")) || u.getQuery() != null || u.getFragment() != null)
      throw new IllegalStateException("AZURE_MAI_ENDPOINT must be an HTTPS/WSS resource root URL (e.g. https://<name>.services.ai.azure.com)");
    return URI.create("wss://" + u.getRawAuthority() + "/mai/v1/realtime?intent=transcription");
  }

  @Override public Capabilities capabilities() { return new Capabilities(NAME, true); }

  @Override public Result recognize(String utt, float[] samples, boolean fin) {
    // utt が null(replay など)の入力は続きではないので、毎回別の発話として扱い、終わったら捨てる
    String key = utt != null ? utt : "unnamed-" + unnamedUtterances++;
    try {
      reusedSession = false;
      try {
        return attempt(key, samples, fin);
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception first) {
        sessions.discard(key);
        sessions.dropIdle();
        // 接続し直して直る見込みがあるのは、使い回した接続が切れていた場合だけ。それ以外はジョブの再試行に任せ、ワーカーを長く塞がない
        if (!reusedSession || first instanceof TimeoutException) throw first;
        log.warn("{} session failed; reconnecting and retrying once: {}", NAME, first.toString());
        try {
          return attempt(key, samples, fin);
        } catch (Exception second) {
          second.addSuppressed(first);
          throw second;
        }
      }
    } catch (InterruptedException e) {
      sessions.discard(key);
      Thread.currentThread().interrupt();
      throw new IllegalStateException(NAME + " was interrupted", e);
    } catch (Exception e) {
      sessions.discard(key);
      throw e instanceof RuntimeException r ? r : new IllegalStateException(e);
    } finally {
      if (utt == null) sessions.discard(key);
    }
  }

  private Result attempt(String key, float[] samples, boolean fin) throws Exception {
    var slot = sessions.checkout(key, samples.length);
    Session session = slot.session;
    reusedSession = session.used;
    session.used = true;
    session.begin(slot.sent == 0);

    for (long i = slot.sent; i < samples.length; i += CHUNK_SAMPLES) {
      int n = (int) Math.min(CHUNK_SAMPLES, samples.length - i);
      session.send(DataObject.empty().put("type", "input_audio_buffer.append").put("audio", pcm16Base64(samples, (int) i, n)).toString());
    }
    slot.sent = samples.length;

    if (!fin) {
      session.throwIfFailed();
      return new Result(session.text(), 0, 0);
    }
    session.send("{\"type\":\"input_audio_buffer.commit\"}");
    String text = session.awaitCompleted(finalTimeoutMs);
    sessions.finish(key);
    return new Result(text, 0, 0);
  }

  private Session open() throws Exception {
    var s = new Session(connectTimeoutMs);
    var connecting = connector.connect(s);
    try {
      s.ws = connecting.get(connectTimeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException | TimeoutException e) {
      connecting.thenAccept(WebSocket::abort);  // 待つのをやめた後に成立した接続を残さない
      throw e;
    }
    try {
      s.created.get(connectTimeoutMs, TimeUnit.MILLISECONDS);
      var transcription = DataObject.empty().put("model", deployment);
      if (language != null) transcription.put("language", language);
      var input = DataObject.empty().put("format", DataObject.empty().put("type", "audio/pcm").put("rate", 16000))
          .put("transcription", transcription).put("turn_detection", null);  // サーバー側の発話検出はなく、commit は koemoji の VAD に合わせて自分で送る
      var update = DataObject.empty().put("type", "session.update")
          .put("session", DataObject.empty().put("type", "transcription").put("audio", DataObject.empty().put("input", input)));
      s.send(update.toString());
      s.updated.get(connectTimeoutMs, TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      s.ws.abort();
      throw e;
    }
    return s;
  }

  /** WAV ヘッダーなしの 16 bit little-endian PCM を base64 にする。 */
  static String pcm16Base64(float[] x, int from, int n) {
    var b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < n; i++) b.putShort((short) Math.max(-32768, Math.min(32767, Math.round(x[from + i] * 32768f))));
    return Base64.getEncoder().encodeToString(b.array());
  }

  @Override public void close() {
    sessions.closeAll();
    http.close();
  }

  /** イベントはリスナースレッドで届き、ワーカースレッドが読むので、文字起こしの状態は synchronized で守る。 */
  static final class Session implements WebSocket.Listener {
    final CompletableFuture<Void> created = new CompletableFuture<>(), updated = new CompletableFuture<>();
    WebSocket ws;
    boolean used;
    private final long sendTimeoutMs;
    private final long openedAt = System.currentTimeMillis();
    private final StringBuilder frame = new StringBuilder();
    private final StringBuilder delta = new StringBuilder();
    private String intermediate = "";
    private volatile CompletableFuture<String> completed = new CompletableFuture<>();
    private volatile Throwable failure;

    Session(long sendTimeoutMs) { this.sendTimeoutMs = sendTimeoutMs; }

    boolean alive() { return failure == null && !ws.isInputClosed() && !ws.isOutputClosed(); }
    long ageMs() { return System.currentTimeMillis() - openedAt; }

    synchronized void begin(boolean newUtterance) {
      if (newUtterance && completed.isDone()) completed = new CompletableFuture<>();
      if (newUtterance) { delta.setLength(0); intermediate = ""; }
    }

    synchronized String text() { return delta + intermediate; }

    void send(String json) throws Exception {
      throwIfFailed();
      ws.sendText(json, true).get(sendTimeoutMs, TimeUnit.MILLISECONDS);  // sendText は前の送信の完了を待つ必要がある
    }

    void throwIfFailed() { if (failure != null) throw new IllegalStateException("MAI streaming session failed: " + failure.getMessage(), failure); }

    String awaitCompleted(long timeoutMs) throws Exception {
      try { return completed.get(timeoutMs, TimeUnit.MILLISECONDS); }
      catch (java.util.concurrent.ExecutionException e) { throw e.getCause() instanceof Exception ex ? ex : e; }
    }

    void close() {
      ws.sendClose(WebSocket.NORMAL_CLOSURE, "").orTimeout(2, TimeUnit.SECONDS).exceptionally(t -> null).join();
      ws.abort();
    }

    /** 1 イベントを反映する。delta は確定した追記、intermediate は未確定の末尾(直前の値を置き換える)、completed は commit 以降の全文。 */
    synchronized void apply(String json) {
      DataObject e;
      try { e = DataObject.fromJson(json); }
      catch (Exception ex) { fail(new IllegalStateException("unparseable event")); return; }
      String type = e.getString("type", "");
      switch (type) {
        case "session.created" -> created.complete(null);
        case "session.updated" -> updated.complete(null);
        case EVENT + "delta" -> { delta.append(withoutReplacementChars(e.getString("delta", ""))); intermediate = ""; }
        case EVENT + "intermediate" -> intermediate = withoutReplacementChars(e.getString("intermediate", ""));
        case EVENT + "completed" -> {
          completed.complete(withoutReplacementChars(e.getString("transcript", "")).strip());
          delta.setLength(0); intermediate = "";
        }
        case "error", EVENT + "failed" -> {
          String cause = describe(e);
          log.warn("{} session error event: {}", NAME, cause);
          fail(new IllegalStateException(cause));
        }
        default -> { }
      }
    }

    /** サービスは、まれに復号できなかった文字として U+FFFD を返す。文字起こしには出さない。 */
    static String withoutReplacementChars(String text) {
      if (text.indexOf('\uFFFD') < 0) return text;
      log.warn("{} returned U+FFFD in the transcript; removing it", NAME);
      return text.replace("\uFFFD", "");
    }

    /** API キーなどが載りうるイベント全体は出さず、エラーの種別とメッセージだけにする。 */
    private static String describe(DataObject e) {
      DataObject err = e.optObject("error").orElse(DataObject.empty());
      return e.getString("type", "") + ": " + err.getString("code", "") + " " + err.getString("message", "");
    }

    private void fail(Throwable t) {
      failure = t;
      created.completeExceptionally(t); updated.completeExceptionally(t); completed.completeExceptionally(t);
    }

    @Override public void onOpen(WebSocket w) { w.request(1); }

    @Override public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
      frame.append(data);
      if (last) { String s = frame.toString(); frame.setLength(0); apply(s); }
      w.request(1);
      return null;
    }

    @Override public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
      synchronized (this) { fail(new IllegalStateException("closed by server: " + code + " " + reason)); }
      return null;
    }

    @Override public void onError(WebSocket w, Throwable error) { synchronized (this) { fail(error); } }
  }
}
