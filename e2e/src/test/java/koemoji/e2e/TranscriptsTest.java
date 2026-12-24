package koemoji.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import org.junit.jupiter.api.Test;

class TranscriptsTest {
  private static final long KOEMOJI = 99, CH_A = 1, CH_B = 2;
  private static final String GOOD = "今日はとても良い天気ですので、公園へ散歩に行きます。";

  private static Transcripts transcripts() { return new Transcripts(Set.of(CH_A, CH_B), KOEMOJI, Duration.ZERO); }

  @Test void succeedsOnlyWhenEveryChannelHasAMatchingPost() throws Exception {
    var t = transcripts();
    Instant since = Instant.now().minusSeconds(1);
    t.record(10, CH_A, KOEMOJI, GOOD);
    assertEquals(List.of(CH_B), t.await(since, Duration.ofMillis(200)));
    t.record(11, CH_B, KOEMOJI, GOOD);
    assertEquals(List.of(), t.await(since, Duration.ofMillis(200)));
  }

  @Test void ignoresOtherAuthorsOtherChannelsAndNonMatchingText() throws Exception {
    var t = transcripts();
    Instant since = Instant.now().minusSeconds(1);
    t.record(10, CH_A, 5, GOOD);
    t.record(11, 77, KOEMOJI, GOOD);
    t.record(12, CH_A, KOEMOJI, "今日は");
    assertEquals(Set.of(CH_A, CH_B), Set.copyOf(t.await(since, Duration.ofMillis(200))));
  }

  @Test void anEditOfAnOlderPostCountsOnceItIsAfterSince() throws Exception {
    var t = transcripts();
    t.record(10, CH_A, KOEMOJI, GOOD);
    t.record(11, CH_B, KOEMOJI, GOOD);
    Instant since = Instant.now().plusMillis(50);
    Thread.sleep(100);
    assertEquals(Set.of(CH_A, CH_B), Set.copyOf(t.await(since, Duration.ofMillis(100))));
    t.record(10, CH_A, KOEMOJI, GOOD);
    t.record(11, CH_B, KOEMOJI, GOOD);
    assertEquals(List.of(), t.await(since, Duration.ofMillis(200)));
  }

  @Test void aRetractedPostNoLongerCounts() throws Exception {
    var t = transcripts();
    Instant since = Instant.now().minusSeconds(1);
    t.record(10, CH_A, KOEMOJI, GOOD);
    t.record(11, CH_B, KOEMOJI, GOOD);
    t.onMessageDelete(new MessageDeleteEvent(null, 0, 11, null));
    assertEquals(List.of(CH_B), t.await(since, Duration.ofMillis(200)));
  }

  @Test void waitsForThePostToStopChangingBeforeAccepting() throws Exception {
    var t = new Transcripts(Set.of(CH_A), KOEMOJI, Duration.ofMillis(300));
    Instant since = Instant.now().minusSeconds(1);
    t.record(10, CH_A, KOEMOJI, GOOD);
    long start = System.nanoTime();
    assertEquals(List.of(), t.await(since, Duration.ofSeconds(5)));
    assertEquals(true, Duration.ofNanos(System.nanoTime() - start).toMillis() >= 250);
  }
}
