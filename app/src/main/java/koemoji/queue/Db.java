package koemoji.queue;

import koemoji.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** capture と worker のプロセスが共有する、SQLite によるジョブキュー。WAL を使い、ジョブの取得はアトミックに行う。 */
public final class Db {
  private static final String DEFAULT_ENGINE = "";

  /** waitedMs は、ジョブが実行可能になってから (再試行のバックオフが明けてから) worker が取得するまでの時間。 */
  public record Job(long id, String utteranceId, int revision, boolean isFinal, String audioPath, long snapshotBytes, int retryCount, long waitedMs) {}
  public record Done(long id, String utteranceId, String engine, int revision, boolean isFinal, String status, String text,
      double logProbabilitySum, int scoredTokenCount, long createdAt) {}

  public interface Sql<T> { T run(Connection c) throws SQLException; }

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Db.class);
  private static final int SQLITE_BUSY = 5;
  private static final long BUSY_RETRY_WAIT_MS = 200;
  private static final int BUSY_RETRIES = 2;
  private static final int MAX_IDLE = 8;
  private static final long SLOW_OP_MS = 1_000;

  private final String url;
  private final Path walPath;
  private final int busyTimeoutMs;
  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicInteger inUse = new AtomicInteger();
  // 接続はスレッドに紐づけない。スレッドが入れ替わっても、接続が漏れないようにするため
  private final ArrayBlockingQueue<Connection> idle = new ArrayBlockingQueue<>(MAX_IDLE);

  public Db(Config cfg) {
    this(cfg, 10_000);
  }

  Db(Config cfg, int busyTimeoutMs) {
    try {
      mkdirs(cfg);
    } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
    url = "jdbc:sqlite:" + cfg.queueDb();
    walPath = Path.of(cfg.queueDb() + "-wal");
    this.busyTimeoutMs = busyTimeoutMs;
    // journal_mode は DB に永続する。接続のたびに適用するとロックを要するため、ここで 1 回だけ設定する
    // 新しい DB を複数プロセスが同時に開くと、busy_timeout を待たずに SQLITE_BUSY になるので、やり直す
    txRetryingBusy("journalMode", c -> {
      try (Statement s = c.createStatement()) { s.execute("PRAGMA journal_mode=WAL"); }
      return null;
    });
    txRetryingBusy("migrate", c -> {
      try (Statement s = c.createStatement()) {
        // capture と worker が同時に起動しても移行が重ならないよう、最初に書き込みロックを取る
        s.execute("BEGIN IMMEDIATE");
        try {
          createSchema(c, s);
          s.execute("COMMIT");
        } catch (SQLException | RuntimeException e) {
          s.execute("ROLLBACK");
          throw e;
        }
      }
      return null;
    });
  }

  private static void createSchema(Connection c, Statement s) throws SQLException {
    s.execute("""
        CREATE TABLE IF NOT EXISTS jobs(
          job_id INTEGER PRIMARY KEY AUTOINCREMENT, utterance_id TEXT NOT NULL, revision INTEGER NOT NULL,
          is_final INTEGER NOT NULL, audio_path TEXT NOT NULL, snapshot_bytes INTEGER NOT NULL,
          engine TEXT NOT NULL, status TEXT NOT NULL, retry_count INTEGER NOT NULL DEFAULT 0,
          next_run_at INTEGER NOT NULL, created_at INTEGER NOT NULL, started_at INTEGER, completed_at INTEGER,
          worker_id TEXT, error TEXT, text TEXT, applied INTEGER NOT NULL DEFAULT 0)""");
    s.execute("CREATE INDEX IF NOT EXISTS jobs_status ON jobs(status, next_run_at)");
    s.execute("CREATE INDEX IF NOT EXISTS jobs_utt ON jobs(utterance_id)");
    s.execute("CREATE INDEX IF NOT EXISTS jobs_path ON jobs(audio_path)");
    s.execute("CREATE INDEX IF NOT EXISTS jobs_unapplied ON jobs(status) WHERE applied=0");
    s.execute("CREATE TABLE IF NOT EXISTS guilds(guild_id INTEGER PRIMARY KEY, channel_id INTEGER NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS guild_channels(guild_id INTEGER NOT NULL, engine TEXT NOT NULL, channel_id INTEGER NOT NULL, PRIMARY KEY(guild_id, engine))");
    s.execute("CREATE TABLE IF NOT EXISTS schema_migrations(name TEXT PRIMARY KEY)");
    migrate(c, "guild_channels_v1",
        "INSERT OR IGNORE INTO guild_channels(guild_id, engine, channel_id) SELECT guild_id, '', channel_id FROM guilds");
    migrate(c, "asr_scores_v1",
        "ALTER TABLE jobs ADD COLUMN log_probability_sum REAL NOT NULL DEFAULT 0",
        "ALTER TABLE jobs ADD COLUMN scored_token_count INTEGER NOT NULL DEFAULT 0");
    migrate(c, "jobs_user_id_v1", "ALTER TABLE jobs ADD COLUMN user_id INTEGER");
    s.execute("""
        CREATE TABLE IF NOT EXISTS utterance_quality(
          utterance_id TEXT PRIMARY KEY, agreement REAL NOT NULL, low_agreement INTEGER NOT NULL,
          engines INTEGER NOT NULL, computed_at INTEGER NOT NULL)""");
    // 投稿が済んでいない (発話, エンジン) の投稿先。再起動をまたいで結果を投稿するために持つ
    s.execute("""
        CREATE TABLE IF NOT EXISTS utterance_routes(
          utterance_id TEXT NOT NULL, engine TEXT NOT NULL, guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL,
          started_at INTEGER NOT NULL, name TEXT NOT NULL, channel_id INTEGER, message_id INTEGER,
          stable_text TEXT NOT NULL DEFAULT '', done INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(utterance_id, engine))""");
  }

  private static void migrate(Connection c, String name, String... statements) throws SQLException {
    try (var check = c.prepareStatement("SELECT 1 FROM schema_migrations WHERE name=?")) {
      check.setString(1, name);
      try (var r = check.executeQuery()) { if (r.next()) return; }
    }
    try (Statement s = c.createStatement()) {
      for (String sql : statements) s.executeUpdate(sql);
    }
    try (var mark = c.prepareStatement("INSERT INTO schema_migrations(name) VALUES(?)")) {
      mark.setString(1, name);
      mark.executeUpdate();
    }
  }

  private static void mkdirs(Config cfg) throws IOException {
    Files.createDirectories(cfg.queueDb().toAbsolutePath().getParent());
    Files.createDirectories(cfg.audioDir());
  }

  private Connection conn() throws SQLException {
    Properties p = new Properties();
    p.setProperty("busy_timeout", String.valueOf(busyTimeoutMs));
    p.setProperty("synchronous", "NORMAL");
    var c = DriverManager.getConnection(url, p);
    opened.incrementAndGet();
    return c;
  }

  /** これまでに開いた物理接続の累計。 */
  int openedConnections() { return opened.get(); }

  <T> T tx(Sql<T> f) {
    return tx(null, f);
  }

  /** op が null のときは、ログに出す操作名を呼び出し元のメソッド名から解決する。 */
  private <T> T tx(String op, Sql<T> f) {
    long start = System.nanoTime();
    long acquiredAt = start;
    boolean busy = false;
    Connection c = null;
    inUse.incrementAndGet();
    try {
      c = idle.poll();
      if (c == null) c = conn();
      acquiredAt = System.nanoTime();
      return f.run(c);
    } catch (SQLException e) {
      busy = isBusy(e);
      throw new IllegalStateException(e);
    } finally {
      giveBack(c);
      long end = System.nanoTime();
      int using = inUse.getAndDecrement();
      if (busy) {
        log.warn("{} hit SQLITE_BUSY after {} ms (in use: {}, idle: {}, wal: {} bytes)", op != null ? op : callerOf(),
            (end - start) / 1_000_000, using, idle.size(), walBytes());
      } else if (end - start >= SLOW_OP_MS * 1_000_000) {
        log.warn("slow db op {}: acquire {} ms, run {} ms", op != null ? op : callerOf(),
            (acquiredAt - start) / 1_000_000, (end - acquiredAt) / 1_000_000);
      }
    }
  }

  /** 未完了のトランザクションは rollback して autoCommit を戻し、プールで再利用する。リセットに失敗した接続と、プールが満杯のときの接続は閉じる。 */
  private void giveBack(Connection c) {
    if (c == null) return;
    boolean reusable = false;
    try {
      if (!c.getAutoCommit()) {
        c.rollback();
        c.setAutoCommit(true);
      }
      reusable = idle.offer(c);
    } catch (SQLException e) {
      log.warn("discarding a connection that could not be reset", e);
    }
    if (!reusable) {
      try {
        c.close();
      } catch (SQLException e) {
        log.warn("could not close a connection", e);
      }
    }
  }

  private static boolean isBusy(Throwable e) {
    return e instanceof org.sqlite.SQLiteException se && (se.getResultCode().code & 0xff) == SQLITE_BUSY;
  }

  private static String callerOf() {
    var own = List.of("callerOf", "tx", "txRetryingBusy");
    return StackWalker.getInstance().walk(s -> s.map(StackWalker.StackFrame::getMethodName)
        .filter(n -> !own.contains(n) && !n.startsWith("lambda$")).findFirst().orElse("unknown"));
  }

  private long walBytes() {
    try {
      return Files.size(walPath);
    } catch (IOException e) {
      return -1;
    }
  }

  /** SQLITE_BUSY のときだけ、新しいトランザクションで最大 BUSY_RETRIES 回やり直す。f はロールバックされても再実行して安全な処理に限る。 */
  <T> T txRetryingBusy(String op, Sql<T> f) {
    for (int attempt = 0; ; attempt++) {
      try {
        return tx(op, f);
      } catch (IllegalStateException e) {
        if (!isBusy(e.getCause()) || attempt >= BUSY_RETRIES) throw e;
        log.warn("{} hit SQLITE_BUSY; retrying", op);
        try {
          Thread.sleep(BUSY_RETRY_WAIT_MS);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  /** 同じ発話・エンジンのキュー済み partial は、より新しいジョブで置き換える。final は捨てない。 */
  public void enqueue(String utt, int rev, boolean fin, String path, long bytes, String engine) {
    enqueue(utt, rev, fin, path, bytes, engine, null);
  }

  /** userId は発話した Discord ユーザーの ID。不明なとき (replay など) は null。 */
  public void enqueue(String utt, int rev, boolean fin, String path, long bytes, String engine, Long userId) {
    enqueueAll(utt, rev, fin, path, bytes, List.of(engine), userId);
  }

  /** 全エンジン分を 1 つのトランザクションで登録し、一部のエンジンだけに登録されないようにする。 */
  public void enqueueAll(String utt, int rev, boolean fin, String path, long bytes, List<String> engines, Long userId) {
    txRetryingBusy("enqueue", c -> {
      c.setAutoCommit(false);
      long now = System.currentTimeMillis();
      try (var u = c.prepareStatement(
               "UPDATE jobs SET status='superseded' WHERE utterance_id=? AND engine=? AND is_final=0 AND status='queued'");
           var i = c.prepareStatement("""
               INSERT INTO jobs(utterance_id,revision,is_final,audio_path,snapshot_bytes,engine,status,next_run_at,created_at,user_id)
               VALUES(?,?,?,?,?,?,'queued',?,?,?)""")) {
        for (String engine : engines) {
          u.setString(1, utt); u.setString(2, engine); u.executeUpdate();
          i.setString(1, utt); i.setInt(2, rev); i.setInt(3, fin ? 1 : 0); i.setString(4, path);
          i.setLong(5, bytes); i.setString(6, engine); i.setLong(7, now); i.setLong(8, now);
          if (userId == null) i.setNull(9, Types.INTEGER); else i.setLong(9, userId);
          i.executeUpdate();
        }
      }
      c.commit();
      return null;
    });
  }

  /** 投稿が済んでいない発話の、1 エンジン分の情報。channelId と messageId は、ないとき null。done はそのエンジンの投稿が済んだことを示す。 */
  public record Route(String engine, long guildId, long userId, long startedAtMs, String name, Long channelId, Long messageId, String stableText, boolean done) {}

  public void saveRoutes(String utt, long guildId, long userId, long startedAtMs, String name, Collection<String> engines, Map<String, Long> channels) {
    txRetryingBusy("saveRoutes", c -> {
      c.setAutoCommit(false);
      try (var p = c.prepareStatement(
          "INSERT OR REPLACE INTO utterance_routes(utterance_id,engine,guild_id,user_id,started_at,name,channel_id) VALUES(?,?,?,?,?,?,?)")) {
        for (String engine : engines) {
          p.setString(1, utt); p.setString(2, engine); p.setLong(3, guildId); p.setLong(4, userId);
          p.setLong(5, startedAtMs); p.setString(6, name);
          if (channels.get(engine) == null) p.setNull(7, Types.INTEGER); else p.setLong(7, channels.get(engine));
          p.executeUpdate();
        }
      }
      c.commit();
      return null;
    });
  }

  public List<Route> routesOfUtterance(String utt) {
    return tx(c -> {
      var out = new ArrayList<Route>();
      try (var p = c.prepareStatement(
          "SELECT engine,guild_id,user_id,started_at,name,channel_id,message_id,stable_text,done FROM utterance_routes WHERE utterance_id=?")) {
        p.setString(1, utt);
        try (var r = p.executeQuery()) {
          while (r.next()) {
            long channel = r.getLong(6);
            Long channelId = r.wasNull() ? null : channel;
            long message = r.getLong(7);
            Long messageId = r.wasNull() ? null : message;
            out.add(new Route(r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5), channelId, messageId, r.getString(8), r.getInt(9) == 1));
          }
        }
      }
      return out;
    });
  }

  /** 発話を表示しているメッセージと、その手前の確定済みテキストを控える。 */
  public void saveMessage(String utt, String engine, long messageId, String stableText) {
    txRetryingBusy("saveMessage", c -> {
      try (var p = c.prepareStatement("UPDATE utterance_routes SET message_id=?, stable_text=? WHERE utterance_id=? AND engine=?")) {
        p.setLong(1, messageId); p.setString(2, stableText); p.setString(3, utt); p.setString(4, engine);
        p.executeUpdate();
      }
      return null;
    });
  }

  /** 1 エンジン分の投稿を完了にする。投稿先の共有の判定に使うので、行は全エンジンが済むまで残す。 */
  public void finishRoute(String utt, String engine) {
    txRetryingBusy("finishRoute", c -> {
      c.setAutoCommit(false);
      try (var p = c.prepareStatement("UPDATE utterance_routes SET done=1 WHERE utterance_id=? AND engine=?");
           var q = c.prepareStatement("""
               DELETE FROM utterance_routes WHERE utterance_id=?
               AND NOT EXISTS(SELECT 1 FROM utterance_routes WHERE utterance_id=? AND done=0)""")) {
        p.setString(1, utt); p.setString(2, engine); p.executeUpdate();
        q.setString(1, utt); q.setString(2, utt); q.executeUpdate();
      }
      c.commit();
      return null;
    });
  }

  /** ジョブが 1 件も登録されないまま残った発話情報を消す。 */
  public void deleteOrphanRoutes(long olderThanMs) {
    tx(c -> {
      try (var p = c.prepareStatement(
          "DELETE FROM utterance_routes WHERE started_at<? AND utterance_id NOT IN (SELECT utterance_id FROM jobs)")) {
        p.setLong(1, System.currentTimeMillis() - olderThanMs);
        p.executeUpdate();
      }
      return null;
    });
  }

  /** ジョブをアトミックに取得する。final を古い順に先に、次に partial を新しい順に取る。 */
  public Optional<Job> claim(String worker, String engine) {
    return tx(c -> {
      long now = System.currentTimeMillis();
      // キューが空のときに書き込みトランザクションを張らない。取得の可否は、下の UPDATE の 1 文だけで決まる
      try (var q = c.prepareStatement("SELECT 1 FROM jobs WHERE status='queued' AND engine=? AND next_run_at<=? LIMIT 1")) {
        q.setString(1, engine); q.setLong(2, now);
        try (var r = q.executeQuery()) {
          if (!r.next()) return Optional.empty();
        }
      }
      try (var p = c.prepareStatement("""
          UPDATE jobs SET status='processing', worker_id=?, started_at=? WHERE job_id=(
            SELECT job_id FROM jobs WHERE status='queued' AND engine=? AND next_run_at<=?
            ORDER BY is_final DESC, CASE WHEN is_final=1 THEN job_id ELSE -job_id END LIMIT 1)
          RETURNING job_id, utterance_id, revision, is_final, audio_path, snapshot_bytes, retry_count, created_at, next_run_at""")) {
        p.setString(1, worker); p.setLong(2, now); p.setString(3, engine); p.setLong(4, now);
        try (var r = p.executeQuery()) {
          return r.next() ? Optional.of(new Job(r.getLong(1), r.getString(2), r.getInt(3), r.getInt(4) == 1,
              r.getString(5), r.getLong(6), r.getInt(7), Math.max(0, now - Math.max(r.getLong(8), r.getLong(9))))) : Optional.empty();
        }
      }
    });
  }

  /** ジョブを取得した worker だけが確定できる。reaper に回収された worker の遅れた結果は無視する。 */
  public void complete(long id, String worker, String text) {
    complete(id, worker, text, 0, 0);
  }

  public void complete(long id, String worker, String text, double logProbabilitySum, int scoredTokenCount) {
    txRetryingBusy("complete", c -> {
      try (var p = c.prepareStatement(
          "UPDATE jobs SET status='completed', text=?, log_probability_sum=?, scored_token_count=?, completed_at=? WHERE job_id=? AND status='processing' AND worker_id=?")) {
        p.setString(1, text); p.setDouble(2, logProbabilitySum); p.setInt(3, scoredTokenCount);
        p.setLong(4, System.currentTimeMillis()); p.setLong(5, id); p.setString(6, worker); p.executeUpdate();
      }
      return null;
    });
  }

  /** final は retryMax まで指数バックオフで再試行する。partial は使い捨てなので、そのまま失敗にする。 */
  public void fail(Job j, String worker, String err, int retryMax, int backoffMs) {
    txRetryingBusy("fail", c -> {
      long now = System.currentTimeMillis();
      boolean retry = j.isFinal() && j.retryCount() < retryMax;
      try (var p = c.prepareStatement(retry
          ? "UPDATE jobs SET status='queued', retry_count=retry_count+1, next_run_at=?, error=? WHERE job_id=? AND status='processing' AND worker_id=?"
          : "UPDATE jobs SET status='failed', completed_at=?, error=? WHERE job_id=? AND status='processing' AND worker_id=?")) {
        p.setLong(1, retry ? now + ((long) backoffMs << j.retryCount()) : now);
        p.setString(2, err); p.setLong(3, j.id()); p.setString(4, worker); p.executeUpdate();
      }
      return null;
    });
  }

  /**
   * クラッシュからの回復。processing のまま止まったジョブ(worker の異常終了)はキューへ戻す。
   * すでに retryMax 回使い切ったジョブは失敗にし、worker を落とし続けるジョブが無限に繰り返されないようにする。
   */
  public int requeueStale(long timeoutMs, int retryMax) {
    long startedBefore = System.currentTimeMillis() - timeoutMs;
    return tx(c -> {
      try (var give = c.prepareStatement(
               "UPDATE jobs SET status='failed', completed_at=?, error='worker lost' WHERE status='processing' AND started_at<? AND retry_count>=?");
           var retry = c.prepareStatement(
               "UPDATE jobs SET status='queued', retry_count=retry_count+1 WHERE status='processing' AND started_at<?")) {
        give.setLong(1, System.currentTimeMillis()); give.setLong(2, startedBefore); give.setInt(3, retryMax);
        int failed = give.executeUpdate();
        retry.setLong(1, startedBefore);
        return failed + retry.executeUpdate();
      }
    });
  }

  /** 正常に終了するプロセスが、自分の取得したジョブ(worker_id が ownerPrefix で始まる)をキューへ戻す。ジョブの失敗ではないので、retry_count は増やさない。 */
  public int requeueOwned(String ownerPrefix) {
    return tx(c -> {
      try (var p = c.prepareStatement("UPDATE jobs SET status='queued' WHERE status='processing' AND instr(worker_id, ?)=1")) {
        p.setString(1, ownerPrefix);
        return p.executeUpdate();
      }
    });
  }

  public List<Done> pollDone() {
    return tx(c -> {
      var out = new ArrayList<Done>();
      try (var s = c.createStatement(); var r = s.executeQuery("""
          SELECT job_id, utterance_id, engine, revision, is_final, status, text, log_probability_sum, scored_token_count, created_at FROM jobs
          WHERE applied=0 AND status IN ('completed','failed') ORDER BY job_id""")) {
        while (r.next()) out.add(new Done(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.getInt(5) == 1,
            r.getString(6), r.getString(7), r.getDouble(8), r.getInt(9), r.getLong(10)));
      }
      return out;
    });
  }

  public void markApplied(Collection<Long> ids) {
    if (ids.isEmpty()) return;
    tx(c -> {
      try (var p = c.prepareStatement("UPDATE jobs SET applied=1 WHERE job_id=?")) {
        for (long id : ids) { p.setLong(1, id); p.addBatch(); }
        p.executeBatch();
      }
      return null;
    });
  }

  /**
   * すべての final が TTL より前に確定した発話を [utteranceId, audioPath] で返す。
   * final のない発話(発話の途中でプロセスが止まった場合)は、最新のジョブが失敗時の TTL より古くなったら回収対象にする。
   */
  public List<String[]> expired(long doneTtlMs, long failedTtlMs) {
    return tx(c -> {
      var out = new ArrayList<String[]>();
      long now = System.currentTimeMillis();
      // 全エンジンの final が確定済みであること。TTL は最後に確定した final から数え、1 つでも失敗していれば長い方を使う
      try (var p = c.prepareStatement("""
          SELECT utterance_id, MIN(audio_path) FROM jobs GROUP BY utterance_id
          HAVING SUM(is_final=1 AND status IN ('queued','processing'))=0 AND CASE
            WHEN SUM(is_final)>0 THEN MAX(CASE WHEN is_final=1 THEN completed_at END)
                 < ? - CASE WHEN SUM(is_final=1 AND status='failed')>0 THEN ? ELSE ? END
            ELSE MAX(created_at) < ? - ? END""")) {
        p.setLong(1, now); p.setLong(2, failedTtlMs); p.setLong(3, doneTtlMs);
        p.setLong(4, now); p.setLong(5, failedTtlMs);
        try (var r = p.executeQuery()) { while (r.next()) out.add(new String[] {r.getString(1), r.getString(2)}); }
      }
      return out;
    });
  }

  public void deleteUtterance(String utt) {
    tx(c -> {
      c.setAutoCommit(false);
      try (var p = c.prepareStatement("DELETE FROM jobs WHERE utterance_id=?");
           var q = c.prepareStatement("DELETE FROM utterance_quality WHERE utterance_id=?");
           var r = c.prepareStatement("DELETE FROM utterance_routes WHERE utterance_id=?")) {
        p.setString(1, utt); p.executeUpdate();
        q.setString(1, utt); q.executeUpdate();
        r.setString(1, utt); r.executeUpdate();
      }
      c.commit();
      return null;
    });
  }

  /**
   * 発話の final がすべて確定し、completed が 2 件以上あるときだけ、出力の平均一致度を保存して返す。
   * まだ queued / processing の final があるとき、比べる相手がないときは、何も保存せず空を返す。何度呼んでも結果は同じ。
   */
  public OptionalDouble recordAgreement(String utt, double lowThreshold) {
    return txRetryingBusy("recordAgreement", c -> {
      var texts = new ArrayList<String>();
      try (var p = c.prepareStatement("SELECT status, text FROM jobs WHERE utterance_id=? AND is_final=1")) {
        p.setString(1, utt);
        try (var r = p.executeQuery()) {
          while (r.next()) {
            String status = r.getString(1);
            if (status.equals("queued") || status.equals("processing")) return OptionalDouble.empty();
            if (status.equals("completed")) texts.add(r.getString(2) == null ? "" : r.getString(2));
          }
        }
      }
      if (texts.size() < 2) return OptionalDouble.empty();
      double agreement = koemoji.TextDiff.agreement(texts);
      try (var p = c.prepareStatement("INSERT OR REPLACE INTO utterance_quality(utterance_id, agreement, low_agreement, engines, computed_at) VALUES(?,?,?,?,?)")) {
        p.setString(1, utt); p.setDouble(2, agreement); p.setInt(3, agreement < lowThreshold ? 1 : 0);
        p.setInt(4, texts.size()); p.setLong(5, System.currentTimeMillis());
        p.executeUpdate();
      }
      return OptionalDouble.of(agreement);
    });
  }

  /** "engine|status" をキーにしたジョブ数。 */
  public Map<String, Long> counts() {
    return tx(c -> {
      var out = new TreeMap<String, Long>();
      try (var s = c.createStatement(); var r = s.executeQuery("SELECT engine, status, COUNT(*) FROM jobs GROUP BY engine, status")) {
        while (r.next()) out.put(r.getString(1) + "|" + r.getString(2), r.getLong(3));
      }
      return out;
    });
  }

  /** エンジンごとの、最も古い queued ジョブの年齢(ミリ秒)。queued が無いエンジンは含まれない。 */
  public Map<String, Long> oldestQueuedAgeMs(long nowMs) {
    return tx(c -> {
      var out = new TreeMap<String, Long>();
      try (var s = c.createStatement(); var r = s.executeQuery("SELECT engine, MIN(created_at) FROM jobs WHERE status='queued' GROUP BY engine")) {
        while (r.next()) out.put(r.getString(1), Math.max(0, nowMs - r.getLong(2)));
      }
      return out;
    });
  }

  /** エンジンごとの、sinceMs 以降(その時刻を含む)に失敗したジョブ数。失敗が無いエンジンは含まれない。 */
  public Map<String, Long> failedSince(long sinceMs) {
    return tx(c -> {
      var out = new TreeMap<String, Long>();
      try (var p = c.prepareStatement("SELECT engine, COUNT(*) FROM jobs WHERE status='failed' AND completed_at>=? GROUP BY engine")) {
        p.setLong(1, sinceMs);
        try (var r = p.executeQuery()) {
          while (r.next()) out.put(r.getString(1), r.getLong(2));
        }
      }
      return out;
    });
  }

  /** エンジンごとの、sinceMs 以降に開始したジョブのうち、実行可能になってから thresholdMs を超えて待ったものの数。該当が無いエンジンは含まれない。 */
  public Map<String, Long> slowStartedSince(long sinceMs, long thresholdMs) {
    return tx(c -> {
      var out = new TreeMap<String, Long>();
      try (var p = c.prepareStatement(
          "SELECT engine, COUNT(*) FROM jobs WHERE started_at>=? AND started_at - MAX(created_at, next_run_at) > ? GROUP BY engine")) {
        p.setLong(1, sinceMs); p.setLong(2, thresholdMs);
        try (var r = p.executeQuery()) {
          while (r.next()) out.put(r.getString(1), r.getLong(2));
        }
      }
      return out;
    });
  }

  public long pendingJobCount() {
    return tx(c -> {
      try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM jobs WHERE status IN ('queued','processing')")) {
        return r.next() ? r.getLong(1) : 0;
      }
    });
  }

  public long unappliedResultCount() {
    return tx(c -> {
      try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM jobs WHERE applied=0 AND status IN ('completed','failed')")) {
        return r.next() ? r.getLong(1) : 0;
      }
    });
  }

  public boolean knowsPath(String path) {
    return tx(c -> {
      try (var p = c.prepareStatement("SELECT 1 FROM jobs WHERE audio_path=? LIMIT 1")) {
        p.setString(1, path);
        try (var r = p.executeQuery()) { return r.next(); }
      }
    });
  }

  public void register(long guild, long channel) {
    register(guild, DEFAULT_ENGINE, channel);
  }

  public void register(long guild, String engine, long channel) {
    String key = engine == null ? DEFAULT_ENGINE : engine;
    tx(c -> {
      try (var p = c.prepareStatement("INSERT OR REPLACE INTO guild_channels(guild_id, engine, channel_id) VALUES(?,?,?)")) {
        p.setLong(1, guild);
        p.setString(2, key);
        p.setLong(3, channel);
        p.executeUpdate();
      }
      return null;
    });
  }

  public void unregister(long guild) {
    unregister(guild, null);
  }

  public void unregister(long guild, String engine) {
    tx(c -> {
      try (var p = c.prepareStatement(engine == null
          ? "DELETE FROM guild_channels WHERE guild_id=?"
          : "DELETE FROM guild_channels WHERE guild_id=? AND engine=?")) {
        p.setLong(1, guild);
        if (engine != null) p.setString(2, engine);
        p.executeUpdate();
      }
      return null;
    });
  }

  /** default の投稿先チャンネル。サーバーに default の設定がなければ null。 */
  public Long channelOf(long guild) {
    return routeOf(guild, null);
  }

  /** engine 個別の投稿先チャンネル。なければサーバーの default を使う。 */
  public Long routeOf(long guild, String engine) {
    return tx(c -> {
      try (var p = c.prepareStatement("SELECT channel_id FROM guild_channels WHERE guild_id=? AND engine IN (?, ?) ORDER BY CASE WHEN engine=? THEN 0 ELSE 1 END LIMIT 1")) {
        p.setLong(1, guild);
        p.setString(2, engine == null ? DEFAULT_ENGINE : engine);
        p.setString(3, DEFAULT_ENGINE);
        p.setString(4, engine == null ? DEFAULT_ENGINE : engine);
        try (var r = p.executeQuery()) { return r.next() ? r.getLong(1) : null; }
      }
    });
  }

  /** 指定した engine ごとの投稿先チャンネル。投稿先のない engine は含まれない。 */
  public Map<String, Long> routesOf(long guild, Collection<String> engines) {
    return txRetryingBusy("routesOf", c -> {
      var saved = new HashMap<String, Long>();
      try (var p = c.prepareStatement("SELECT engine, channel_id FROM guild_channels WHERE guild_id=?")) {
        p.setLong(1, guild);
        try (var r = p.executeQuery()) {
          while (r.next()) saved.put(r.getString(1), r.getLong(2));
        }
      }
      var routes = new HashMap<String, Long>();
      for (String engine : engines) {
        Long channel = saved.get(engine);
        if (channel == null) channel = saved.get(DEFAULT_ENGINE);
        if (channel != null) routes.put(engine, channel);
      }
      return routes;
    });
  }

  public boolean hasRoutes(long guild) {
    return tx(c -> {
      try (var p = c.prepareStatement("SELECT 1 FROM guild_channels WHERE guild_id=? LIMIT 1")) {
        p.setLong(1, guild);
        try (var r = p.executeQuery()) { return r.next(); }
      }
    });
  }
}
