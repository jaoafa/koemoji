package koemoji;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import koemoji.queue.Db;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UpdateDrainFailureTest {
  @Test void aDrainThatCannotReadTheQueueResumesInsteadOfStayingInDraining(@TempDir java.nio.file.Path dir) throws Exception {
    var env = Map.of("AUDIO_DIR", dir.resolve("audio").toString(), "QUEUE_DB", dir.resolve("q.db").toString());
    Config config = Config.of(env::get);
    var drain = new UpdateDrain(new Db(config), null, null);
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + config.queueDb()); var st = c.createStatement()) {
      st.execute("DROP TABLE jobs");
    }

    assertTrue(drain.begin());
    var field = UpdateDrain.class.getDeclaredField("phase");
    field.setAccessible(true);
    var phase = (java.util.concurrent.atomic.AtomicReference<?>) field.get(drain);
    for (int i = 0; i < 100 && phase.get() != UpdateDrain.Phase.RUNNING; i++) Thread.sleep(50);

    assertEquals(UpdateDrain.Phase.RUNNING, phase.get());
  }
}
