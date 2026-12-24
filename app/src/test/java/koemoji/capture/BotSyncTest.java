package koemoji.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class BotSyncTest {
  @Test void theBotStaysWhereHumansAreAndOtherwiseMovesOrLeaves() {
    var busy = new Bot.Candidate(20, 3, false);
    var quiet = new Bot.Candidate(10, 1, false);
    var empty = new Bot.Candidate(10, 0, false);

    assertEquals(OptionalLong.of(10), Bot.pickSyncChannel(OptionalLong.of(10), List.of(quiet, busy)));
    assertEquals(OptionalLong.of(20), Bot.pickSyncChannel(OptionalLong.of(10), List.of(empty, busy)));
    assertEquals(OptionalLong.of(20), Bot.pickSyncChannel(OptionalLong.empty(), List.of(quiet, busy)));
    assertEquals(OptionalLong.empty(), Bot.pickSyncChannel(OptionalLong.of(10), List.of(empty)));
  }
}
