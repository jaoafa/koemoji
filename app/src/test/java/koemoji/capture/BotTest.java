package koemoji.capture;

import static koemoji.capture.Bot.Move.*;
import static koemoji.capture.Bot.decide;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import koemoji.Config;
import koemoji.queue.Db;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Bot.decide(inChannel, leftBotChannel, joinedAny, joinedAfk, botChannelHumans, joinedHumans) の判定を確かめる。 */
class BotTest {
  @Test void idleBotJoinsTheChannelAHumanJoined() {
    assertEquals(JOIN, decide(false, false, true, false, 0, 1));
  }

  @Test void idleBotIgnoresAfkChannelAndLeaves() {
    assertEquals(NONE, decide(false, false, true, true, 0, 1));
    assertEquals(NONE, decide(false, true, false, false, 0, 0));
  }

  @Test void busyBotIgnoresJoinsToOtherChannels() {
    assertEquals(NONE, decide(true, false, true, false, 2, 1));
  }

  @Test void botFollowsHumansMovingToABusierChannelOnly() {
    assertEquals(JOIN, decide(true, true, true, false, 1, 2));
    assertEquals(NONE, decide(true, true, true, false, 2, 2));
    assertEquals(NONE, decide(true, true, true, false, 2, 1));
  }

  @Test void botFollowsTheLastHumanEvenToAChannelWithOnlyThem() {
    assertEquals(JOIN, decide(true, true, true, false, 0, 1));
  }

  @Test void botLeavesWhenTheLastHumanLeavesOrGoesAfk() {
    assertEquals(LEAVE, decide(true, true, false, false, 0, 0));
    assertEquals(LEAVE, decide(true, true, true, true, 0, 1));
  }

  @Test void botStaysWhileHumansRemain() {
    assertEquals(NONE, decide(true, true, false, false, 1, 0));
    assertEquals(NONE, decide(true, true, true, true, 1, 1));
  }

  @Test void startupJoinsTheChannelWithTheMostHumans() {
    var picked = Bot.pickStartupChannel(List.of(
        new Bot.Candidate(10, 1, false), new Bot.Candidate(20, 3, false), new Bot.Candidate(30, 2, false)));
    assertEquals(OptionalLong.of(20), picked);
  }

  @Test void startupBreaksTiesBySmallerChannelId() {
    var picked = Bot.pickStartupChannel(List.of(new Bot.Candidate(30, 2, false), new Bot.Candidate(20, 2, false)));
    assertEquals(OptionalLong.of(20), picked);
  }

  @Test void startupIgnoresAfkEvenWhenItHasTheMostHumans() {
    var picked = Bot.pickStartupChannel(List.of(new Bot.Candidate(10, 1, false), new Bot.Candidate(20, 5, true)));
    assertEquals(OptionalLong.of(10), picked);
  }

  @Test void startupJoinsNothingWithoutHumans() {
    assertEquals(OptionalLong.empty(), Bot.pickStartupChannel(List.of(new Bot.Candidate(10, 0, false))));
    assertEquals(OptionalLong.empty(), Bot.pickStartupChannel(List.of()));
  }

  private static Db newDb() throws Exception {
    var tmp = Files.createTempDirectory("cwbot");
    return new Db(Config.of(Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString())::get));
  }

  @Test void channelRegistrationRequiresViewAndSendPermissionsInTheSameGuild() throws Exception {
    var db = newDb();
    db.register(1, 10);
    db.register(1, "a", 20);

    assertFalse(Bot.tryRegister(db, 1, 11, 1, false, true, null));
    assertFalse(Bot.tryRegister(db, 1, 11, 1, true, false, null));
    assertFalse(Bot.tryRegister(db, 1, 11, 2, true, true, null));
    assertFalse(Bot.tryRegister(db, 1, 21, 1, true, false, "a"));

    assertEquals(10L, db.channelOf(1));
    assertEquals(20L, db.routeOf(1, "a"));
  }

  @Test void registeringReplacesTheDefaultRouteOrOnlyTheNamedEngineRoute() throws Exception {
    var db = newDb();
    db.register(1, 10);
    db.register(1, "a", 20);

    assertTrue(Bot.tryRegister(db, 1, 11, 1, true, true, null));
    assertEquals(11L, db.channelOf(1));
    assertEquals(20L, db.routeOf(1, "a"));

    assertTrue(Bot.tryRegister(db, 1, 21, 1, true, true, "a"));
    assertEquals(11L, db.channelOf(1));
    assertEquals(21L, db.routeOf(1, "a"));
  }

  @Test void shutdownRunsTheRemainingStepsWhenOneFails() {
    var ran = new java.util.ArrayList<String>();
    Bot.runAll(() -> ran.add("first"), () -> { throw new IllegalStateException("boom"); }, () -> ran.add("last"));
    assertEquals(List.of("first", "last"), ran);
  }
}
