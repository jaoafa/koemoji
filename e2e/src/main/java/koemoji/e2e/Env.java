package koemoji.e2e;

import java.util.function.Function;

/** 環境変数の読み取り。欠けていればキー名だけを示し、値(トークンなど)はエラーに含めない。 */
final class Env {
  private final Function<String, String> source;

  Env(Function<String, String> source) { this.source = source; }

  static Env system() { return new Env(System::getenv); }

  String get(String key) {
    String v = source.apply(key);
    if (v == null || v.isBlank()) throw new IllegalStateException(key + " is required");
    return v.trim();
  }

  /** E2E_ENGINE_CHANNELS("sensevoice:123,reazon-ja:456")を、エンジン名から投稿先チャンネルの ID への対応にする。値はエラーに含めない。 */
  java.util.Map<String, Long> engineChannels() {
    var out = new java.util.LinkedHashMap<String, Long>();
    for (String entry : get("E2E_ENGINE_CHANNELS").split(",")) {
      int colon = entry.indexOf(':');
      String engine = colon < 0 ? "" : entry.substring(0, colon).trim();
      if (engine.isEmpty()) throw new IllegalStateException("E2E_ENGINE_CHANNELS entries must be engine:channelId");
      try { out.put(engine, Long.parseLong(entry.substring(colon + 1).trim())); }
      catch (NumberFormatException e) { throw new IllegalStateException("E2E_ENGINE_CHANNELS channel must be an integer"); }
    }
    return out;
  }

  /** 未設定または空なら empty。 */
  java.util.OptionalLong optionalLong(String key) {
    String v = source.apply(key);
    return v == null || v.isBlank() ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(getLong(key));
  }

  long getLong(String key) {
    try { return Long.parseLong(get(key)); }
    catch (NumberFormatException e) { throw new IllegalStateException(key + " must be an integer"); }
  }
}
