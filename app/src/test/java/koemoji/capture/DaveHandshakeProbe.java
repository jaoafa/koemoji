package koemoji.capture;

import club.minnced.discord.jdave.DaveCodec;
import club.minnced.discord.jdave.DaveDecryptor;
import club.minnced.discord.jdave.DaveEncryptor;
import club.minnced.discord.jdave.DaveMediaType;
import club.minnced.discord.jdave.DaveSessionImpl;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Discord ゲートウェイの役を自前で務め、2 つの DAVE セッションの間で proposals から commit、welcome、暗号化したフレームの復号までを通す。
 * ネイティブがクラッシュすると JVM ごと落ちるため、{@link DaveHandshakeTest} が別プロセスとして起動する。
 */
public final class DaveHandshakeProbe {
  static final String SUCCESS_MARKER = "DAVE_HANDSHAKE_OK";

  private static final short PROTOCOL_VERSION = 1;
  private static final long GROUP_ID = 1234567890L;
  private static final long USER_A = 111L;
  private static final long USER_B = 222L;
  private static final int SSRC = 42;
  private static final int MLS_10 = 1;
  private static final int WIRE_FORMAT_PUBLIC_MESSAGE = 1;
  private static final int SENDER_TYPE_EXTERNAL = 2;
  private static final int CONTENT_TYPE_PROPOSAL = 2;
  private static final int PROPOSAL_TYPE_ADD = 1;
  private static final int CREDENTIAL_TYPE_BASIC = 1;

  public static void main(String[] args) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair externalSender = generator.generateKeyPair();

    try (DaveSessionImpl sessionA = DaveSessionImpl.create(null);
        DaveSessionImpl sessionB = DaveSessionImpl.create(null)) {
      sessionA.initialize(PROTOCOL_VERSION, GROUP_ID, Long.toString(USER_A));
      sessionB.initialize(PROTOCOL_VERSION, GROUP_ID, Long.toString(USER_B));
      ByteBuffer marshalledSender = direct(marshalExternalSender(externalSender));
      sessionA.setExternalSender(marshalledSender.duplicate());
      sessionB.setExternalSender(marshalledSender.duplicate());

      AtomicReference<byte[]> keyPackageB = new AtomicReference<>();
      sessionB.sendMarshalledKeyPackage(buffer -> keyPackageB.set(toArray(buffer)));

      List<String> recognizedUserIds = List.of(Long.toString(USER_A), Long.toString(USER_B));
      AtomicReference<byte[]> commitWelcome = new AtomicReference<>();
      sessionA.processProposals(
          direct(proposeAdd(externalSender.getPrivate(), 0, keyPackageB.get())),
          recognizedUserIds,
          buffer -> commitWelcome.set(toArray(buffer)));
      require(commitWelcome.get() != null, "processProposals did not return a commit and welcome");

      byte[][] split = splitCommitWelcome(commitWelcome.get());
      DaveSessionImpl.CommitResult commitResult = sessionA.processCommit(direct(split[0]));
      require(
          commitResult instanceof DaveSessionImpl.CommitResult.Success,
          "processCommit was not successful: " + commitResult);
      require(
          sessionB.processWelcome(direct(split[1]), recognizedUserIds),
          "processWelcome did not join the group");

      verifyFrameRoundTrip(sessionA, sessionB);
    }
    System.out.println(SUCCESS_MARKER);
  }

  private static void verifyFrameRoundTrip(DaveSessionImpl sender, DaveSessionImpl receiver) {
    byte[] frame = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
    try (DaveEncryptor encryptor = DaveEncryptor.create(sender, USER_A);
        DaveDecryptor decryptor = DaveDecryptor.create(USER_A, receiver)) {
      encryptor.assignSsrcToCodec(DaveCodec.OPUS, SSRC);
      encryptor.prepareTransition(PROTOCOL_VERSION);
      encryptor.processTransition(PROTOCOL_VERSION);
      decryptor.prepareTransition(PROTOCOL_VERSION);

      ByteBuffer encrypted =
          ByteBuffer.allocateDirect(
              (int) encryptor.getMaxCiphertextByteSize(DaveMediaType.AUDIO, frame.length));
      DaveEncryptor.DaveEncryptorResult encryptResult =
          encryptor.encrypt(DaveMediaType.AUDIO, SSRC, direct(frame), encrypted);
      require(
          encryptResult.type() == DaveEncryptor.DaveEncryptResultType.SUCCESS,
          "encrypt failed: " + encryptResult);
      require(
          !Arrays.equals(frame, toArray(encrypted)), "encrypted frame is identical to plaintext");

      ByteBuffer decrypted =
          ByteBuffer.allocateDirect(
              (int) decryptor.getMaxPlaintextByteSize(DaveMediaType.AUDIO, encrypted.remaining()));
      DaveDecryptor.DaveDecryptResult decryptResult =
          decryptor.decrypt(DaveMediaType.AUDIO, encrypted.duplicate(), decrypted);
      require(
          decryptResult.type() == DaveDecryptor.DaveDecryptResultType.SUCCESS,
          "decrypt failed: " + decryptResult);
      require(Arrays.equals(frame, toArray(decrypted)), "decrypted frame differs from plaintext");
    }
  }

  /** ExternalSender { SignaturePublicKey signature_key; Credential credential; } */
  private static byte[] marshalExternalSender(KeyPair keyPair) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeVector(out, uncompressedPoint((ECPublicKey) keyPair.getPublic()));
    writeUint(out, CREDENTIAL_TYPE_BASIC, 2);
    writeVector(out, new byte[] {0x00, 0x01, 0x01, 0x00});
    return out.toByteArray();
  }

  /** opcode 27 の payload。revoke ではない印の 1 バイトの後に、MLSMessage の配列が続く。 */
  private static byte[] proposeAdd(PrivateKey signer, long epoch, byte[] keyPackage)
      throws Exception {
    ByteArrayOutputStream proposal = new ByteArrayOutputStream();
    writeUint(proposal, PROPOSAL_TYPE_ADD, 2);
    proposal.writeBytes(keyPackage);

    ByteArrayOutputStream content = new ByteArrayOutputStream();
    writeVector(content, bigEndian(GROUP_ID));
    writeUint(content, epoch, 8);
    writeUint(content, SENDER_TYPE_EXTERNAL, 1);
    writeUint(content, 0, 4);
    writeVector(content, new byte[0]);
    writeUint(content, CONTENT_TYPE_PROPOSAL, 1);
    content.writeBytes(proposal.toByteArray());

    ByteArrayOutputStream tbs = new ByteArrayOutputStream();
    writeUint(tbs, MLS_10, 2);
    writeUint(tbs, WIRE_FORMAT_PUBLIC_MESSAGE, 2);
    tbs.writeBytes(content.toByteArray());

    ByteArrayOutputStream signContent = new ByteArrayOutputStream();
    writeVector(
        signContent, "MLS 1.0 FramedContentTBS".getBytes(StandardCharsets.US_ASCII));
    writeVector(signContent, tbs.toByteArray());
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initSign(signer);
    signature.update(signContent.toByteArray());

    ByteArrayOutputStream message = new ByteArrayOutputStream();
    writeUint(message, MLS_10, 2);
    writeUint(message, WIRE_FORMAT_PUBLIC_MESSAGE, 2);
    message.writeBytes(content.toByteArray());
    writeVector(message, signature.sign());

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeUint(out, 0, 1);
    writeVector(out, message.toByteArray());
    return out.toByteArray();
  }

  /**
   * libdave は commit(MLSMessage) と welcome(Welcome) を連結して返す。
   * welcome は cipher suite(2 バイト) と 2 つのベクターで終わりまで過不足なく読める位置から始まる。
   */
  private static byte[][] splitCommitWelcome(byte[] commitWelcome) {
    for (int start = 1; start < commitWelcome.length - 2; start++) {
      boolean cipherSuiteP256 = commitWelcome[start] == 0 && commitWelcome[start + 1] == 2;
      if (cipherSuiteP256 && consumesExactly(commitWelcome, start + 2)) {
        return new byte[][] {
          Arrays.copyOfRange(commitWelcome, 0, start),
          Arrays.copyOfRange(commitWelcome, start, commitWelcome.length)
        };
      }
    }
    throw new IllegalStateException("welcome not found in " + commitWelcome.length + " bytes");
  }

  private static boolean consumesExactly(byte[] bytes, int offset) {
    for (int vectors = 0; vectors < 2; vectors++) {
      if (offset >= bytes.length) {
        return false;
      }
      int prefix = (bytes[offset] & 0xC0) >> 6;
      int headerLength = 1 << prefix;
      if (prefix == 3 || offset + headerLength > bytes.length) {
        return false;
      }
      long length = bytes[offset] & 0x3F;
      for (int i = 1; i < headerLength; i++) {
        length = (length << 8) | (bytes[offset + i] & 0xFF);
      }
      offset += headerLength;
      if (length > bytes.length - offset) {
        return false;
      }
      offset += (int) length;
    }
    return offset == bytes.length;
  }

  private static byte[] uncompressedPoint(ECPublicKey key) {
    byte[] point = new byte[65];
    point[0] = 4;
    System.arraycopy(fixedLength(key.getW().getAffineX(), 32), 0, point, 1, 32);
    System.arraycopy(fixedLength(key.getW().getAffineY(), 32), 0, point, 33, 32);
    return point;
  }

  private static byte[] fixedLength(BigInteger value, int length) {
    byte[] raw = value.toByteArray();
    byte[] fixed = new byte[length];
    int copy = Math.min(raw.length, length);
    System.arraycopy(raw, raw.length - copy, fixed, length - copy, copy);
    return fixed;
  }

  private static byte[] bigEndian(long value) {
    return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  private static void writeUint(ByteArrayOutputStream out, long value, int bytes) {
    for (int i = bytes - 1; i >= 0; i--) {
      out.write((int) (value >> (i * 8)));
    }
  }

  /** MLS の可変長整数(RFC 9420 の 2 ビット接頭辞)を長さに持つベクター。 */
  private static void writeVector(ByteArrayOutputStream out, byte[] data) {
    if (data.length < 0x40) {
      writeUint(out, data.length, 1);
    } else if (data.length < 0x4000) {
      writeUint(out, 0x4000 | data.length, 2);
    } else {
      writeUint(out, 0x80000000L | data.length, 4);
    }
    out.writeBytes(data);
  }

  private static ByteBuffer direct(byte[] bytes) {
    return ByteBuffer.allocateDirect(bytes.length).put(bytes).flip();
  }

  private static byte[] toArray(ByteBuffer buffer) {
    byte[] bytes = new byte[buffer.remaining()];
    buffer.duplicate().get(bytes);
    return bytes;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }
}
