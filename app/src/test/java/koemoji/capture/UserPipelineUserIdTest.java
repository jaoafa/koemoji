package koemoji.capture;

import static org.junit.jupiter.api.Assertions.*;

import koemoji.Config;
import koemoji.queue.Db;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class UserPipelineUserIdTest {
  @Test void everyPartialAndFinalJobCarriesTheSpeakersId() throws Exception {
    var tmp = Files.createTempDirectory("cwuserid");
    var queueDb = tmp.resolve("q.db");
    var env = Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", queueDb.toString(), "ASR_ENGINES", "a,b");
    var c = Config.of(env::get);
    Files.createDirectories(c.audioDir());
    var db = new Db(c);
    var clock = new AtomicLong(1_000_000);
    var p = new UserPipeline(c, db, "u", 123456789012345678L, id -> {}, new UserPipeline.VadDetector() {
      @Override public float compute(float[] samples) { return 1f; }
      @Override public void reset() {}
      @Override public void release() {}
    }, clock::get);
    for (int i = 0; i < 5 * 50; i++) {
      clock.addAndGet(20);
      p.accept(new byte[3840]);
      p.tick();
    }
    p.close();
    var rows = new ArrayList<String>();
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + queueDb); var st = conn.createStatement();
         var r = st.executeQuery("SELECT is_final || ':' || COALESCE(user_id, 'null') FROM jobs")) {
      while (r.next()) rows.add(r.getString(1));
    }
    assertTrue(rows.contains("0:123456789012345678"), "a partial job was registered");
    assertTrue(rows.contains("1:123456789012345678"), "a final job was registered");
    assertEquals(List.of(), rows.stream().filter(v -> !v.endsWith(":123456789012345678")).toList());
  }
}
