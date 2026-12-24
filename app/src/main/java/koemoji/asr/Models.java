package koemoji.asr;

import koemoji.Config;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 起動時に、足りないモデルを MODELS_DIR へダウンロードする。このディレクトリがそのままキャッシュになる。 */
public final class Models {
  private static final Logger log = LoggerFactory.getLogger(Models.class);
  private static final String BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/";
  /** 読み取りのタイムアウトは 1 回の読み取りごとに効くので、データが流れている間は大きなアーカイブでも切れない。 */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
  static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

  /** 取得元とタイムアウトと、ハッシュを固定した対応表。テストが差し替える。 */
  record Source(String base, Duration connect, Duration read, Map<String, ModelTable.Entry> table) {}

  private static final Source DEFAULT = new Source(BASE, CONNECT_TIMEOUT, READ_TIMEOUT, ModelTable.ALL);

  private static final String MARKER = ".sha256";

  /** 版の記録を始めた時点の対応表のハッシュ。記録がないキャッシュはこの版なので、足さない。 */
  private static final Set<String> UNRECORDED = Set.of(
      "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e",
      "dc03758608c0280e2cbcaac4597467ffcf846ae0b06436f1706738a11da86f5d",
      "e0981d0d5d7b446d41010831b59091ebf57d2aa7b79980f67ca37af460b5842d",
      "393f8a14e2f5fb96746aaab342997a40641001fbd5bf9592a080a8329178ee96",
      "486a46afbb7ba798507190ffe02fea2dd726049af212e774537efac6afb210a6",
      "b11acbbcd660b44a8e0df33724feb5aaa709cf65668f2823d59f656312544f22",
      "4b0a800ef29f4f4c8667339bf6f60d5bfdc2852ddc9dc5741aea65b6f8d1306b",
      "7346b00ffe42396fff5c96d11892f0d4d72ac11418d47c5a8ada2b0f6ac8d27b",
      "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6");

  private Models() {}

  public static void ensure(Config c) {
    ensureCapture(c);
    ensureWorkers(c);
  }

  public static void ensureCapture(Config c) {
    ensureCapture(c, DEFAULT);
  }

  public static void ensureWorkers(Config c) {
    ensureWorkers(c, DEFAULT);
  }

  static void ensureCapture(Config c, Source src) {
    try {
      Files.createDirectories(c.modelsDir());
      if (c.capture()) fetchFile(c.vadModel(), src);
    } catch (IOException e) {
      throw new IllegalStateException("model download failed: " + e.getMessage(), e);
    }
  }

  static void ensureWorkers(Config c, Source src) {
    try {
      Files.createDirectories(c.modelsDir());
      if (c.worker()) for (String engine : new TreeSet<>(c.workerEngines())) fetchArchive(c, engine, src);
    } catch (IOException e) {
      throw new IllegalStateException("model download failed: " + e.getMessage(), e);
    }
  }

  private static void fetchFile(Path target, Source src) throws IOException {
    ModelTable.Entry pinned = src.table().get(ModelTable.VAD);
    String name = target.getFileName().toString();
    boolean known = pinned != null && pinned.archive().equals(name);
    Path marker = target.resolveSibling(name + ".sha256");
    if (Files.exists(target) && (!known || cached(marker, pinned))) return;  // 表にない名前のファイルは、利用者が用意したものとして使う
    if (!known) throw new IOException("unknown model file " + name + ": no pinned sha256");
    log.info("downloading {}", name);
    Files.createDirectories(target.toAbsolutePath().getParent());
    Path tmp = partPath(target.toAbsolutePath().getParent(), name);
    try {
      download(src, name, pinned.sha256(), in -> Files.copy(in, tmp));
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
      Files.writeString(marker, pinned.sha256());
    } catch (IOException | RuntimeException ex) {
      try { Files.deleteIfExists(tmp); } catch (IOException cleanup) { ex.addSuppressed(cleanup); }
      throw ex;
    }
  }

  private static void fetchArchive(Config c, String engine, Source src) throws IOException {
    ModelTable.Entry pinned = src.table().get(engine);
    if (pinned == null) return;  // クラウドのエンジンにダウンロードするモデルはない
    Path target = c.modelsDir().resolve(pinned.dir());
    Path marker = target.resolve(MARKER);
    if (Files.isDirectory(target) && cached(marker, pinned)) return;
    log.info("downloading model {} ({})", engine, pinned.archive());
    // 展開先の隣で展開し、検証が済んでから名前を変える。ダウンロードが中断しても、検証に失敗しても、中途半端なキャッシュが残らない。
    Path tmp = partPath(c.modelsDir(), pinned.dir());
    try {
      download(src, pinned.archive() + ".tar.bz2", pinned.sha256(), in -> extract(in, tmp));
      Files.writeString(tmp.resolve(MARKER), pinned.sha256());
      if (Files.isDirectory(target) && !cached(marker, pinned)) discard(c.modelsDir(), pinned.dir(), target);
      try {
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException ex) {
        if (!Files.isDirectory(target)) throw ex;
        deleteTree(tmp);  // MODELS_DIR を共有する別のプロセスが先に確定した
      }
    } catch (IOException | RuntimeException ex) {
      try { deleteTree(tmp); } catch (IOException cleanup) { ex.addSuppressed(cleanup); }
      throw ex;
    }
  }

  /** 取得済みのキャッシュが対応表の版かを返す。記録のないキャッシュが記録開始時の版なら、記録を書いて true を返す。 */
  private static boolean cached(Path marker, ModelTable.Entry pinned) throws IOException {
    try {
      if (Files.exists(marker)) return Files.readString(marker).strip().equals(pinned.sha256());
      if (!UNRECORDED.contains(pinned.sha256())) return false;
      try {
        Files.writeString(marker, pinned.sha256());
      } catch (NoSuchFileException e) {
        throw e;
      } catch (IOException e) {  // 読み取り専用のキャッシュは、記録なしのまま使う
        log.warn("cannot record the model version at {}", marker, e);
      }
      return true;
    } catch (NoSuchFileException e) {
      return false;  // 別のプロセスが、古いキャッシュを退避している
    }
  }

  /** 別のプロセスが同じ場所へ確定し直すので、その場では消さずに、名前を変えてから消す。 */
  private static void discard(Path parent, String name, Path target) throws IOException {
    Path old = partPath(parent, name);
    try {
      Files.move(target, old, StandardCopyOption.ATOMIC_MOVE);
    } catch (NoSuchFileException e) {
      return;
    }
    deleteTree(old);
  }

  /** 並行する取得が書き込み合わないよう一意の名前にする。強制終了で残った 1 日以上前の作業用は、ここで消す。 */
  private static Path partPath(Path parent, String name) throws IOException {
    long cutoff = System.currentTimeMillis() - Duration.ofDays(1).toMillis();
    try (DirectoryStream<Path> stale = Files.newDirectoryStream(parent, name + ".part*")) {
      for (Path p : stale) {
        try {
          if (Files.getLastModifiedTime(p).toMillis() < cutoff) deleteTree(p);
        } catch (NoSuchFileException e) {
          // 別のプロセスが先に片付けた
        }
      }
    }
    return parent.resolve(name + ".part-" + UUID.randomUUID());  // createTempDirectory は 0700 で作るので使わない
  }

  private interface Sink { void accept(InputStream in) throws IOException; }

  /** name を取得して sink へ渡し、全体の SHA-256 が expected と一致しなければ失敗する。タイムアウトと途中切断も IOException になる。 */
  private static void download(Source src, String name, String expected, Sink sink) throws IOException {
    String url = src.base() + name;
    HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
    conn.setConnectTimeout((int) src.connect().toMillis());
    conn.setReadTimeout((int) src.read().toMillis());
    try {
      int status = conn.getResponseCode();
      if (status != HttpURLConnection.HTTP_OK) throw new IOException("unexpected HTTP status " + status + " for " + url);
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      try (var in = new DigestInputStream(conn.getInputStream(), sha256)) {
        // sink が閉じても、末尾まで読んでハッシュを確定させたいので、close を無効にした InputStream を渡す。
        sink.accept(new FilterInputStream(in) { @Override public void close() {} });
        in.transferTo(OutputStream.nullOutputStream());
      }
      String actual = HexFormat.of().formatHex(sha256.digest());
      if (!actual.equals(expected)) throw new IOException("sha256 mismatch for " + name + ": expected " + expected + ", actual " + actual);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    } finally {
      conn.disconnect();
    }
  }

  /** .tar.bz2 を dest へ展開する。アーカイブ直下の唯一のディレクトリは取り除く。 */
  static void extract(InputStream tarBz2, Path dest) throws IOException {
    Path root = dest.toAbsolutePath().normalize();  // 後段のパストラバーサル検査に、正規化したルートが必要
    try (var in = new TarArchiveInputStream(new BZip2CompressorInputStream(new java.io.BufferedInputStream(tarBz2)))) {
      for (TarArchiveEntry e; (e = in.getNextEntry()) != null; ) {
        Path rel = Path.of(e.getName());
        if (rel.getNameCount() < 2) continue;
        Path out = root.resolve(rel.subpath(1, rel.getNameCount())).normalize();
        if (!out.startsWith(root)) throw new IOException("unsafe path in archive: " + e.getName());
        if (e.isDirectory()) Files.createDirectories(out);
        else if (e.isFile()) { Files.createDirectories(out.getParent()); Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING); }
      }
    }
  }

  private static void deleteTree(Path p) throws IOException {
    if (!Files.exists(p)) return;
    try (var w = Files.walk(p)) { for (Path f : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(f); }
  }
}
