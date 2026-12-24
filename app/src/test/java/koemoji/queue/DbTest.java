package koemoji.queue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import koemoji.Config;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DbTest {
  Db db;
  Config cfg;
  Path queueDb;

  @BeforeEach void setUp() throws Exception {
    var tmp = koemoji.TestDirs.create("cwdb");
    queueDb = tmp.resolve("q.db");
    var env = Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", queueDb.toString());
    cfg = Config.of(env::get);
    db = new Db(cfg);
  }

  private java.sql.Connection holdWriteLock() throws Exception {
    var h = DriverManager.getConnection("jdbc:sqlite:" + queueDb);
    try (var s = h.createStatement()) { s.execute("BEGIN IMMEDIATE"); }
    return h;
  }

  private static void release(java.sql.Connection h) throws Exception {
    try (var s = h.createStatement()) { s.execute("ROLLBACK"); }
  }

  @Test void journalModeIsWalAfterInit() throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var s = c.createStatement(); var r = s.executeQuery("PRAGMA journal_mode")) {
      assertTrue(r.next());
      assertEquals("wal", r.getString(1));
    }
  }

  /** 最初の BUSY が記録された時点(再試行の前)でロックを放す。時間に頼らないので、高負荷でも結果が変わらない。 */
  private void withLockReleasedAtFirstBusy(Runnable operation) throws Exception {
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Db.class);
    var released = new java.util.concurrent.atomic.AtomicBoolean();
    try (var h = holdWriteLock()) {
      var appender = new ch.qos.logback.core.AppenderBase<ILoggingEvent>() {
        @Override protected void append(ILoggingEvent event) {
          if (!event.getFormattedMessage().contains("hit SQLITE_BUSY") || !released.compareAndSet(false, true)) return;
          try { release(h); } catch (Exception e) { throw new IllegalStateException(e); }
        }
      };
      appender.start();
      logger.addAppender(appender);
      try { operation.run(); }
      finally { logger.detachAppender(appender); }
    }
    assertTrue(released.get(), "the operation never hit SQLITE_BUSY");
  }

  @Test void enqueueSucceedsWhenLockIsReleasedBeforeTheRetry() throws Exception {
    var busy = new Db(cfg, 300);
    withLockReleasedAtFirstBusy(() -> busy.enqueue("u1", 1, true, "/x/u1", 100, "e"));
    assertEquals(1L, busy.counts().get("e|queued"));
  }

  @Test void completeSucceedsWhenLockIsReleasedBeforeTheRetry() throws Exception {
    var busy = new Db(cfg, 300);
    busy.enqueue("u1", 1, true, "/x/u1", 100, "e");
    busy.claim("w", "e");
    withLockReleasedAtFirstBusy(() -> busy.complete(1, "w", "こんにちは"));
    assertEquals(1L, busy.counts().get("e|completed"));
    assertEquals("こんにちは", busy.pollDone().get(0).text());
  }

  @Test void enqueueFailsWithBusyAfterRetriesWhileLockIsHeld() throws Exception {
    var busy = new Db(cfg, 300);
    try (var h = holdWriteLock()) {
      long start = System.nanoTime();
      var e = assertThrows(IllegalStateException.class, () -> busy.enqueue("u1", 1, true, "/x/u1", 100, "e"));
      long tookMs = (System.nanoTime() - start) / 1_000_000;
      var cause = assertInstanceOf(org.sqlite.SQLiteException.class, e.getCause());
      assertEquals(5, cause.getResultCode().code & 0xff);
      assertTrue(tookMs >= 1100, "took " + tookMs + " ms");
      release(h);
    }
    assertTrue(busy.counts().isEmpty());
  }

  @Test void busyFailureLogsOperationElapsedAndWalSizeForEachAttempt() throws Exception {
    var busy = new Db(cfg, 300);
    var logs = captureDbLogs();
    try (var h = holdWriteLock()) {
      assertThrows(IllegalStateException.class, () -> busy.enqueue("u1", 1, true, "/x/u1", 100, "e"));
      release(h);
    } finally {
      stopCapturing(logs);
    }
    var diagnostics = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
        .filter(m -> m.contains("hit SQLITE_BUSY after")).toList();
    assertEquals(3, diagnostics.size(), diagnostics.toString());
    for (String m : diagnostics) {
      assertTrue(m.matches("enqueue hit SQLITE_BUSY after \\d+ ms \\(in use: \\d+, idle: \\d+, wal: \\d+ bytes\\)"), m);
    }
  }

  @Test void failSucceedsWhenLockIsReleasedBeforeTheRetryAndEndsFailed() throws Exception {
    var busy = new Db(cfg, 300);
    busy.enqueue("u1", 1, true, "/x/u1", 100, "e");
    var job = busy.claim("w", "e").get();
    failWhileLockIsHeldThenReleased(busy, job, 0);
    var done = busy.pollDone();
    assertEquals(1, done.size());
    assertEquals("failed", done.get(0).status());
  }

  @Test void failSucceedsWhenLockIsReleasedBeforeTheRetryAndRequeuesWithRetryCount() throws Exception {
    var busy = new Db(cfg, 300);
    busy.enqueue("u1", 1, true, "/x/u1", 100, "e");
    var job = busy.claim("w", "e").get();
    failWhileLockIsHeldThenReleased(busy, job, 1);
    assertEquals(1, busy.claim("w", "e").get().retryCount());
  }

  private void failWhileLockIsHeldThenReleased(Db busy, Db.Job job, int retryMax) throws Exception {
    withLockReleasedAtFirstBusy(() -> busy.fail(job, "w", "boom", retryMax, 0));
  }

  @Test void claimOnEmptyQueueDoesNotTakeTheWriteLock() throws Exception {
    var busy = new Db(cfg, 300);
    try (var h = holdWriteLock()) {
      assertTrue(busy.claim("w", "e").isEmpty());
      release(h);
    }
  }

  @Test void sequentialCallsReuseOneConnection() {
    for (int i = 0; i < 100; i++) {
      enqueue("u" + i, 1, true, "e");
      db.claim("w", "e");
      db.counts();
    }
    assertEquals(1, db.openedConnections());
  }

  @Test void concurrentCallsOpenAtMostEightConnections() throws Exception {
    var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
    try {
      var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int t = 0; t < 8; t++) {
        int n = t;
        futures.add(pool.submit(() -> {
          for (int i = 0; i < 100; i++) {
            enqueue("t" + n + "-" + i, 1, true, "e");
            db.claim("w" + n, "e");
            db.counts();
          }
        }));
      }
      for (var f : futures) f.get(60, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertTrue(db.openedConnections() <= 8, "opened " + db.openedConnections());
  }

  @Test void connectionIsResetAfterFailureInsideTransaction() {
    assertThrows(IllegalStateException.class, () -> db.tx(c -> {
      c.setAutoCommit(false);
      try (var s = c.createStatement()) {
        s.executeUpdate("INSERT INTO jobs(utterance_id,revision,is_final,audio_path,snapshot_bytes,engine,status,next_run_at,created_at)"
            + " VALUES('leak',1,1,'/x/leak',1,'leak','queued',0,0)");
      }
      throw new java.sql.SQLException("boom");
    }));
    enqueue("u1", 1, true, "e");
    assertEquals(Map.of("e|queued", 1L), db.counts());
  }

  @Test void slowOperationIsLoggedWithOperationNameAcquireAndRunTimes() {
    var logs = captureDbLogs();
    try {
      db.tx(c -> { sleep(1100); return null; });
      db.tx(c -> null);
    } finally {
      stopCapturing(logs);
    }
    assertEquals(1, logs.list.size(), logs.list.toString());
    assertTrue(logs.list.get(0).getFormattedMessage()
        .matches("slow db op slowOperationIsLoggedWithOperationNameAcquireAndRunTimes: acquire \\d+ ms, run \\d+ ms"),
        logs.list.get(0).getFormattedMessage());
  }

  private static void sleep(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException e) { throw new IllegalStateException(e); }
  }

  private static ListAppender<ILoggingEvent> captureDbLogs() {
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Db.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    return appender;
  }

  private static void stopCapturing(ListAppender<ILoggingEvent> appender) {
    ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Db.class)).detachAppender(appender);
    appender.stop();
  }

  @Test void nonBusyFailureIsNotRetried() {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var e = assertThrows(IllegalStateException.class, () -> db.txRetryingBusy("x", c -> {
      calls.incrementAndGet();
      throw new java.sql.SQLException("boom");
    }));
    assertEquals("boom", e.getCause().getMessage());
    assertEquals(1, calls.get());
  }

  private void enqueue(String utt, int rev, boolean fin, String engine) { db.enqueue(utt, rev, fin, "/x/" + utt, 100, engine); }

  @Test void finalIsClaimedBeforePartialsThenNewestPartialFirst() {
    enqueue("u1", 1, false, "e");
    enqueue("u2", 1, false, "e");
    enqueue("u3", 1, true, "e");
    assertTrue(db.claim("w", "e").get().isFinal());
    assertEquals("u2", db.claim("w", "e").get().utteranceId());
    assertEquals("u1", db.claim("w", "e").get().utteranceId());
    assertTrue(db.claim("w", "e").isEmpty());
  }

  @Test void newerJobSupersedesQueuedPartialsOfSameUtteranceOnly() {
    enqueue("u1", 1, false, "e");
    enqueue("u1", 2, false, "e");
    enqueue("u2", 1, false, "e");
    enqueue("u1", 3, true, "e");
    var revs = new java.util.ArrayList<String>();
    db.claim("w", "e").ifPresent(j -> revs.add(j.utteranceId() + j.revision()));
    db.claim("w", "e").ifPresent(j -> revs.add(j.utteranceId() + j.revision()));
    assertTrue(db.claim("w", "e").isEmpty());
    assertEquals(java.util.List.of("u13", "u21"), revs);
  }

  @Test void claimOnlyReturnsJobsOfTheWorkersEngine() {
    enqueue("u1", 1, true, "a");
    assertTrue(db.claim("w", "b").isEmpty());
    assertTrue(db.claim("w", "a").isPresent());
  }

  @Test void claimingTwiceNeverReturnsTheSameJob() {
    enqueue("u1", 1, true, "e");
    assertTrue(db.claim("w1", "e").isPresent());
    assertTrue(db.claim("w2", "e").isEmpty());
  }

  @Test void finalRetriesUntilLimitThenFailsWhilePartialFailsImmediately() {
    enqueue("u1", 1, true, "e");
    db.fail(db.claim("w", "e").get(), "w", "boom", 1, 0);
    var retried = db.claim("w", "e").get();
    assertEquals(1, retried.retryCount());
    db.fail(retried, "w", "boom", 1, 0);
    assertTrue(db.claim("w", "e").isEmpty());
    assertEquals("failed", db.pollDone().get(0).status());

    enqueue("u2", 1, false, "e");
    db.fail(db.claim("w", "e").get(), "w", "boom", 5, 0);
    assertTrue(db.claim("w", "e").isEmpty());
  }

  @Test void oldestQueuedAgeIsPerEngineAndIgnoresNonQueuedJobs() throws Exception {
    assertEquals(Map.of(), db.oldestQueuedAgeMs(System.currentTimeMillis()));
    long before = System.currentTimeMillis();
    enqueue("u1", 1, true, "a");
    long after = System.currentTimeMillis();
    Thread.sleep(20);
    enqueue("u2", 1, true, "a");
    enqueue("u3", 1, true, "b");
    long now = System.currentTimeMillis() + 5_000;
    var ages = db.oldestQueuedAgeMs(now);
    assertEquals(java.util.Set.of("a", "b"), ages.keySet());
    assertTrue(ages.get("a") >= now - after && ages.get("a") <= now - before, "a=" + ages.get("a"));
    assertTrue(ages.get("b") < ages.get("a"));

    db.claim("w", "a");
    db.claim("w", "a");
    assertEquals(java.util.Set.of("b"), db.oldestQueuedAgeMs(now).keySet());
    assertEquals(0L, db.oldestQueuedAgeMs(0).get("b"));
  }

  @Test void failedSinceCountsPerEngineFromTheGivenInstantInclusive() throws Exception {
    assertEquals(Map.of(), db.failedSince(0));
    enqueue("u1", 1, false, "e");
    db.fail(db.claim("w", "e").get(), "w", "boom", 0, 0);
    enqueue("u2", 1, false, "other");
    var ok = db.claim("w", "other").get();
    db.complete(ok.id(), "w", "text");
    long completedAt;
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var s = c.createStatement();
         var r = s.executeQuery("SELECT completed_at FROM jobs WHERE status='failed'")) {
      assertTrue(r.next());
      completedAt = r.getLong(1);
    }
    assertEquals(Map.of("e", 1L), db.failedSince(completedAt));
    assertEquals(Map.of(), db.failedSince(completedAt + 1));
  }

  @Test void backoffDelaysTheRetry() {
    enqueue("u1", 1, true, "e");
    db.fail(db.claim("w", "e").get(), "w", "boom", 3, 60_000);
    assertTrue(db.claim("w", "e").isEmpty());
  }

  @Test void stuckProcessingJobsAreRequeued() {
    enqueue("u1", 1, true, "e");
    db.claim("dead-worker", "e");
    assertEquals(1, db.requeueStale(-1000, 5));
    assertTrue(db.claim("w", "e").isPresent());
  }

  @Test void completionByAReapedWorkerIsIgnored() {
    enqueue("u1", 1, true, "e");
    var j = db.claim("w1", "e").get();
    db.requeueStale(-1000, 5);
    var again = db.claim("w2", "e").get();
    db.complete(j.id(), "w1", "late");
    assertTrue(db.pollDone().isEmpty());
    db.complete(again.id(), "w2", "ok");
    assertEquals("ok", db.pollDone().get(0).text());
  }

  @Test void audioExpiresOnlyAfterEveryEnginesFinalSettled() throws Exception {
    enqueue("u1", 1, true, "a");
    enqueue("u1", 1, true, "b");
    db.complete(db.claim("w", "a").get().id(), "w", "x");
    Thread.sleep(5);
    assertTrue(db.expired(0, 0).isEmpty());
    db.complete(db.claim("w", "b").get().id(), "w", "y");
    Thread.sleep(5);
    assertEquals(1, db.expired(0, 0).size());
    assertTrue(db.expired(60_000, 60_000).isEmpty());
  }

  @Test void utterancesThatNeverGotAFinalAreReclaimedAfterTheFailedTtl() throws Exception {
    enqueue("u1", 1, false, "a");
    db.complete(db.claim("w", "a").get().id(), "w", "x");
    Thread.sleep(5);
    assertTrue(db.expired(60_000, 60_000).isEmpty());  // まだ新しい: 発話が継続中かもしれない
    assertEquals(1, db.expired(0, 0).size());
  }

  @Test void appliedResultsAreNotPolledAgain() {
    enqueue("u1", 1, true, "e");
    db.complete(db.claim("w", "e").get().id(), "w", "x");
    var done = db.pollDone();
    assertEquals(1, done.size());
    db.markApplied(java.util.List.of(done.get(0).id()));
    assertTrue(db.pollDone().isEmpty());
  }

  @Test void countsGroupJobsByEngineAndStatus() {
    enqueue("u1", 1, true, "a");
    enqueue("u2", 1, true, "a");
    enqueue("u3", 1, true, "b");
    db.claim("w", "b");
    var counts = db.counts();
    assertEquals(2L, counts.get("a|queued"));
    assertEquals(1L, counts.get("b|processing"));
  }

  @Test void knowsPathsOfEnqueuedAudioOnly() {
    enqueue("u1", 1, true, "e");
    assertTrue(db.knowsPath("/x/u1"));
    assertFalse(db.knowsPath("/x/other"));
  }

  @Test void guildRegistrationRoundTripsAndReRegisteringReplacesTheChannel() {
    assertNull(db.channelOf(1));
    db.register(1, 10);
    db.register(1, 11);
    assertEquals(11L, db.channelOf(1));
    assertNull(db.channelOf(2));
    db.unregister(1);
    assertNull(db.channelOf(1));
  }

  @Test void oldGuildRegistrationsMigrateOnceAndDoNotOverwriteNewRoutes() throws Exception {
    var tmp = koemoji.TestDirs.create("cwdb-migration");
    Path file = tmp.resolve("q.db");
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + file);
         var s = c.createStatement()) {
      s.execute("CREATE TABLE guilds(guild_id INTEGER PRIMARY KEY, channel_id INTEGER NOT NULL)");
      s.execute("INSERT INTO guilds(guild_id, channel_id) VALUES(1, 10)");
    }
    var cfg = Config.of(Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", file.toString())::get);
    var migrated = new Db(cfg);
    assertEquals(10L, migrated.channelOf(1));

    migrated.register(1, 11);
    var restarted = new Db(cfg);
    assertEquals(11L, restarted.channelOf(1));
  }

  @Test void engineRoutesOverrideDefaultAndFallBackAfterRemoval() {
    db.register(1, 10);
    db.register(1, "a", 11);
    db.register(2, "b", 22);

    assertEquals(11L, db.routeOf(1, "a"));
    assertEquals(10L, db.routeOf(1, "b"));
    assertEquals(Map.of("a", 11L, "b", 10L), db.routesOf(1, java.util.List.of("a", "b")));
    assertEquals(Map.of("b", 22L), db.routesOf(2, java.util.List.of("a", "b")));

    db.unregister(1, "a");
    assertEquals(10L, db.routeOf(1, "a"));
    assertTrue(db.hasRoutes(1));
    db.unregister(1);
    assertFalse(db.hasRoutes(1));
  }

  @Test void engineOnlyRoutesKeepGuildEnabledWithoutChangingOtherRoutes() {
    db.register(1, "a", 10);
    db.register(1, "b", 10);

    assertTrue(db.hasRoutes(1));
    assertNull(db.routeOf(1, "c"));
    assertEquals(Map.of("a", 10L, "b", 10L), db.routesOf(1, java.util.List.of("a", "b", "c")));
    db.unregister(1, "a");
    assertTrue(db.hasRoutes(1));
    assertEquals(10L, db.routeOf(1, "b"));
  }

  private static final int PRODUCERS = 4, PER_PRODUCER = 25, WORKERS = 4, TOTAL = PRODUCERS * PER_PRODUCER;

  /** reaper が回収した件数を返す。 */
  private int runConcurrently(boolean withReaper) throws Exception {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
    var completed = new java.util.concurrent.atomic.AtomicInteger();
    var reaped = new java.util.concurrent.atomic.AtomicInteger();
    var claimed = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
    var duplicates = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
    var pool = java.util.concurrent.Executors.newFixedThreadPool(PRODUCERS + WORKERS + 1);
    try {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<Void>>();
      for (int p = 0; p < PRODUCERS; p++) {
        int producer = p;
        tasks.add(pool.submit(() -> {
          for (int i = 0; i < PER_PRODUCER; i++) enqueue("u" + producer + "-" + i, 1, true, "e");
          return null;
        }));
      }
      for (int w = 0; w < WORKERS; w++) {
        String worker = "w" + w;
        tasks.add(pool.submit(() -> {
          while (completed.get() < TOTAL && System.nanoTime() < deadline) {
            var job = db.claim(worker, "e");
            if (job.isEmpty()) { Thread.sleep(5); continue; }
            if (!claimed.add(job.get().id())) duplicates.add(job.get().id());
            db.complete(job.get().id(), worker, "ok");
            completed.incrementAndGet();
          }
          return null;
        }));
      }
      if (withReaper) {
        tasks.add(pool.submit(() -> {
          while (completed.get() < TOTAL && System.nanoTime() < deadline) {
            reaped.addAndGet(db.requeueStale(60_000, 5));
            Thread.sleep(5);
          }
          return null;
        }));
      }
      for (var t : tasks) t.get(35, java.util.concurrent.TimeUnit.SECONDS);  // スレッド内の例外をここで再スローする
    } finally {
      pool.shutdownNow();
    }
    assertTrue(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
    assertEquals(TOTAL, completed.get());
    assertEquals(java.util.List.of(), java.util.List.copyOf(duplicates));
    assertEquals(Map.of("e|completed", (long) TOTAL), db.counts());
    return reaped.get();
  }

  @Test void concurrentEnqueueClaimAndCompleteLoseNoJobAndClaimEachOnce() throws Exception {
    runConcurrently(false);
  }

  @Test void reaperRunningConcurrentlyDoesNotRequeueFreshProcessingJobs() throws Exception {
    assertEquals(0, runConcurrently(true));
  }

  @Test void staleJobsAreFailedOnceRetriesAreUsedUp() {
    enqueue("u1", 1, true, "e");
    db.claim("dead-worker", "e");
    assertEquals(1, db.requeueStale(-1000, 0));  // retry_count 0 >= retryMax 0 なので、キューへ戻さず失敗にする
    assertTrue(db.claim("w", "e").isEmpty());
    assertEquals("failed", db.pollDone().get(0).status());
  }

  private java.util.List<String> userIds() throws Exception {
    var out = new java.util.ArrayList<String>();
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement();
         var r = st.executeQuery("SELECT utterance_id || '=' || COALESCE(user_id, 'null') FROM jobs ORDER BY job_id")) {
      while (r.next()) out.add(r.getString(1));
    }
    return out;
  }

  private void sql(String statement) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement()) { st.executeUpdate(statement); }
  }

  @Test void claimReportsHowLongTheJobWasRunnable() throws Exception {
    long now = System.currentTimeMillis();
    enqueue("u1", 1, true, "e");
    sql("UPDATE jobs SET created_at=" + (now - 8_000) + ", next_run_at=" + (now - 8_000));
    long waited = db.claim("w", "e").orElseThrow().waitedMs();
    assertTrue(waited >= 8_000 && waited < 13_000, "waited=" + waited);
  }

  @Test void backoffBeforeARetryIsNotCountedAsWaiting() throws Exception {
    long now = System.currentTimeMillis();
    enqueue("u1", 1, true, "e");
    sql("UPDATE jobs SET created_at=" + (now - 60_000) + ", next_run_at=" + (now - 3_000));
    long waited = db.claim("w", "e").orElseThrow().waitedMs();
    assertTrue(waited >= 3_000 && waited < 8_000, "waited=" + waited);
  }

  @Test void slowStartedSinceCountsOnlyJobsThatStartedAfterWaitingLongerThanTheThreshold() throws Exception {
    long now = System.currentTimeMillis();
    enqueue("slow", 1, true, "e");
    enqueue("quick", 1, true, "e");
    enqueue("queued", 1, true, "e");
    sql("UPDATE jobs SET created_at=" + (now - 10_000) + ", next_run_at=" + (now - 10_000) + " WHERE utterance_id='slow'");
    sql("UPDATE jobs SET created_at=" + (now - 20_000) + ", next_run_at=" + (now - 20_000) + " WHERE utterance_id='queued'");
    assertEquals("slow", dbClaimUtterance());
    assertEquals("quick", dbClaimUtterance());
    assertEquals(Map.of("e", 1L), db.slowStartedSince(0, 5_000));
    assertEquals(Map.of(), db.slowStartedSince(0, 60_000));
    assertEquals(Map.of(), db.slowStartedSince(now + 60_000, 5_000));
  }

  private String dbClaimUtterance() {
    return db.claim("w", "e").orElseThrow().utteranceId();
  }

  private void finish(String utt, String engine, String text) {
    enqueue(utt, 1, true, engine);
    db.complete(db.claim("w", engine).orElseThrow().id(), "w", text);
  }

  private java.util.List<String> quality() throws Exception {
    var out = new java.util.ArrayList<String>();
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement();
         var r = st.executeQuery("SELECT utterance_id || ':' || agreement || ':' || low_agreement || ':' || engines FROM utterance_quality")) {
      while (r.next()) out.add(r.getString(1));
    }
    return out;
  }

  @Test void agreementIsRecordedOnlyOnceEveryFinalHasSettledAndAtLeastTwoCompleted() throws Exception {
    finish("u1", "a", "こんにちは");
    assertTrue(db.recordAgreement("u1", 0.5).isEmpty());
    enqueue("u1", 1, true, "b");
    assertTrue(db.recordAgreement("u1", 0.5).isEmpty(), "b's final is still queued");
    db.complete(db.claim("w", "b").orElseThrow().id(), "w", "こんにちは");
    assertEquals(1.0, db.recordAgreement("u1", 0.5).orElseThrow());
    assertEquals(java.util.List.of("u1:1.0:0:2"), quality());
    assertEquals(1.0, db.recordAgreement("u1", 0.5).orElseThrow());
    assertEquals(java.util.List.of("u1:1.0:0:2"), quality());
  }

  @Test void agreementBelowTheThresholdIsFlaggedAndFailedFinalsAreNotCounted() throws Exception {
    finish("u1", "a", "あいう");
    finish("u1", "b", "えおか");
    enqueue("u1", 1, true, "c");
    db.fail(db.claim("w", "c").orElseThrow(), "w", "boom", 0, 0);
    assertEquals(0.0, db.recordAgreement("u1", 0.5).orElseThrow());
    assertEquals(java.util.List.of("u1:0.0:1:2"), quality());
  }

  @Test void agreementEqualToTheThresholdIsNotFlagged() throws Exception {
    finish("u1", "a", "あいうえお");
    finish("u1", "b", "あいうえか");
    assertEquals(0.8, db.recordAgreement("u1", Double.parseDouble("0.8")).orElseThrow());
    assertEquals(java.util.List.of("u1:0.8:0:2"), quality());
  }

  @Test void agreementIsNotRecordedWhenOnlyOneFinalCompleted() throws Exception {
    finish("u1", "a", "あいう");
    enqueue("u1", 1, true, "b");
    db.fail(db.claim("w", "b").orElseThrow(), "w", "boom", 0, 0);
    assertTrue(db.recordAgreement("u1", 0.5).isEmpty());
    assertEquals(java.util.List.of(), quality());
  }

  @Test void deletingAnUtteranceAlsoDeletesItsAgreement() throws Exception {
    finish("u1", "a", "あ");
    finish("u1", "b", "あ");
    finish("u2", "a", "い");
    finish("u2", "b", "い");
    db.recordAgreement("u1", 0.5);
    db.recordAgreement("u2", 0.5);
    db.deleteUtterance("u1");
    assertEquals(java.util.List.of("u2:1.0:0:2"), quality());
  }

  @Test void enqueueStoresTheSpeakerAndTheShortFormLeavesItNull() throws Exception {
    db.enqueue("u1", 1, true, "/x/u1", 100, "e", 42L);
    db.enqueue("u2", 1, true, "/x/u2", 100, "e");
    assertEquals(java.util.List.of("u1=42", "u2=null"), userIds());
  }

  @Test void userIdColumnIsAddedToAnOlderDatabaseOnce() throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement()) {
      st.execute("ALTER TABLE jobs DROP COLUMN user_id");
      st.execute("DELETE FROM schema_migrations WHERE name='jobs_user_id_v1'");
    }
    var reopened = new Db(cfg);
    reopened.enqueue("u1", 1, true, "/x/u1", 100, "e", 7L);
    new Db(cfg);
    assertEquals(java.util.List.of("u1=7"), userIds());
  }

  @Test void enqueueAllRegistersNoEngineWhenOneInsertFails() throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement()) {
      st.execute("CREATE TRIGGER reject_b BEFORE INSERT ON jobs WHEN NEW.engine='b' BEGIN SELECT RAISE(ABORT, 'test failure'); END");
    }
    assertThrows(IllegalStateException.class, () -> db.enqueueAll("u1", 1, true, "/x/u1", 100, java.util.List.of("a", "b"), null));
    assertEquals(0, db.pendingJobCount());
  }

  @Test void onlyTheOwnersProcessingJobsAreReleasedWithoutCountingAsARetry() {
    db.enqueue("u1", 1, true, "/x/u1", 100, "e");
    db.enqueue("u2", 1, true, "/x/u2", 100, "e");
    db.claim("host-1-0", "e");
    db.claim("host-12-0", "e");

    assertEquals(1, db.requeueOwned("host-1-"));

    var released = db.claim("w", "e").get();
    assertEquals("u1", released.utteranceId());
    assertEquals(0, released.retryCount());
    assertTrue(db.claim("w", "e").isEmpty());
  }

  @Test void migratingAnOlderDatabaseWaitsForAnotherWritersLock() throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = c.createStatement()) {
      st.execute("ALTER TABLE jobs DROP COLUMN user_id");
      st.execute("DELETE FROM schema_migrations WHERE name='jobs_user_id_v1'");
      st.execute("BEGIN IMMEDIATE");
      var start = java.util.concurrent.CompletableFuture.runAsync(() -> new Db(cfg));
      Thread.sleep(2_000);
      st.execute("COMMIT");
      start.get(20, java.util.concurrent.TimeUnit.SECONDS);
    }
  }

  @Test void concurrentStartupCreatesANewDatabase() throws Exception {
    for (int round = 0; round < 300; round++) {  // 競合は確率的なので、回数で再現させる
      var dir = queueDb.resolveSibling("new" + round);
      startConcurrently(Config.of(Map.of("QUEUE_DB", dir.resolve("q.db").toString(), "AUDIO_DIR", dir.resolve("audio").toString())::get));
    }
  }

  private static void startConcurrently(Config config) throws Exception {
    var go = new java.util.concurrent.CountDownLatch(1);
    var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
    var threads = java.util.stream.IntStream.range(0, 3).mapToObj(i -> Thread.ofPlatform().start(() -> {
      try { go.await(); new Db(config); } catch (Throwable t) { failures.add(t); }
    })).toList();
    go.countDown();
    for (var thread : threads) thread.join();
    assertEquals(java.util.List.of(), java.util.List.copyOf(failures));
  }
}
