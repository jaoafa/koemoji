package koemoji.e2e;

import java.text.Normalizer;
import java.util.List;

/** 文字起こしが、フィクスチャの文を認識できているかの判定。表記はエンジンによって違うので、判定語ごとに許す表記を並べる。 */
final class Judge {
  /** フィクスチャの文「今日はとても良い天気ですので、公園へ散歩に行きます。」の部分文字列。どのエンジンにも、1 語を誤認識できる余裕がある。 */
  static final List<List<String>> KEYWORDS = List.of(
      List.of("今日", "きょう"), List.of("とても"), List.of("天気"), List.of("公園"), List.of("散歩"));
  static final int MIN_MATCHES = 3;
  /** 途中で切れた認識結果を合格にしないため、文の後半の語を少なくとも 1 つ求める。 */
  private static final List<String> SECOND_HALF = List.of("公園", "散歩");

  private Judge() {}

  static boolean passes(String text) {
    String t = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s、。,.!?！？]", "");
    return SECOND_HALF.stream().anyMatch(t::contains) && KEYWORDS.stream().filter(forms -> forms.stream().anyMatch(t::contains)).count() >= MIN_MATCHES;
  }
}
