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
