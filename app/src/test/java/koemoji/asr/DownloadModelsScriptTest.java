package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** scripts/download-models.sh を、ローカルの HTTP サーバーを取得元にして実行する。surefire の作業ディレクトリはリポジトリのルート。 */
class DownloadModelsScriptTest {
  private static final Path SCRIPT = Path.of("scripts/download-models.sh").toAbsolutePath();
  private static final Path REAL_TABLE = Path.of("app/src/main/resources/models.tsv");
  private static final byte[] GOOD_ARCHIVE = archiveBytes("top/", null, "top/tokens.txt", "abc");
  private static final byte[] OTHER_ARCHIVE = archiveBytes("top/", null, "top/tokens.txt", "xyz");
  private static final byte[] GOOD_VAD = "vad-model".getBytes(StandardCharsets.UTF_8);
  private static final byte[] OTHER_VAD = "tampered".getBytes(StandardCharsets.UTF_8);

  private static byte[] archiveBytes(String... namesAndContents) {
    try { return ModelsTest.archive(namesAndContents); } catch (IOException e) { throw new RuntimeException(e); }
  }

  private record Result(int exit, String stderr, Path work) {}

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  /** 実際の対応表の、ハッシュだけをテスト用の内容のものに差し替えたコピーを作る。 */
  private static Path tableFor(Path dir) throws Exception {
    var rows = Files.readAllLines(REAL_TABLE).stream().map(line -> {
      if (line.isBlank() || line.startsWith("#")) return line;
      String[] cols = line.split("\t", -1);
      try {
        cols[3] = sha256(cols[0].equals(ModelTable.VAD) ? GOOD_VAD : GOOD_ARCHIVE);
      } catch (Exception e) { throw new RuntimeException(e); }
      return String.join("\t", cols);
    }).collect(Collectors.toList());
    Path table = dir.resolve("models.tsv");
    Files.write(table, rows);
    return table;
  }

  private static Result run(byte[] vad, byte[] archive, String... engines) throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")) && onPath("curl") && onPath("sha256sum") && onPath("tar"), "sh, curl, sha256sum and tar are required");
    Path work = Files.createTempDirectory("cwm-script");
    HttpHandler handler = x -> {
      byte[] body = x.getRequestURI().getPath().endsWith(".tar.bz2") ? archive : vad;
      x.sendResponseHeaders(200, body.length);
      x.getResponseBody().write(body);
      x.close();
    };
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", handler);
    server.start();
    try {
      var command = new java.util.ArrayList<>(List.of("sh", SCRIPT.toString()));
      command.addAll(List.of(engines));
      var pb = new ProcessBuilder(command).directory(work.toFile());
      pb.environment().put("MODELS_TABLE", tableFor(work).toString());
      pb.environment().put("MODELS_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
      Path err = work.resolve("stderr.txt");
      pb.redirectError(err.toFile());
      Process p = pb.start();
      assertTrue(p.waitFor(60, TimeUnit.SECONDS), "script did not finish");
      return new Result(p.exitValue(), Files.readString(err), work);
    } finally {
      server.stop(0);
    }
  }

  private static boolean onPath(String tool) throws IOException, InterruptedException {
    return new ProcessBuilder("sh", "-c", "command -v " + tool).redirectErrorStream(true).start().waitFor() == 0;
  }

  @Test void everyEngineTheAppSupportsCanBeDownloaded() throws Exception {
    for (var e : SherpaEngine.DIRS.entrySet()) {
      Result r = run(GOOD_VAD, GOOD_ARCHIVE, e.getKey());
      assertEquals(0, r.exit(), e.getKey() + ": " + r.stderr());
      Path models = r.work().resolve("data/models");
      assertEquals("abc", Files.readString(models.resolve(e.getValue()).resolve("tokens.txt")), e.getKey());
      assertArrayEquals(GOOD_VAD, Files.readAllBytes(models.resolve("silero_vad.onnx")));
      assertFalse(Files.exists(models.resolve(e.getValue() + ".part")), e.getKey());
    }
  }

  @Test void anArchiveWithTheWrongHashFailsAndLeavesNoModel() throws Exception {
    Result r = run(GOOD_VAD, OTHER_ARCHIVE, "sensevoice");
    assertNotEquals(0, r.exit());
    assertEquals("sha256 mismatch for sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2: expected "
        + sha256(GOOD_ARCHIVE) + ", actual " + sha256(OTHER_ARCHIVE) + "\n", r.stderr());
    Path models = r.work().resolve("data/models");
    assertFalse(Files.exists(models.resolve("sensevoice")));
    assertFalse(Files.exists(models.resolve("sensevoice.part")));
  }

  @Test void aVadFileWithTheWrongHashFailsAndLeavesNothing() throws Exception {
    Result r = run(OTHER_VAD, GOOD_ARCHIVE, "sensevoice");
    assertNotEquals(0, r.exit());
    assertEquals("sha256 mismatch for silero_vad.onnx: expected " + sha256(GOOD_VAD) + ", actual " + sha256(OTHER_VAD) + "\n", r.stderr());
    Path models = r.work().resolve("data/models");
    assertFalse(Files.exists(models.resolve("silero_vad.onnx")));
    assertFalse(Files.exists(models.resolve("sensevoice")));
  }

  @Test void anUnknownEngineExitsWithCode2() throws Exception {
    Result r = run(GOOD_VAD, GOOD_ARCHIVE, "unknown-engine");
    assertEquals(2, r.exit());
    assertEquals("unknown engine: unknown-engine\n", r.stderr());
  }

  @Test void downloadsAreBoundedByTimeouts() throws Exception {
    assertTrue(Files.readString(SCRIPT).contains("--connect-timeout 30 --speed-limit 1024 --speed-time 60"));
  }
}
