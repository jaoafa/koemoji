package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import koemoji.Config;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.junit.jupiter.api.Test;

class ModelsTest {
  static byte[] archive(String... namesAndContents) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var tar = new TarArchiveOutputStream(new BZip2CompressorOutputStream(bytes))) {
      for (int i = 0; i < namesAndContents.length; i += 2) {
        String name = namesAndContents[i];
        var e = new TarArchiveEntry(name);
        byte[] data = namesAndContents[i + 1] == null ? new byte[0] : namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8);
        if (namesAndContents[i + 1] != null) e.setSize(data.length);
        tar.putArchiveEntry(e);
        tar.write(data);
        tar.closeArchiveEntry();
      }
    }
    return bytes.toByteArray();
  }

  @Test void extractDropsTheTopLevelDirectory() throws Exception {
    Path dest = koemoji.TestDirs.create("cwm").resolve("model");
    Models.extract(new ByteArrayInputStream(archive("top/", null, "top/tokens.txt", "abc", "top/sub/a.onnx", "x")), dest);
    assertEquals("abc", Files.readString(dest.resolve("tokens.txt")));
    assertTrue(Files.exists(dest.resolve("sub/a.onnx")));
    try (var ls = Files.list(dest)) {
      assertEquals(2, ls.count(), "no stray copy of the top-level directory");
    }
  }

  @Test void extractRejectsPathsEscapingTheDestination() throws Exception {
    Path dest = koemoji.TestDirs.create("cwm").resolve("model");
    assertThrows(IOException.class, () -> Models.extract(new ByteArrayInputStream(archive("top/../../evil.txt", "x")), dest));
    assertFalse(Files.exists(dest.getParent().resolve("evil.txt")));
  }

  @Test void existingModelsAreNotDownloadedAgain() throws Exception {
    Path dir = koemoji.TestDirs.create("cwm");
    Files.createDirectories(dir.resolve("sensevoice"));
    Files.writeString(dir.resolve("silero_vad.onnx"), "stub");
    var env = Map.of("MODELS_DIR", dir.toString(), "VAD_MODEL", dir.resolve("silero_vad.onnx").toString(), "ASR_ENGINES", "sensevoice");
    assertDoesNotThrow(() -> Models.ensure(Config.of(env::get)));
    assertEquals("stub", Files.readString(dir.resolve("silero_vad.onnx")));
  }

  @Test void aReadOnlyCacheWithoutAVersionRecordIsStillUsed() throws Exception {
    Path dir = koemoji.TestDirs.create("cwm");
    Files.createDirectories(dir.resolve("sensevoice"));
    Files.writeString(dir.resolve("silero_vad.onnx"), "stub");
    var env = Map.of("MODELS_DIR", dir.toString(), "VAD_MODEL", dir.resolve("silero_vad.onnx").toString(), "ASR_ENGINES", "sensevoice");
    Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
    try {
      assertDoesNotThrow(() -> Models.ensure(Config.of(env::get)));
    } finally {
      Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test void workerOnlyModeSkipsTheVadModel() throws Exception {
    Path dir = koemoji.TestDirs.create("cwm");
    Files.createDirectories(dir.resolve("sensevoice"));
    var env = Map.of("MODE", "worker", "MODELS_DIR", dir.toString(), "VAD_MODEL", dir.resolve("silero_vad.onnx").toString());
    Models.ensure(Config.of(env::get));
    assertFalse(Files.exists(dir.resolve("silero_vad.onnx")));
  }

  @Test void extractAcceptsADestinationThatIsNotNormalized() throws Exception {
    Path base = koemoji.TestDirs.create("cwm");
    Path dest = base.resolve("x/../model");  // MODELS_DIR=./models のような相対表記
    Models.extract(new ByteArrayInputStream(archive("top/", null, "top/tokens.txt", "abc")), dest);
    assertEquals("abc", Files.readString(base.resolve("model/tokens.txt")));
  }

  // 以下は、ローカルの HTTP サーバーを取得元にして、タイムアウトとハッシュ検証を確かめる。

  private static final byte[] GOOD_ARCHIVE = archiveBytes("top/", null, "top/tokens.txt", "abc");
  private static final byte[] OTHER_ARCHIVE = archiveBytes("top/", null, "top/tokens.txt", "xyz");
  private static final byte[] VAD_BYTES = "vad-model".getBytes(StandardCharsets.UTF_8);

  private static byte[] archiveBytes(String... namesAndContents) {
    try { return archive(namesAndContents); } catch (IOException e) { throw new RuntimeException(e); }
  }

  private static String sha256(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static Map<String, ModelTable.Entry> table() throws Exception {
    return Map.of(
        "sensevoice", new ModelTable.Entry("sensevoice", "sv-archive", sha256(GOOD_ARCHIVE)),
        ModelTable.VAD, new ModelTable.Entry("silero_vad.onnx", "silero_vad.onnx", sha256(VAD_BYTES)));
  }

  private static void respond(HttpExchange x, byte[] body, long declaredLength) throws IOException {
    x.sendResponseHeaders(200, declaredLength);
    x.getResponseBody().write(body);
    x.close();
  }

  private interface Check { void run(Models.Source src, Config config, Path dir) throws Exception; }

  /** handler が応答を決めるローカルのサーバーを立てて、それを取得元にした Source で check を実行する。 */
  private static void withServer(HttpHandler handler, Duration read, Check check) throws Exception {
    ExecutorService pool = Executors.newCachedThreadPool();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", handler);
    server.setExecutor(pool);
    server.start();
    try {
      Path dir = koemoji.TestDirs.create("cwm");
      var env = Map.of("MODELS_DIR", dir.toString(), "VAD_MODEL", dir.resolve("silero_vad.onnx").toString(), "ASR_ENGINES", "sensevoice");
      var src = new Models.Source("http://127.0.0.1:" + server.getAddress().getPort() + "/", Duration.ofSeconds(5), read, table());
      check.run(src, Config.of(env::get), dir);
    } finally {
      server.stop(0);
      pool.shutdownNow();
    }
  }

  private static void assertNoPartLeft(Path dir) throws IOException {
    try (var ls = Files.list(dir)) { assertTrue(ls.noneMatch(p -> p.getFileName().toString().contains(".part"))); }
  }

  private static void assertNothingLeftBehind(Path dir) throws IOException {
    try (var ls = Files.list(dir)) {
      assertEquals(java.util.List.of(), ls.map(p -> p.getFileName().toString()).sorted().toList());
    }
  }

  @Test void aMatchingArchiveIsExtractedAndCommitted() throws Exception {
    withServer(x -> respond(x, GOOD_ARCHIVE, GOOD_ARCHIVE.length), Duration.ofSeconds(5), (src, c, dir) -> {
      Models.ensureWorkers(c, src);
      assertEquals("abc", Files.readString(dir.resolve("sensevoice/tokens.txt")));
      assertNoPartLeft(dir);
    });
  }

  @Test void aCacheRecordedForAnotherVersionIsDownloadedAgain() throws Exception {
    withServer(x -> respond(x, GOOD_ARCHIVE, GOOD_ARCHIVE.length), Duration.ofSeconds(5), (src, c, dir) -> {
      Models.ensureWorkers(c, src);
      Files.writeString(dir.resolve("sensevoice/tokens.txt"), "old");
      Models.ensureWorkers(c, src);
      assertEquals("old", Files.readString(dir.resolve("sensevoice/tokens.txt")));
      Files.writeString(dir.resolve("sensevoice/.sha256"), "0".repeat(64));
      Models.ensureWorkers(c, src);
      assertEquals("abc", Files.readString(dir.resolve("sensevoice/tokens.txt")));
    });
  }

  @Test void concurrentRefetchesOfAnOutdatedCacheNeverLeaveItIncomplete() throws Exception {
    var names = new String[400];
    for (int i = 0; i < names.length; i += 2) {
      names[i] = "top/f" + i;
      names[i + 1] = "x";
    }
    byte[] body = archive(names);
    var table = Map.of("sensevoice", new ModelTable.Entry("sensevoice", "sv-archive", sha256(body)));
    withServer(x -> respond(x, body, body.length), Duration.ofSeconds(5), (src, c, dir) -> {
      var source = new Models.Source(src.base(), src.connect(), src.read(), table);
      var pool = Executors.newFixedThreadPool(4);
      try {
        for (int round = 0; round < 60; round++) {
          Files.createDirectories(dir.resolve("sensevoice"));
          Files.writeString(dir.resolve("sensevoice/.sha256"), "0".repeat(64));
          var tasks = java.util.Collections.nCopies(4, java.util.concurrent.Executors.callable(() -> Models.ensureWorkers(c, source)));
          for (var f : pool.invokeAll(tasks)) f.get();
          try (var ls = Files.list(dir.resolve("sensevoice"))) {
            assertEquals(201, ls.count(), "200 files and the marker in round " + round);
          }
          assertNoPartLeft(dir);
        }
      } finally {
        pool.shutdownNow();
      }
    });
  }

  @Test void anUnrecordedCacheOfALaterModelVersionIsDownloadedAgain() throws Exception {
    withServer(x -> respond(x, GOOD_ARCHIVE, GOOD_ARCHIVE.length), Duration.ofSeconds(5), (src, c, dir) -> {
      Files.createDirectories(dir.resolve("sensevoice"));
      Files.writeString(dir.resolve("sensevoice/tokens.txt"), "old");
      Models.ensureWorkers(c, src);
      assertEquals("abc", Files.readString(dir.resolve("sensevoice/tokens.txt")));
    });
  }

  @Test void onlyStaleWorkDirectoriesAreRemoved() throws Exception {
    withServer(x -> respond(x, GOOD_ARCHIVE, GOOD_ARCHIVE.length), Duration.ofSeconds(5), (src, c, dir) -> {
      Path stale = Files.createDirectory(dir.resolve("sensevoice.part-stale"));
      Path running = Files.createDirectory(dir.resolve("sensevoice.part-running"));
      Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(Duration.ofDays(2))));
      Models.ensureWorkers(c, src);
      assertFalse(Files.exists(stale));
      assertTrue(Files.exists(running));
    });
  }

  @Test void aMatchingVadFileIsCommitted() throws Exception {
    withServer(x -> respond(x, VAD_BYTES, VAD_BYTES.length), Duration.ofSeconds(5), (src, c, dir) -> {
      Models.ensureCapture(c, src);
      assertArrayEquals(VAD_BYTES, Files.readAllBytes(dir.resolve("silero_vad.onnx")));
      assertNoPartLeft(dir);
    });
  }

  @Test void anArchiveWithTheWrongHashIsRejectedAndLeavesNothing() throws Exception {
    withServer(x -> respond(x, OTHER_ARCHIVE, OTHER_ARCHIVE.length), Duration.ofSeconds(5), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureWorkers(c, src));
      assertEquals("model download failed: sha256 mismatch for sv-archive.tar.bz2: expected " + sha256(GOOD_ARCHIVE)
          + ", actual " + sha256(OTHER_ARCHIVE), e.getMessage());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void aVadFileWithTheWrongHashIsRejectedAndLeavesNothing() throws Exception {
    byte[] other = "tampered".getBytes(StandardCharsets.UTF_8);
    withServer(x -> respond(x, other, other.length), Duration.ofSeconds(5), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureCapture(c, src));
      assertEquals("model download failed: sha256 mismatch for silero_vad.onnx: expected " + sha256(VAD_BYTES)
          + ", actual " + sha256(other), e.getMessage());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void aTruncatedArchiveIsRejectedAndLeavesNothing() throws Exception {
    withServer(x -> respond(x, GOOD_ARCHIVE, GOOD_ARCHIVE.length + 100L), Duration.ofSeconds(5), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureWorkers(c, src));
      assertInstanceOf(IOException.class, e.getCause());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void aTruncatedVadFileIsRejectedAndLeavesNothing() throws Exception {
    withServer(x -> respond(x, VAD_BYTES, VAD_BYTES.length + 100L), Duration.ofSeconds(5), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureCapture(c, src));
      assertInstanceOf(IOException.class, e.getCause());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void aServerThatStopsRespondingTimesOut() throws Exception {
    withServer(x -> { try { Thread.sleep(10_000); } catch (InterruptedException ignored) { } }, Duration.ofSeconds(1), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureWorkers(c, src));
      assertInstanceOf(SocketTimeoutException.class, e.getCause());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void aServerThatStallsMidBodyTimesOut() throws Exception {
    withServer(x -> {
      x.sendResponseHeaders(200, VAD_BYTES.length);
      x.getResponseBody().write(VAD_BYTES, 0, 3);
      x.getResponseBody().flush();
      try { Thread.sleep(10_000); } catch (InterruptedException ignored) { }
    }, Duration.ofSeconds(1), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureCapture(c, src));
      assertInstanceOf(SocketTimeoutException.class, e.getCause());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void anHttpErrorStatusFails() throws Exception {
    withServer(x -> { x.sendResponseHeaders(404, -1); x.close(); }, Duration.ofSeconds(5), (src, c, dir) -> {
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureCapture(c, src));
      assertEquals("model download failed: unexpected HTTP status 404 for " + src.base() + "silero_vad.onnx", e.getMessage());
    });
  }

  @Test void aVadFileWithoutAPinnedHashIsNotDownloaded() throws Exception {
    withServer(x -> respond(x, VAD_BYTES, VAD_BYTES.length), Duration.ofSeconds(5), (src, c, dir) -> {
      var env = Map.of("MODELS_DIR", dir.toString(), "VAD_MODEL", dir.resolve("other.onnx").toString());
      var e = assertThrows(IllegalStateException.class, () -> Models.ensureCapture(Config.of(env::get), src));
      assertEquals("model download failed: unknown model file other.onnx: no pinned sha256", e.getMessage());
      assertNothingLeftBehind(dir);
    });
  }

  @Test void theTimeoutsAreThirtySecondsToConnectAndSixtySecondsPerRead() {
    assertEquals(Duration.ofSeconds(30), Models.CONNECT_TIMEOUT);
    assertEquals(Duration.ofSeconds(60), Models.READ_TIMEOUT);
  }
}
