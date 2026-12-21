package koemoji.e2e;

import static net.dv8tion.jda.api.audio.hooks.ConnectionStatus.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ConnectionTimelineTest {
  @Test void normalJoinAndLeaveAreNotAbnormal() {
    var t = new ConnectionTimeline();
    t.expectJoin();
    t.onStatus(CONNECTING_AWAITING_ENDPOINT);
    t.onStatus(CONNECTED);
    t.expectLeave();
    t.onStatus(DISCONNECTED_KICKED_FROM_CHANNEL);
    t.onStatus(NOT_CONNECTED);
    assertTrue(t.abnormal().isEmpty());
  }

  @Test void dropsWhileJoinedAreAbnormal() {
    var t = new ConnectionTimeline();
    t.expectJoin();
    t.onStatus(CONNECTED);
    t.onStatus(ERROR_LOST_CONNECTION);
    t.onStatus(DISCONNECTED_KICKED_FROM_CHANNEL);
    assertEquals(List.of("ERROR_LOST_CONNECTION", "DISCONNECTED_KICKED_FROM_CHANNEL"), t.abnormal());
  }
}
