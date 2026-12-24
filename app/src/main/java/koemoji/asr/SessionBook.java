package koemoji.asr;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 発話 ID ごとに、続きを送っているセッションを持つ。commit 済みのきれいなセッションは、次の発話のために取っておく。
 * 同時に進む発話の数が {@code maxActive} を超えたら、最も長く使われていない発話のセッションを閉じる。その発話の次のジョブは先頭から送り直す。
 * スレッドセーフではない。1 つのワーカースレッドだけが使う。
 */
final class SessionBook<S> {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SessionBook.class);

  interface Ops<S> {
    S open() throws Exception;
    boolean usable(S session);
    void close(S session);
  }

  static final class Slot<S> {
    final S session;
    /** この発話について、セッションへ送り済みのサンプル数。 */
    long sent;

    Slot(S session) { this.session = session; }
  }

  private final Ops<S> ops;
  private final int maxIdle;
  private final Map<String, Slot<S>> active;
  private final ArrayDeque<S> idle = new ArrayDeque<>();

  SessionBook(Ops<S> ops, int maxActive, int maxIdle) {
    this.ops = ops;
    this.maxIdle = maxIdle;
    this.active = new LinkedHashMap<>(16, 0.75f, true) {
      @Override protected boolean removeEldestEntry(Map.Entry<String, Slot<S>> eldest) {
        if (size() <= maxActive) return false;
        log.warn("more than {} concurrent utterances; closing the session of {}", maxActive, eldest.getKey());
        SessionBook.this.ops.close(eldest.getValue().session);
        return true;
      }
    };
  }

  /** {@code samples} は今回の入力の長さ。送り済みより短ければ続きではないので、先頭から送り直す。 */
  Slot<S> checkout(String utterance, long samples) throws Exception {
    Slot<S> slot = active.get(utterance);
    if (slot != null) {
      if (ops.usable(slot.session) && samples >= slot.sent) return slot;
      active.remove(utterance);
      ops.close(slot.session);
    }
    S session = null;
    for (S s; (s = idle.pollFirst()) != null; ) {
      if (ops.usable(s)) { session = s; break; }
      ops.close(s);
    }
    if (session == null) session = ops.open();
    slot = new Slot<>(session);
    active.put(utterance, slot);
    return slot;
  }

  /** 発話を commit し終えた。セッションはきれいなので、次の発話に使う。 */
  void finish(String utterance) {
    Slot<S> slot = active.remove(utterance);
    if (slot == null) return;
    if (idle.size() < maxIdle && ops.usable(slot.session)) idle.addFirst(slot.session);
    else ops.close(slot.session);
  }

  /** 失敗した発話のセッションを捨てる。 */
  void discard(String utterance) {
    Slot<S> slot = active.remove(utterance);
    if (slot != null) ops.close(slot.session);
  }

  /** 失敗の後は、空きのセッションも同じ原因(アイドルでの切断など)で壊れている疑いがあるので、先に閉じる。 */
  void dropIdle() {
    for (S s; (s = idle.pollFirst()) != null; ) ops.close(s);
  }

  void closeAll() {
    for (Slot<S> slot : active.values()) ops.close(slot.session);
    active.clear();
    for (S s; (s = idle.pollFirst()) != null; ) ops.close(s);
  }
}
