package koemoji.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvTest {
  private static Env env(String engineChannels) { return new Env(Map.of("E2E_ENGINE_CHANNELS", engineChannels)::get); }

  @Test void engineChannelsMapEachEngineToItsChannelInOrder() {
    assertEquals(Map.of("sensevoice", 1L, "reazon-ja", 2L, "parakeet-ja", 3L), env("sensevoice:1, reazon-ja:2,parakeet-ja:3").engineChannels());
    assertEquals(java.util.List.of("sensevoice", "reazon-ja"), java.util.List.copyOf(env("sensevoice:1,reazon-ja:2").engineChannels().keySet()));
  }

  @Test void malformedEngineChannelsAreRejectedWithoutEchoingTheValue() {
    for (String bad : new String[] {"sensevoice", ":1", "sensevoice:abc"}) {
      var e = assertThrows(IllegalStateException.class, () -> env(bad).engineChannels());
      assertTrue(e.getMessage().contains("E2E_ENGINE_CHANNELS"));
      assertFalse(e.getMessage().contains("abc"));
    }
    assertThrows(IllegalStateException.class, () -> new Env(k -> null).engineChannels());
  }

  @Test void optionalLongIsEmptyWhenUnsetOrBlank() {
    assertTrue(new Env(Map.of("A", " ")::get).optionalLong("A").isEmpty());
    assertTrue(new Env(k -> null).optionalLong("A").isEmpty());
    assertEquals(7, new Env(Map.of("A", "7")::get).optionalLong("A").getAsLong());
  }
}
