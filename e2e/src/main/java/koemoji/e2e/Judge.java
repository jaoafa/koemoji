package koemoji.e2e;

import java.text.Normalizer;
import java.util.List;

/** 文字起こしが、フィクスチャの文を認識できているかの判定。判定語と閾値は PoC の実測で見直す。 */
final class Judge {
  /** フィクスチャの文「今日はとても良い天気ですので、公園へ散歩に行きます。」の部分文字列。 */
  static final List<String> KEYWORDS = List.of("今日", "天気", "公園", "散歩");
  static final int MIN_MATCHES = 3;

  private Judge() {}

  static boolean passes(String text) {
    String t = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s、。,.!?！？]", "");
    return KEYWORDS.stream().filter(t::contains).count() >= MIN_MATCHES;
  }
}
