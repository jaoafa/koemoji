package koemoji.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** フィクスチャの WAV を、JDA の AudioSendHandler が受け取る 20 ms ぶんの PCM(48 kHz、16 bit、ステレオ、ビッグエンディアン)に直す。 */
final class Wav {
  static final int FRAME_BYTES = 48_000 / 50 * 2 * 2;

  private Wav() {}

  /** jar に入っているフィクスチャ。 */
  static byte[] fixture() throws IOException {
    try (InputStream in = Wav.class.getResourceAsStream("/speech-ja.wav")) {
      if (in == null) throw new IOException("speech-ja.wav is not on the classpath");
      return in.readAllBytes();
    }
  }

  /** 末尾のフレームは無音で埋める。48 kHz・16 bit・ステレオの PCM 以外は、黙って受け入れず拒否する。 */
  static List<byte[]> frames(byte[] wav) {
    var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
    if (wav.length < 12 || b.getInt(0) != tag("RIFF") || b.getInt(8) != tag("WAVE")) throw new IllegalArgumentException("not a RIFF/WAVE file");
    boolean formatOk = false;
    for (int pos = 12; pos + 8 <= wav.length; ) {
      int id = b.getInt(pos), size = b.getInt(pos + 4), body = pos + 8;
      if (size < 0 || body + (long) size > wav.length) throw new IllegalArgumentException("truncated chunk");
      if (id == tag("fmt ")) {
        formatOk = size >= 16 && b.getShort(body) == 1 && b.getShort(body + 2) == 2
            && b.getInt(body + 4) == 48_000 && b.getShort(body + 14) == 16;
        if (!formatOk) throw new IllegalArgumentException("WAV must be 48 kHz, 16-bit, stereo PCM");
      } else if (id == tag("data")) {
        if (!formatOk) throw new IllegalArgumentException("data chunk before fmt chunk");
        return split(wav, body, size);
      }
      pos = body + size + (size & 1);
    }
    throw new IllegalArgumentException("no data chunk");
  }

  private static List<byte[]> split(byte[] wav, int offset, int size) {
    var out = new ArrayList<byte[]>();
    for (int at = 0; at < size; at += FRAME_BYTES) {
      byte[] frame = new byte[FRAME_BYTES];
      int n = Math.min(FRAME_BYTES, size - at);
      for (int i = 0; i + 1 < n; i += 2) {  // 1 サンプルずつ、リトルエンディアンからビッグエンディアンへ
        frame[i] = wav[offset + at + i + 1];
        frame[i + 1] = wav[offset + at + i];
      }
      out.add(frame);
    }
    return out;
  }

  private static int tag(String s) { return ByteBuffer.wrap(s.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).order(ByteOrder.LITTLE_ENDIAN).getInt(); }
}
