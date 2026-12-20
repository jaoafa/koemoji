package koemoji.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DaveHandshakeTest {
  private static final long TIMEOUT_SECONDS = 60;

  /** ネイティブのクラッシュは JVM ごと落ちるので、別プロセスで実行して終了コードで検出する。 */
  @Test
  void twoSessionsCompleteHandshakeAndDecryptFrame() throws Exception {
    Process process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                DaveHandshakeProbe.class.getName())
            .redirectErrorStream(true)
            .start();
    CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> readAll(process));

    if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      process.destroyForcibly().waitFor();
      throw new AssertionError(
          "DaveHandshakeProbe did not finish within "
              + TIMEOUT_SECONDS
              + "s\n"
              + output.get(5, TimeUnit.SECONDS));
    }

    String log = output.get(5, TimeUnit.SECONDS);
    assertEquals(0, process.exitValue(), "DaveHandshakeProbe exit code\n" + log);
    assertTrue(
        log.contains(DaveHandshakeProbe.SUCCESS_MARKER),
        "DaveHandshakeProbe did not report success\n" + log);
  }

  private static String readAll(Process process) {
    try {
      return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
