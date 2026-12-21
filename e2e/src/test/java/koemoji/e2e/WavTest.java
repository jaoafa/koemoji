package koemoji.e2e;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class WavTest {
  private static byte[] wav(int rate, int bits, int channels, byte[] pcm) {
    var b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
    b.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes());
    b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) channels).putInt(rate)
        .putInt(rate * channels * bits / 8).putShort((short) (channels * bits / 8)).putShort((short) bits);
    b.put("data".getBytes()).putInt(pcm.length).put(pcm);
    return b.array();
  }

  @Test void fixtureBecomesWholeFramesCoveringItsLength() throws Exception {
    byte[] file = Wav.fixture();
    var frames = Wav.frames(file);
    long pcm = file.length - 44;
    assertTrue(frames.stream().allMatch(f -> f.length == Wav.FRAME_BYTES));
    assertTrue(frames.size() * (long) Wav.FRAME_BYTES >= pcm);
    assertTrue(frames.size() * (long) Wav.FRAME_BYTES - pcm < Wav.FRAME_BYTES);
    assertTrue(frames.size() >= 200 && frames.size() <= 350, "about 4 to 7 seconds: " + frames.size());
  }

  @Test void samplesAreSwappedToBigEndianAndTheLastFrameIsPaddedWithSilence() {
    var frames = Wav.frames(wav(48_000, 16, 2, new byte[] {1, 2, 3, 4}));
    assertEquals(1, frames.size());
    assertEquals(2, frames.get(0)[0]);
    assertEquals(1, frames.get(0)[1]);
    assertEquals(4, frames.get(0)[2]);
    assertEquals(3, frames.get(0)[3]);
    assertArrayEquals(new byte[Wav.FRAME_BYTES - 4], java.util.Arrays.copyOfRange(frames.get(0), 4, Wav.FRAME_BYTES));
  }

  @Test void otherFormatsAreRejected() {
    byte[] pcm = new byte[8];
    assertThrows(IllegalArgumentException.class, () -> Wav.frames(wav(16_000, 16, 2, pcm)));
    assertThrows(IllegalArgumentException.class, () -> Wav.frames(wav(48_000, 8, 2, pcm)));
    assertThrows(IllegalArgumentException.class, () -> Wav.frames(wav(48_000, 16, 1, pcm)));
    assertThrows(IllegalArgumentException.class, () -> Wav.frames(new byte[] {1, 2, 3}));
  }
}
