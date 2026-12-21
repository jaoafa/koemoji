package koemoji;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Marker;

/**
 * DAVE の復号失敗の WARN を数える。logback.xml がこの 2 つのロガーを ERROR にして出力を抑えているので、ロガーのレベル判定より前に呼ばれる TurboFilter で数え、出力は変えない(常に NEUTRAL を返す)。
 */
public final class DaveDecryptFailures extends TurboFilter {
  public static final String DAVE_DECRYPTOR = "dave_decryptor";
  public static final String AUDIO_PACKET = "audio_packet";

  private static final Map<String, String> SOURCE_BY_LOGGER = Map.of(
      "club.minnced.discord.jdave.DaveDecryptor", DAVE_DECRYPTOR,
      "net.dv8tion.jda.internal.audio.AudioPacket", AUDIO_PACKET);
  private static final Map<String, LongAdder> COUNTS = Map.of(DAVE_DECRYPTOR, new LongAdder(), AUDIO_PACKET, new LongAdder());

  public static long count(String source) { return COUNTS.get(source).sum(); }

  @Override
  public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
    // format が null なのは isWarnEnabled() などのレベル判定の呼び出しで、実際のログ出力ではない
    if (format != null && level == Level.WARN) {
      String source = SOURCE_BY_LOGGER.get(logger.getName());
      if (source != null) COUNTS.get(source).increment();
    }
    return FilterReply.NEUTRAL;
  }
}
