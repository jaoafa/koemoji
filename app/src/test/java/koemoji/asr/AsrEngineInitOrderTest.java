package koemoji.asr;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class AsrEngineInitOrderTest {
  /** JVM ごとにクラスの初期化順が決まるので、SherpaEngine を最初に触る状況は別プロセスで再現する。 */
  @Test void knownEnginesAreAvailableEvenWhenSherpaEngineIsTouchedFirst() throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var p = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), AsrEngineInitOrderTest.class.getName())
        .redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes());
    assertEquals(0, p.waitFor(), out);
    assertTrue(out.contains("known=" + AsrEngine.known()), out);
  }

  public static void main(String[] args) {
    System.out.println(SherpaEngine.DIRS.size() > 0 ? "known=" + AsrEngine.known() : "empty");
  }
}
