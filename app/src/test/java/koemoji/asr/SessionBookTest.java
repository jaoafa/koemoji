package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SessionBookTest {
  private static final class FakeOps implements SessionBook.Ops<Integer> {
    int opened;
    final List<Integer> closed = new ArrayList<>();
    final Set<Integer> unusable = new HashSet<>();

    @Override public Integer open() { return ++opened; }
    @Override public boolean usable(Integer s) { return !unusable.contains(s); }
    @Override public void close(Integer s) { closed.add(s); }
  }

  @Test void overlappingUtterancesKeepTheirOwnSessionsAndNeverResend() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    long a = 0, b = 0;
    for (int round = 1; round <= 5; round++) {
      var sa = book.checkout("A", round * 1000L);
      assertEquals(a, sa.sent);
      sa.sent = a = round * 1000L;
      var sb = book.checkout("B", round * 1000L);
      assertEquals(b, sb.sent);
      sb.sent = b = round * 1000L;
      assertNotEquals(sa.session, sb.session);
    }
    assertEquals(2, ops.opened);
    assertEquals(List.of(), ops.closed);
  }

  @Test void aFinishedSessionIsReusedByTheNextUtteranceWithoutReconnecting() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var first = book.checkout("A", 1000);
    first.sent = 1000;
    book.finish("A");
    var next = book.checkout("B", 500);
    assertEquals(first.session, next.session);
    assertEquals(0, next.sent);
    assertEquals(1, ops.opened);
  }

  @Test void aShorterInputThanAlreadySentIsNotAContinuation() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var first = book.checkout("A", 2000);
    first.sent = 2000;
    var again = book.checkout("A", 1000);
    assertEquals(0, again.sent);
    assertNotEquals(first.session, again.session);
    assertEquals(List.of(first.session), ops.closed);
  }

  @Test void anUnusableSessionIsReplacedAndTheUtteranceStartsOver() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var first = book.checkout("A", 1000);
    first.sent = 1000;
    ops.unusable.add(first.session);
    var again = book.checkout("A", 2000);
    assertEquals(0, again.sent);
    assertEquals(2, ops.opened);
  }

  @Test void anUnusableIdleSessionIsClosedAndSkipped() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var first = book.checkout("A", 100);
    book.finish("A");
    ops.unusable.add(first.session);
    var next = book.checkout("B", 100);
    assertNotEquals(first.session, next.session);
    assertEquals(List.of(first.session), ops.closed);
  }

  @Test void theLeastRecentlyUsedUtteranceIsEvictedBeyondMaxActive() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 2, 2);
    var a = book.checkout("A", 100);
    a.sent = 100;
    book.checkout("B", 100).sent = 100;
    book.checkout("A", 200);
    book.checkout("C", 100);
    assertEquals(List.of(2), ops.closed);
    var b = book.checkout("B", 200);
    assertEquals(0, b.sent);
  }

  @Test void finishKeepsAtMostMaxIdleSessions() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 1);
    book.checkout("A", 1);
    book.checkout("B", 1);
    book.finish("A");
    book.finish("B");
    assertEquals(List.of(2), ops.closed);
  }

  @Test void discardClosesOnlyThatUtterancesSession() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var a = book.checkout("A", 1);
    var b = book.checkout("B", 1);
    book.discard("A");
    assertEquals(List.of(a.session), ops.closed);
    assertSame(b, book.checkout("B", 2));
  }

  @Test void dropIdleClosesOnlyTheIdleSessions() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    var a = book.checkout("A", 1);
    var b = book.checkout("B", 1);
    book.finish("B");
    book.dropIdle();
    assertEquals(List.of(b.session), ops.closed);
    assertSame(a, book.checkout("A", 2));
    assertEquals(3, book.checkout("C", 1).session);
  }

  @Test void closeAllClosesActiveAndIdleSessions() throws Exception {
    var ops = new FakeOps();
    var book = new SessionBook<>(ops, 4, 2);
    book.checkout("A", 1);
    book.checkout("B", 1);
    book.finish("B");
    book.closeAll();
    assertEquals(Set.of(1, 2), new HashSet<>(ops.closed));
    assertEquals(2, ops.closed.size());
  }
}
