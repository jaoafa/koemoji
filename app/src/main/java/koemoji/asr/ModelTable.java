package koemoji.asr;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * エンジン名、展開先のディレクトリ名、アーカイブ名、アーカイブの SHA-256 の対応表 (models.tsv)。
 * scripts/download-models.sh も同じファイルを読む。SherpaEngine の初期化中に読まれるので、SherpaEngine を参照しない。
 */
final class ModelTable {
  /** dir は MODELS_DIR 以下の名前、archive は .tar.bz2 の前の名前、sha256 はそのファイルのハッシュ。VAD 行 (name = vad) だけは単一ファイルで、dir と archive がファイル名。 */
  record Entry(String dir, String archive, String sha256) {}

  static final String VAD = "vad";
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  static final Map<String, Entry> ALL = load();

  private ModelTable() {}

  private static Map<String, Entry> load() {
    try (InputStream in = ModelTable.class.getResourceAsStream("/models.tsv")) {
      if (in == null) throw new IllegalStateException("models.tsv is missing from the classpath");
      return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Map<String, Entry> parse(String text) {
    var table = new LinkedHashMap<String, Entry>();
    String[] lines = text.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      if (line.isBlank() || line.startsWith("#")) continue;
      String[] cols = line.split("\t", -1);
      if (cols.length != 4) throw bad(i, "expected 4 tab-separated columns but found " + cols.length);
      if (!SHA256.matcher(cols[3]).matches()) throw bad(i, "sha256 must be 64 lowercase hex digits: " + cols[3]);
      if (table.put(cols[0], new Entry(cols[1], cols[2], cols[3])) != null) throw bad(i, "duplicate name: " + cols[0]);
    }
    return Collections.unmodifiableMap(table);
  }

  private static IllegalStateException bad(int index, String reason) {
    return new IllegalStateException("models.tsv line " + (index + 1) + ": " + reason);
  }
}
