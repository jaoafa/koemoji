package koemoji;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import koemoji.asr.AsrEngine;
import koemoji.asr.Worker;
import koemoji.queue.Db;
import org.junit.jupiter.api.Test;

class ShutdownHookTest {
  @Test void theWorkerHookReleasesTheJobBeingProcessed() throws Exception {
    var dir = TestDirs.create("cwhook");
    var c = Config.of(Map.of("AUDIO_DIR", dir.resolve("audio").toString(), "QUEUE_DB", dir.resolve("q.db").toString(),
        "WORKER_ENGINES", "hook", "ASR_ENGINES", "hook")::get);
    var db = new Db(c);
    var audio = dir.resolve("u1.pcm");
    var samples = new byte[3200];
    java.util.Arrays.fill(samples, (byte) 0x40);
    java.nio.file.Files.write(audio, samples);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var worker = Worker.start(c, db, (name, config) -> new AsrEngine() {
      @Override public Capabilities capabilities() { return new Capabilities("hook", false); }
      @Override public Result recognize(String utteranceId, float[] pcm, boolean isFinal) {
        started.countDown();
        try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return new Result("done", 0, 0);
      }
      @Override public void close() {}
    });
    try {
      db.enqueue("u1", 1, true, audio.toString(), samples.length, "hook");
      assertTrue(started.await(10, TimeUnit.SECONDS));
      var hooks = new ArrayList<Thread>();
      Main.addShutdownHooks(db, null, worker, hooks::add);

      for (Thread hook : hooks) { hook.start(); hook.join(); }

      assertEquals(Map.of("hook|queued", 1L), db.counts());
    } finally {
      release.countDown();
      Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("asr-hook")).forEach(Thread::interrupt);
    }
  }
}
