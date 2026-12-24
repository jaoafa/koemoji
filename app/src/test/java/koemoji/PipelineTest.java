package koemoji;

import koemoji.queue.Db;
import koemoji.capture.UserPipeline;
import koemoji.asr.Worker;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.file.*;
import org.junit.jupiter.api.Test;

/** Discord を使わない結合テスト。wav から UserPipeline(VAD、partial/final のジョブ化)、Worker(SenseVoice)を通して結果を確かめる。 */
class PipelineTest {
  @Test void wavBecomesPartialsAndFinal() throws Exception {
    ModelFixtures.vad();
    short[] wav = ModelFixtures.jaWav();
    Path tmp = koemoji.TestDirs.create("cw");
    var env = java.util.Map.of("AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString(),
        "ASR_ENGINES", "sensevoice", "ASR_THREADS", "2", "ASR_LANGUAGE", "", "PARTIAL_INTERVAL_MS", "500",
        "RETRY_MAX", "2", "RETRY_BACKOFF_MS", "100");
    var c = Config.of(env::get);
    var db = new Db(c);
    var worker = Worker.start(c, db);
    var utts = new java.util.ArrayList<String>();
    var p = new UserPipeline(c, db, "test", utts::add);

    var s = java.nio.ShortBuffer.wrap(wav);
    var chunk = ByteBuffer.allocate(320 * 3 * 4);  // JDA が渡す形式の、48 kHz ステレオ big-endian で 20 ms 分
    while (s.remaining() >= 320) {
      chunk.clear();
      for (int i = 0; i < 320; i++) { short v = s.get(); for (int k = 0; k < 6; k++) chunk.putShort(v); }
      p.accept(chunk.array().clone());
      p.tick();
      Thread.sleep(3);
    }
    p.close();
    assertFalse(utts.isEmpty(), "VAD found no utterance");

    var texts = new java.util.HashMap<String, String>();  // final のみ
    long deadline = System.currentTimeMillis() + 120_000;
    int finals = 0;
    while (finals < utts.size() && System.currentTimeMillis() < deadline) {
      Thread.sleep(500);
      for (var d : db.pollDone()) if (d.isFinal()) { texts.put(d.utteranceId(), d.text()); finals++; db.markApplied(java.util.List.of(d.id())); }
    }
    assertEquals(utts.size(), texts.size(), "every utterance must get a final");
    assertTrue(texts.values().stream().anyMatch(t -> !t.isBlank()), "no text recognized: " + texts);
    System.out.println("RESULT " + texts);
    worker.stopClaims();  // 同じ JVM の後続のテストで、このキューを読み続けないようにする
  }
}
