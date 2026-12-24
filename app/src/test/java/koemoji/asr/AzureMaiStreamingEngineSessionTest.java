package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import koemoji.Config;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 偽の WebSocket で、AzureMaiStreamingEngine の続きの送信、セッションの再利用、再試行、タイムアウトを確かめる。 */
class AzureMaiStreamingEngineSessionTest {
  private static final String EVENT = "conversation.item.input_audio_transcription.";
  private static final Map<String, String> ENV = Map.of("AZURE_MAI_ENDPOINT", "https://res.services.ai.azure.com",
      "AZURE_MAI_API_KEY", "test-key", "AZURE_MAI_DEPLOYMENT_NAME", "test-deployment");

  /** 接続ごとの挙動を、番号(0 始まり)で指定して障害を注入できる偽のサーバー。 */
  private static final class FakeServer implements AzureMaiStreamingEngine.Connector {
    final List<FakeSocket> sockets = new ArrayList<>();
    /** 追加の送信が失敗する接続の番号。 */
    final List<Integer> failingSends = new ArrayList<>();
    /** commit に error イベントを返す接続の番号。 */
    final List<Integer> errorOnCommit = new ArrayList<>();
    boolean ignoreCommit, withholdCreated;

    @Override public CompletableFuture<WebSocket> connect(WebSocket.Listener listener) {
      var socket = new FakeSocket(this, sockets.size(), listener);
      sockets.add(socket);
      if (!withholdCreated) socket.emit("{\"type\":\"session.created\"}");
      return CompletableFuture.completedFuture(socket);
    }
  }

  private static final class FakeSocket implements WebSocket {
    final FakeServer server;
    final int index;
    final WebSocket.Listener listener;
    final List<Integer> appended = new ArrayList<>();
    int utteranceSamples;
    boolean closed;

    FakeSocket(FakeServer server, int index, WebSocket.Listener listener) {
      this.server = server;
      this.index = index;
      this.listener = listener;
    }

    void emit(String json) { listener.onText(this, json, true); }

    @Override public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
      var event = DataObject.fromJson(data.toString());
      switch (event.getString("type")) {
        case "session.update" -> emit("{\"type\":\"session.updated\"}");
        case "input_audio_buffer.append" -> {
          if (server.failingSends.contains(index)) return CompletableFuture.failedFuture(new java.io.IOException("send failed"));
          int samples = Base64.getDecoder().decode(event.getString("audio")).length / 2;
          appended.add(samples);
          utteranceSamples += samples;
          emit("{\"type\":\"" + EVENT + "intermediate\",\"intermediate\":\"i" + utteranceSamples + "\"}");
        }
        case "input_audio_buffer.commit" -> {
          if (server.errorOnCommit.contains(index)) emit("{\"type\":\"error\",\"error\":{\"code\":\"boom\",\"message\":\"failed\"}}");
          else if (!server.ignoreCommit) emit("{\"type\":\"" + EVENT + "completed\",\"transcript\":\"final" + utteranceSamples + "\"}");
          utteranceSamples = 0;
        }
        default -> fail("unexpected event " + data);
      }
      return CompletableFuture.completedFuture(this);
    }

    @Override public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) { throw new UnsupportedOperationException(); }
    @Override public CompletableFuture<WebSocket> sendPing(ByteBuffer message) { throw new UnsupportedOperationException(); }
    @Override public CompletableFuture<WebSocket> sendPong(ByteBuffer message) { throw new UnsupportedOperationException(); }
    @Override public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) { closed = true; return CompletableFuture.completedFuture(this); }
    @Override public void request(long n) {}
    @Override public String getSubprotocol() { return ""; }
    @Override public boolean isOutputClosed() { return closed; }
    @Override public boolean isInputClosed() { return closed; }
    @Override public void abort() { closed = true; }
  }

  private final FakeServer server = new FakeServer();
  private final AzureMaiStreamingEngine engine =
      new AzureMaiStreamingEngine(Config.of(Map.<String, String>of()::get), ENV::get, server, 300, 300);

  @AfterEach void closeEngine() { engine.close(); }

  private static float[] samples(int n) { return new float[n]; }

  @Test void partialSendsOnlyTheSamplesAfterTheOnesAlreadySent() {
    assertEquals("i6400", engine.recognize("u1", samples(6400), false).text());
    assertEquals("i9600", engine.recognize("u1", samples(9600), false).text());

    assertEquals(1, server.sockets.size());
    assertEquals(List.of(3200, 3200, 3200), server.sockets.get(0).appended);
  }

  @Test void finalCommitsAndTheCleanSessionIsReusedForTheNextUtterance() {
    assertEquals("final4000", engine.recognize("u1", samples(4000), true).text());
    assertEquals("final1600", engine.recognize("u2", samples(1600), true).text());

    assertEquals(1, server.sockets.size());
    assertEquals(List.of(3200, 800, 1600), server.sockets.get(0).appended);
    assertFalse(server.sockets.get(0).closed);
  }

  @Test void inputShorterThanWhatWasSentRestartsFromTheBeginningOnANewSession() {
    engine.recognize("u1", samples(6400), false);
    assertEquals("i3200", engine.recognize("u1", samples(3200), false).text());

    assertEquals(2, server.sockets.size());
    assertTrue(server.sockets.get(0).closed);
    assertEquals(List.of(3200), server.sockets.get(1).appended);
  }

  @Test void sendFailureOnAReusedSessionReconnectsAndRetriesOnce() {
    engine.recognize("u0", samples(3200), true);
    server.failingSends.add(0);

    assertEquals("final3200", engine.recognize("u1", samples(3200), true).text());

    assertEquals(2, server.sockets.size());
    assertTrue(server.sockets.get(0).closed);
    assertEquals(List.of(3200), server.sockets.get(1).appended);
  }

  @Test void failureOnAFreshSessionIsNotRetriedImmediately() {
    server.failingSends.add(0);

    var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));

    assertEquals("java.io.IOException: send failed", e.getCause().getMessage());
    assertEquals(1, server.sockets.size());
    assertTrue(server.sockets.get(0).closed);
  }

  @Test void errorEventRetryClosesTheFailedSessionAndTheIdleOnesAndOpensANewOne() {
    engine.recognize("u1", samples(3200), false);
    engine.recognize("u2", samples(3200), false);
    engine.recognize("u1", samples(3200), true);
    server.errorOnCommit.add(1);

    assertEquals("final3200", engine.recognize("u2", samples(3200), true).text());

    assertEquals(3, server.sockets.size());
    assertTrue(server.sockets.get(0).closed, "idle session is dropped after a failure");
    assertTrue(server.sockets.get(1).closed, "failed session is discarded");
    assertFalse(server.sockets.get(2).closed);
    assertEquals(List.of(3200), server.sockets.get(2).appended);
  }

  @Test void failingAgainOnTheRetryThrowsAndKeepsTheFirstFailureAsSuppressed() {
    engine.recognize("u0", samples(3200), true);
    server.failingSends.addAll(List.of(0, 1));

    var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));

    assertEquals(2, server.sockets.size());
    assertTrue(server.sockets.stream().allMatch(s -> s.closed));
    assertEquals(1, e.getCause().getSuppressed().length);
    assertEquals("java.io.IOException: send failed", e.getCause().getSuppressed()[0].getMessage());
  }

  @Test void finalWithoutCompletedTimesOutWithoutAnImmediateRetry() {
    server.ignoreCommit = true;

    var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));

    assertInstanceOf(TimeoutException.class, e.getCause());
    assertEquals(1, server.sockets.size());
    assertTrue(server.sockets.stream().allMatch(s -> s.closed));
  }

  @Test void timeoutOnAReusedSessionIsNotRetriedImmediately() {
    engine.recognize("u0", samples(3200), true);
    server.ignoreCommit = true;

    var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));

    assertInstanceOf(TimeoutException.class, e.getCause());
    assertEquals(1, server.sockets.size());
  }

  @Test void interruptStopsWithoutARetryAndStaysSet() {
    engine.recognize("u0", samples(3200), true);
    server.ignoreCommit = true;
    Thread.currentThread().interrupt();
    try {
      var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));
      assertInstanceOf(InterruptedException.class, e.getCause());
      assertEquals(1, server.sockets.size());
      assertTrue(server.sockets.get(0).closed);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test void connectionEstablishedAfterTheTimeoutIsAborted() {
    var pending = new CompletableFuture<WebSocket>();
    try (var late = new AzureMaiStreamingEngine(Config.of(Map.<String, String>of()::get), ENV::get, listener -> pending, 50, 50)) {
      assertThrows(IllegalStateException.class, () -> late.recognize("u1", samples(3200), true));
      var socket = new FakeSocket(server, 0, null);
      pending.complete(socket);
      assertTrue(socket.closed);
    }
  }

  @Test void connectionWithoutSessionCreatedTimesOutWithoutAnImmediateRetry() {
    server.withholdCreated = true;

    var e = assertThrows(IllegalStateException.class, () -> engine.recognize("u1", samples(3200), true));

    assertInstanceOf(TimeoutException.class, e.getCause());
    assertEquals(1, server.sockets.size());
    assertTrue(server.sockets.stream().allMatch(s -> s.closed));
    assertTrue(server.sockets.stream().allMatch(s -> s.appended.isEmpty()));
  }

  @Test void inputWithoutAnUtteranceIdIsNeverContinuedAndItsSessionIsDiscarded() {
    assertEquals("i3200", engine.recognize(null, samples(3200), false).text());
    assertEquals("i3200", engine.recognize(null, samples(3200), false).text());

    assertEquals(2, server.sockets.size());
    assertTrue(server.sockets.stream().allMatch(s -> s.closed));
  }

  @Test void utteranceBeyondTheActiveLimitClosesTheSessionOfTheOldestOne() {
    for (int i = 0; i < 33; i++) engine.recognize("u" + i, samples(3200), false);

    assertEquals(33, server.sockets.size());
    assertTrue(server.sockets.get(0).closed);
    assertTrue(server.sockets.subList(1, 33).stream().noneMatch(s -> s.closed));
  }
}
