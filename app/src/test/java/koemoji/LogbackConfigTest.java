package koemoji;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import org.junit.jupiter.api.Test;

class LogbackConfigTest {
  /** グローバルの context は他のテストが変えうるので、新しい context に logback.xml を読み込んで確かめる。 */
  private static LoggerContext load() throws Exception {
    var ctx = new LoggerContext();
    var cfg = new JoranConfigurator();
    cfg.setContext(ctx);
    cfg.doConfigure(LogbackConfigTest.class.getResource("/logback.xml"));
    return ctx;
  }

  @Test
  void dave_decrypt_failure_loggers_are_error_only() throws Exception {
    var ctx = load();
    try {
      assertEquals(Level.ERROR, ctx.getLogger("club.minnced.discord.jdave.DaveDecryptor").getEffectiveLevel());
      assertEquals(Level.ERROR, ctx.getLogger("net.dv8tion.jda.internal.audio.AudioPacket").getEffectiveLevel());
      assertEquals(Level.INFO, ctx.getLogger("koemoji.Ops").getEffectiveLevel());
      assertEquals(Level.INFO, ctx.getLogger("club.minnced.discord.jdave.Other").getEffectiveLevel());
    } finally {
      ctx.stop();
    }
  }

  @Test
  void dave_decrypt_warnings_are_counted_per_source() throws Exception {
    var ctx = load();
    try {
      long decryptor = DaveDecryptFailures.count("dave_decryptor");
      long packet = DaveDecryptFailures.count("audio_packet");
      var decryptorLog = ctx.getLogger("club.minnced.discord.jdave.DaveDecryptor");
      var packetLog = ctx.getLogger("net.dv8tion.jda.internal.audio.AudioPacket");
      decryptorLog.warn("Decrypt failed with error code {}", 3);
      packetLog.warn("Failed to decrypt audio packet for user {}", 42L);
      packetLog.warn("Failed to decrypt audio packet for user {}", 43L);
      assertEquals(decryptor + 1, DaveDecryptFailures.count("dave_decryptor"));
      assertEquals(packet + 2, DaveDecryptFailures.count("audio_packet"));

      decryptorLog.info("Updating key ratchet");
      decryptorLog.isWarnEnabled();
      ctx.getLogger("koemoji.Ops").warn("queue stalled");
      assertEquals(decryptor + 1, DaveDecryptFailures.count("dave_decryptor"));
      assertEquals(packet + 2, DaveDecryptFailures.count("audio_packet"));
    } finally {
      ctx.stop();
    }
  }
}
