package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AzureMaiStreamingEngineTest {
  private static AzureMaiStreamingEngine.Session session() { return new AzureMaiStreamingEngine.Session(1000); }

  @Test void buildsTheRealtimeUriFromTheResourceRoot() {
    var expected = URI.create("wss://res.services.ai.azure.com/mai/v1/realtime?intent=transcription");
    assertEquals(expected, AzureMaiStreamingEngine.realtimeUri("https://res.services.ai.azure.com"));
    assertEquals(expected, AzureMaiStreamingEngine.realtimeUri("https://res.services.ai.azure.com/"));
    assertEquals(expected, AzureMaiStreamingEngine.realtimeUri("wss://res.services.ai.azure.com"));
  }

  @Test void rejectsEndpointsThatCouldLeakTheKeyOrPointElsewhere() {
    for (String bad : new String[] {"http://res.services.ai.azure.com", "https://user:pw@res.services.ai.azure.com",
        "https://res.services.ai.azure.com/mai/v1/realtime", "https://res.services.ai.azure.com?api-key=x", "res.services.ai.azure.com"}) {
      var e = assertThrows(IllegalStateException.class, () -> AzureMaiStreamingEngine.realtimeUri(bad), bad);
      assertEquals("AZURE_MAI_ENDPOINT must be an HTTPS/WSS resource root URL (e.g. https://<name>.services.ai.azure.com)", e.getMessage());
    }
  }

  @Test void encodesSamplesAsSignedLittleEndianPcm16() {
    byte[] b = Base64.getDecoder().decode(AzureMaiStreamingEngine.pcm16Base64(new float[] {0f, 0.5f, -1f, 2f, -2f}, 1, 4));
    assertArrayEquals(new byte[] {0x00, 0x40, 0x00, (byte) 0x80, (byte) 0xff, 0x7f, 0x00, (byte) 0x80}, b);
  }

  @Test void provisionalTextReplacesTheTailAndDeltasAreAppended() {
    var s = session();
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.delta\",\"delta\":\"こん\"}");
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.intermediate\",\"intermediate\":\"に\"}");
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.intermediate\",\"intermediate\":\"にちは\"}");
    assertEquals("こんにちは", s.text());
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.delta\",\"delta\":\"にちは。\"}");
    assertEquals("こんにちは。", s.text());
  }

  @Test void completedReturnsTheTranscriptAndClearsTheNextUtterance() throws Exception {
    var s = session();
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.delta\",\"delta\":\"a\"}");
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\" a。 \"}");
    assertEquals("a。", s.awaitCompleted(1000));
    assertEquals("", s.text());
    s.begin(true);
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\"b\"}");
    assertEquals("b", s.awaitCompleted(1000));
  }

  @Test void replacementCharactersFromTheServiceAreRemovedFromEveryTranscriptEvent() throws Exception {
    var s = session();
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.delta\",\"delta\":\"中学は\uFFFD弁\"}");
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.intermediate\",\"intermediate\":\"当\uFFFD制\"}");
    assertEquals("中学は弁当制", s.text());
    s.apply("{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\"うちの中学は\uFFFD弁当制\"}");
    assertEquals("うちの中学は弁当制", s.awaitCompleted(1000));
  }

  @Test void errorEventsFailTheSessionWithoutEchoingTheWholeEvent() {
    var s = session();
    s.apply("{\"type\":\"error\",\"error\":{\"code\":\"invalid_api_key\",\"message\":\"bad key\"},\"secret\":\"leak\"}");
    var e = assertThrows(IllegalStateException.class, s::throwIfFailed);
    assertEquals("MAI streaming session failed: error: invalid_api_key bad key", e.getMessage());
    assertFalse(e.getMessage().contains("leak"));
    assertThrows(java.util.concurrent.ExecutionException.class, () -> s.created.get(1, TimeUnit.SECONDS));
  }
}
