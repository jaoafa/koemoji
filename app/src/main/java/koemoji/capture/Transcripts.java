package koemoji.capture;

import koemoji.Config;
import koemoji.queue.Db;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 完了した ASR ジョブを Discord のメッセージにする。同じユーザー・エンジン・投稿先チャンネルで近接する発話は 1 つにまとめる。
 * 古いリビジョンは無視し、編集は最新の結果にまとめる。
 */
final class Transcripts {
  private static final Logger log = LoggerFactory.getLogger(Transcripts.class);
  private static final long JOIN_GRACE_MS = 1_200;
  private static final long GROUP_RETENTION_MS = 60_000;
  static final long ACTIVE_UTTERANCE_TIMEOUT_MS = 60_000;
  static final int SEND_ATTEMPTS = 7;  // 間隔の合計は約 1 分
  private static final long SEND_RETRY_MS = 1_000;

  private static final class Msg {
    Group group;
    int appliedRev;
  }

  private record GroupKey(long guildId, long userId, String engine, long channelId) {}

  private static final class Group {
    volatile Long messageId;
    /** メッセージに暫定表示を載せている発話。 */
    String shownPartialId;
    volatile boolean inflight;
    volatile long retryAt;
    volatile Runnable retry;
    int failures;
    /** 送信中か、失敗した送信のやり直しを待っている。 */
    boolean busy() { return inflight || retry != null; }
    String stableText = "";
    String activeText = "";
    double stableLogProbabilitySum;
    int stableScoredTokenCount;
    boolean stableScoreAvailable = true;
    double activeLogProbabilitySum;
    int activeScoredTokenCount;
    boolean activeScoreAvailable;
    String activeUtteranceId;
    Utt activeUtt;
    long activeUpdatedAt;
    long lastFinalAt;
    boolean deletePending;
  }

  private static final class Utt {
    final long guildId;
    final long userId;
    final long startedAtMs;
    final Map<String, Long> routes;
    final String name;
    final Map<String, Msg> msgs = new ConcurrentHashMap<>();
    /** 投稿が終わっていないエンジン。 */
    final Set<String> pending = ConcurrentHashMap.newKeySet();
    Utt(long guildId, long userId, long startedAtMs, Map<String, Long> routes, String name, Collection<String> engines) {
      this.guildId = guildId; this.userId = userId; this.startedAtMs = startedAtMs;
      this.routes = Map.copyOf(routes); this.name = name;
      pending.addAll(engines);
    }
  }

  private final Config c;
  private final Db db;
  private final LongFunction<MessageChannel> channels;
  private final Map<String, Utt> utts = new ConcurrentHashMap<>();
  private final Map<GroupKey, Group> displayGroups = new ConcurrentHashMap<>();
  /** やり直しを待つグループ。displayGroups から外れたグループの分もやり直せるよう、別に持つ。 */
  private final Set<Group> retrying = ConcurrentHashMap.newKeySet();

  private final LongSupplier clock;

  Transcripts(Config c, Db db, LongFunction<MessageChannel> channels) { this(c, db, channels, System::currentTimeMillis); }

  Transcripts(Config c, Db db, LongFunction<MessageChannel> channels, LongSupplier clock) {
    this.c = c; this.db = db; this.channels = channels; this.clock = clock;
  }

  long inflightCount() {
    return java.util.stream.Stream.concat(displayGroups.values().stream(), retrying.stream()).distinct()
        .filter(group -> group.busy() || group.deletePending).count();
  }

  /** 発話の最初のジョブを登録する前に、投稿先の設定を控える。 */
  void register(String utteranceId, long guildId, long userId, long startedAtMs, String userName) {
    var engines = new HashSet<>(c.engines());
    var routes = db.routesOf(guildId, engines);
    db.saveRoutes(utteranceId, guildId, userId, startedAtMs, userName, engines, routes);
    utts.put(utteranceId, new Utt(guildId, userId, startedAtMs, routes, userName, engines));
  }

  /** このプロセスが登録していない(再起動前の)発話を、DB から復元する。投稿が済んでいれば null。 */
  private Utt restore(String id) {
    var rows = db.routesOfUtterance(id);
    if (rows.isEmpty()) return null;
    var first = rows.get(0);
    var routes = new HashMap<String, Long>();
    for (var r : rows) if (r.channelId() != null) routes.put(r.engine(), r.channelId());
    var u = new Utt(first.guildId(), first.userId(), first.startedAtMs(), routes, first.name(),
        rows.stream().filter(r -> !r.done()).map(Db.Route::engine).toList());
    for (var r : rows) {
      if (r.done() || r.messageId() == null || r.channelId() == null) continue;
      Group group = new Group();
      group.messageId = r.messageId();
      group.shownPartialId = id;
      group.stableText = r.stableText();
      group.stableScoreAvailable = r.stableText().isEmpty();  // 再起動前の分の信頼度は残っていない
      group.activeUtteranceId = id;
      group.activeUtt = u;
      group.activeUpdatedAt = clock.getAsLong();
      Msg m = new Msg();
      m.group = group;
      u.msgs.put(r.engine(), m);
      displayGroups.putIfAbsent(new GroupKey(u.guildId, u.userId, r.engine(), r.channelId()), group);  // 再起動後の発話の表示は上書きしない
    }
    utts.put(id, u);
    return u;
  }

  /** (発話, エンジン) ごとに、完了した最新のリビジョンを反映する。 */
  void apply() {
    var done = db.pollDone();
    long now = clock.getAsLong();
    for (Group group : retrying) {
      if (group.inflight || now < group.retryAt) continue;
      retrying.remove(group);
      if (group.retry != null) group.retry.run();
    }
    displayGroups.forEach((key, group) -> {
      if (group.activeUtteranceId != null && !group.busy() && !group.deletePending
          && now - group.activeUpdatedAt > ACTIVE_UTTERANCE_TIMEOUT_MS) {
        log.warn("abandoning utterance {} stuck without a final for guild {}, engine {}, channel {}",
            group.activeUtteranceId, key.guildId(), key.engine(), key.channelId());
        abandonActive(group.activeUtt, key.engine(), group, now);
      }
    });
    displayGroups.forEach((key, group) -> {
      if (group.deletePending && !group.busy() && now >= group.retryAt) deleteGroupMessage(key, group);
    });
    displayGroups.entrySet().removeIf(e -> !e.getValue().busy() && e.getValue().activeUtteranceId == null
        && !e.getValue().deletePending && e.getValue().lastFinalAt > 0
        && now - e.getValue().lastFinalAt > GROUP_RETENTION_MS);
    if (done.isEmpty()) return;
    var groups = new LinkedHashMap<String, List<Db.Done>>();
    for (var d : done) groups.computeIfAbsent(d.utteranceId() + "|" + d.engine(), k -> new ArrayList<>()).add(d);
    var consumed = new ArrayList<Long>();
    var finalized = new LinkedHashSet<String>();
    groups.forEach((key, list) -> {
      String id = list.get(0).utteranceId(), engine = list.get(0).engine();
      Utt u = utts.get(id);
      if (u == null) u = restore(id);
      if (u == null || !u.pending.contains(engine)) { list.forEach(d -> consumed.add(d.id())); return; }
      Msg m = u.msgs.computeIfAbsent(engine, k -> new Msg());
      if (m.group != null && m.group.busy()) return;  // 行は未消化のまま残す。次の tick では最新の行だけを処理すればよい
      Long channelId = u.routes.get(engine);
      if (m.group == null && channelId != null) {
        Group candidate = displayGroups.get(new GroupKey(u.guildId, u.userId, engine, channelId));
        if (candidate != null && (candidate.busy() || candidate.deletePending
            || candidate.activeUtteranceId != null && !candidate.activeUtteranceId.equals(id))) return;
      }
      Db.Done best = list.stream().filter(Db.Done::isFinal).findFirst()
          .orElseGet(() -> list.stream().max(Comparator.comparingInt(Db.Done::revision)).get());
      if (best.isFinal()) finalized.add(id);
      if (best.revision() > m.appliedRev) {
        if (best.status().equals("failed")) {
          if (best.isFinal()) failFinal(id, u, engine, m, best.createdAt());
        } else {
          m.appliedRev = best.revision();
          show(id, u, engine, m, best);
          // final は投稿が終わるまで未消化のまま残し、途中で再起動しても投稿し直せるようにする
          if (best.isFinal() && m.group != null && m.group.busy()) return;
        }
      }
      list.forEach(d -> consumed.add(d.id()));
    });
    db.markApplied(consumed);
    finalized.forEach(this::recordAgreement);
  }

  /** 保存の失敗で、投稿の処理を止めない。 */
  private void recordAgreement(String id) {
    try {
      double threshold = c.agreementLowThreshold();
      db.recordAgreement(id, threshold).ifPresent(value -> log.info("utterance {} agreement={} low={}", id,
          String.format(Locale.ROOT, "%.3f", value), value < threshold));
    } catch (RuntimeException e) {
      log.warn("could not record agreement for utterance {}", id, e);
    }
  }

  private void settle(String id, Utt u, String engine) {
    persist(id, () -> db.finishRoute(id, engine));  // utts から外す前に保存し、復元で投稿し直さないようにする
    u.pending.remove(engine);
    if (u.pending.isEmpty()) utts.remove(id);
  }

  /** 復元用の情報の保存に失敗しても、投稿は続ける。 */
  private static void persist(String id, Runnable write) {
    try { write.run(); }
    catch (RuntimeException e) { log.warn("could not update the saved state of utterance {}", id, e); }
  }

  private void failFinal(String id, Utt u, String engine, Msg m, long completedAt) {
    Group group = m.group;
    if (group != null && id.equals(group.activeUtteranceId)) abandonActive(u, engine, group, completedAt);
    settle(id, u, engine);
  }

  /** active 発話を破棄し、表示を確定済みテキストへ戻す (確定済みテキストが無ければメッセージを削除する)。 */
  private void abandonActive(Utt u, String engine, Group group, long at) {
    clearActive(group);
    group.lastFinalAt = at;
    if (group.stableText.isEmpty()) {
      Long channelId = u.routes.get(engine);
      if (group.messageId != null) group.deletePending = true;
      else displayGroups.remove(new GroupKey(u.guildId, u.userId, engine, channelId), group);
    } else if (group.messageId != null) {
      showStable(u, engine, group);
    }
  }

  private static void clearActive(Group group) {
    group.activeText = "";
    group.activeLogProbabilitySum = 0;
    group.activeScoredTokenCount = 0;
    group.activeScoreAvailable = false;
    group.activeUtteranceId = null;
    group.activeUtt = null;
  }

  /** 投稿済みのメッセージを、確定済みテキストだけに書き直す。 */
  private void showStable(Utt u, String engine, Group group) {
    Long channelId = u.routes.get(engine);
    MessageChannel ch = channelId == null ? null : channels.apply(channelId);
    group.retry = null;
    if (ch == null) {  // 書き直せないので諦める。やり直し待ちのままにすると、後続の発話を止め続ける
      group.failures = 0;
      return;
    }
    boolean defaultFormat = c.messageFormat().equals(Config.DEFAULT_MESSAGE_FORMAT);
    String user = escapeText(defaultFormat, u.name);
    String text = escapeText(defaultFormat, group.stableText);
    boolean sharesDestination = u.routes.values().stream().filter(channelId::equals).count() > 1;
    String body = renderMessage(engine, user, text, sharesDestination, group, defaultFormat);
    group.inflight = true;
    retrying.add(group);  // 分割で displayGroups から外れたグループも、drain が待てるようにする
    Consumer<Throwable> failed = err -> {
      log.warn("cannot restore final transcript for guild {}, engine {}, channel {}", u.guildId, engine, channelId, err);
      if (isUnknownMessage(err)) group.messageId = null;
      else if (retryLater(group, () -> showStable(u, engine, group))) return;
      group.failures = 0;
      group.inflight = false;
    };
    try {
      ch.editMessageById(group.messageId, body).setAllowedMentions(List.of()).queue(
          x -> { group.failures = 0; group.inflight = false; }, failed);
    } catch (RuntimeException ex) {
      failed.accept(ex);
    }
  }

  private static boolean isUnknownMessage(Throwable err) {
    return err instanceof ErrorResponseException e && e.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE;
  }

  /** @return 試行回数が残っていて、やり直しを予約したら true */
  private boolean retryLater(Group group, Runnable action) {
    if (++group.failures >= SEND_ATTEMPTS) return false;
    group.retryAt = clock.getAsLong() + (SEND_RETRY_MS << (group.failures - 1));
    group.retry = action;
    group.inflight = false;
    retrying.add(group);
    return true;
  }

  private void deleteGroupMessage(GroupKey key, Group group) {
    if (group.messageId == null) {
      displayGroups.remove(key, group);
      group.deletePending = false;
      return;
    }
    MessageChannel ch = channels.apply(key.channelId());
    Long messageId = group.messageId;
    group.inflight = true;
    Runnable gone = () -> {
      group.messageId = null;
      group.deletePending = false;
      group.failures = 0;
      group.inflight = false;
      displayGroups.remove(key, group);
    };
    Consumer<Throwable> failed = err -> {
      log.warn("cannot retract failed transcript for guild {}, engine {}, channel {}",
          key.guildId(), key.engine(), key.channelId(), err);
      // 消せないメッセージのために、後続の発話の投稿を止め続けない
      if (isUnknownMessage(err) || ++group.failures >= SEND_ATTEMPTS) { gone.run(); return; }
      group.retryAt = clock.getAsLong() + (SEND_RETRY_MS << (group.failures - 1));
      group.inflight = false;
    };
    try {
      if (ch == null) throw new IllegalStateException("channel is not available: " + key.channelId());
      ch.deleteMessageById(messageId).queue(x -> gone.run(), failed);
    } catch (RuntimeException ex) {
      failed.accept(ex);
    }
  }

  private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{(user|text|engine)}");

  /** {user}、{text}、{engine} を 1 回の走査で埋める。値にプレースホルダが含まれていても再展開しない。 */
  String render(String engine, String user, String text, boolean sharesDestination) {
    String fmt = c.messageFormat();
    if (sharesDestination && !fmt.contains("{engine}")) fmt = "[{engine}] " + fmt;
    var m = PLACEHOLDER.matcher(fmt);
    var sb = new StringBuilder();
    while (m.find()) {
      String v = switch (m.group(1)) { case "user" -> user; case "text" -> text; default -> engine; };
      m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(v));
    }
    return m.appendTail(sb).toString();
  }

  private static String confidenceSuffix(Group group) {
    Double confidence = confidence(group);
    return confidence == null ? "" : " (" + Math.round(confidence * 100) + "%)";
  }

  private String renderMessage(String engine, String user, String text, boolean sharesDestination,
      Group group, boolean defaultFormat) {
    String body = render(engine, user, text, sharesDestination);
    String suffix = confidenceSuffix(group);
    int maxBodyLength = 2000 - suffix.length();
    if (body.length() > maxBodyLength) {
      int end = defaultFormat ? maxBodyLength - 1 : maxBodyLength;
      if (Character.isHighSurrogate(body.charAt(end - 1))) end--;
      body = body.substring(0, end) + (defaultFormat ? "`" : "");
    }
    return body + suffix;
  }

  private static Double confidence(Group group) {
    if (!group.stableScoreAvailable || !group.activeText.isEmpty() && !group.activeScoreAvailable) return null;
    int tokenCount = group.stableScoredTokenCount + group.activeScoredTokenCount;
    if (tokenCount == 0) return null;
    double logProbabilitySum = group.stableLogProbabilitySum + group.activeLogProbabilitySum;
    double score = Math.exp(logProbabilitySum / tokenCount);
    return Double.isFinite(score) ? Math.max(0, Math.min(1, score)) : null;
  }

  /** 表示名はユーザーが自由に決められるので、Markdown(装飾、マスクリンク、見出し)を無効化する。 */
  static String escapeName(String name) {
    return MarkdownSanitizer.escape(name).replaceAll("([\\[\\]()#>\\-])", "\\\\$1");
  }

  private static String escapeCodeSpan(String value) { return value.replace('`', '｀'); }

  /** 既定の書式はコードスパンで囲むのでバッククォートだけ、カスタム書式は発話内容も Markdown ごと無効化する。 */
  private static String escapeText(boolean defaultFormat, String value) {
    return defaultFormat ? escapeCodeSpan(value) : escapeName(value);
  }

  private static String normalizeForDisplay(String value) {
    String text = stripUnicodeWhitespace(value == null ? "" : value);
    text = removeJapaneseCharacterSpaces(text);
    if (containsOnlyWhitespaceOrPunctuation(text)) return "";
    if (isSingleCharacterFullStopFragment(text)) return "";
    while (text.endsWith("。")) {
      text = text.substring(0, text.length() - 1);
    }
    if (containsJapaneseCharacter(text)) {
      while (text.endsWith(".")) text = text.substring(0, text.length() - 1);
    }
    return stripUnicodeWhitespace(text);
  }

  private static String stripUnicodeWhitespace(String text) {
    int start = 0, end = text.length();
    while (start < end) {
      int codePoint = text.codePointAt(start);
      if (!isUnicodeWhitespace(codePoint)) break;
      start += Character.charCount(codePoint);
    }
    while (end > start) {
      int codePoint = text.codePointBefore(end);
      if (!isUnicodeWhitespace(codePoint)) break;
      end -= Character.charCount(codePoint);
    }
    return text.substring(start, end);
  }

  private static String removeJapaneseCharacterSpaces(String text) {
    var result = new StringBuilder(text.length());
    int index = 0;
    while (index < text.length()) {
      int codePoint = text.codePointAt(index);
      if (!isUnicodeWhitespace(codePoint)) {
        result.appendCodePoint(codePoint);
        index += Character.charCount(codePoint);
        continue;
      }
      int start = index;
      while (index < text.length()) {
        codePoint = text.codePointAt(index);
        if (!isUnicodeWhitespace(codePoint)) break;
        index += Character.charCount(codePoint);
      }
      int next = index < text.length() ? text.codePointAt(index) : -1;
      if (result.length() == 0 || !isJapaneseCharacter(result.codePointBefore(result.length()))
          || next < 0 || !isJapaneseCharacter(next)) {
        result.append(text, start, index);
      }
    }
    return result.toString();
  }

  private static boolean containsOnlyWhitespaceOrPunctuation(String text) {
    for (int index = 0; index < text.length();) {
      int codePoint = text.codePointAt(index);
      if (!isUnicodeWhitespace(codePoint) && !isPunctuation(codePoint)) return false;
      index += Character.charCount(codePoint);
    }
    return true;
  }

  private static boolean isSingleCharacterFullStopFragment(String text) {
    int end = text.length();
    boolean hasFullStop = false;
    while (end > 0) {
      int codePoint = text.codePointBefore(end);
      if (codePoint != '.' && codePoint != '。') break;
      hasFullStop = true;
      end -= Character.charCount(codePoint);
    }
    if (!hasFullStop) return false;
    String content = stripUnicodeWhitespace(text.substring(0, end));
    if (content.codePointCount(0, content.length()) != 1) return false;
    return !isPunctuation(content.codePointAt(0));
  }

  private static boolean isUnicodeWhitespace(int codePoint) {
    return (codePoint >= 0x0009 && codePoint <= 0x000D) || codePoint == 0x0020 || codePoint == 0x0085
        || Character.isSpaceChar(codePoint);
  }

  private static boolean containsJapaneseCharacter(String text) {
    for (int index = 0; index < text.length();) {
      int codePoint = text.codePointAt(index);
      if (isJapaneseCharacter(codePoint)) return true;
      index += Character.charCount(codePoint);
    }
    return false;
  }

  private static boolean isPunctuation(int codePoint) {
    return switch (Character.getType(codePoint)) {
      case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
          Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
          Character.OTHER_PUNCTUATION -> true;
      default -> false;
    };
  }

  private static boolean isJapaneseCharacter(int codePoint) {
    if (codePoint == 0x30FC) return true;
    return switch (Character.UnicodeScript.of(codePoint)) {
      case HIRAGANA, KATAKANA, HAN -> true;
      default -> false;
    };
  }

  private void show(String id, Utt u, String engine, Msg m, Db.Done d) {
    String text = normalizeForDisplay(d.text());
    Long channelId = u.routes.get(engine);
    boolean fin = d.isFinal();
    if (channelId == null) {
      log.warn("no transcript channel configured for guild {}, engine {}; dropping utterance {}", u.guildId, engine, id);
      if (fin) settle(id, u, engine);
      return;
    }
    MessageChannel ch = channels.apply(channelId);
    if (ch == null) {
      log.warn("transcript channel {} not found for guild {}, engine {}; dropping utterance {}", channelId, u.guildId, engine, id);
      if (fin) settle(id, u, engine);
      return;
    }
    if (text.isEmpty() && !fin) return;

    Group group = m.group;
    if (group == null && text.isEmpty()) {
      if (fin) settle(id, u, engine);
      return;
    }
    if (group == null) {
      var key = new GroupKey(u.guildId, u.userId, engine, channelId);
      Group candidate = displayGroups.get(key);
      long gapMs = candidate == null ? Long.MAX_VALUE : u.startedAtMs - candidate.lastFinalAt;
      if (candidate != null && (candidate.activeUtteranceId != null || candidate.lastFinalAt <= 0
          || gapMs < 0 || gapMs > JOIN_GRACE_MS)) {
        displayGroups.remove(key, candidate);
        candidate = null;
      }
      group = candidate == null ? new Group() : candidate;
      displayGroups.put(key, group);
      m.group = group;
    }

    if (!text.isEmpty() && (group.activeUtteranceId == null || !group.activeUtteranceId.equals(id))) {
      group.activeUtteranceId = id;
      group.activeText = "";
      group.activeLogProbabilitySum = 0;
      group.activeScoredTokenCount = 0;
      group.activeScoreAvailable = false;
    }
    if (!text.isEmpty()) {
      group.deletePending = false;  // 破棄後の遅れた結果が届いたら、削除失敗で残った保留を取り消して投稿を消さない
      group.activeUtt = u;
      group.activeUpdatedAt = clock.getAsLong();
      group.activeText = text;
      group.activeLogProbabilitySum = d.logProbabilitySum();
      group.activeScoredTokenCount = d.scoredTokenCount();
      group.activeScoreAvailable = d.scoredTokenCount() > 0 && Double.isFinite(d.logProbabilitySum());
    }

    boolean defaultFormat = c.messageFormat().equals(Config.DEFAULT_MESSAGE_FORMAT);
    String user = escapeText(defaultFormat, u.name);
    boolean sharesDestination = u.routes.values().stream().filter(channelId::equals).count() > 1;
    String pendingText = joinText(group.stableText, group.activeText);
    if (pendingText.length() > 0) {
      String pendingBody = render(engine, user, escapeText(defaultFormat, pendingText), sharesDestination);
      if (pendingBody.length() + confidenceSuffix(group).length() > 2000 && !group.stableText.isEmpty()) {
        if (group.messageId != null && id.equals(group.shownPartialId)) {  // 次のメッセージへ移す発話の暫定表示を、元のメッセージに残さない
          clearActive(group);
          showStable(u, engine, group);
        }
        Group split = new Group();
        split.activeText = text;
        split.activeLogProbabilitySum = d.logProbabilitySum();
        split.activeScoredTokenCount = d.scoredTokenCount();
        split.activeScoreAvailable = d.scoredTokenCount() > 0 && Double.isFinite(d.logProbabilitySum());
        split.activeUtteranceId = fin ? null : id;
        split.activeUtt = fin ? null : u;
        split.activeUpdatedAt = clock.getAsLong();
        group = split;
        m.group = split;
        displayGroups.put(new GroupKey(u.guildId, u.userId, engine, channelId), split);
      }
    }

    if (fin) {
      if (!text.isEmpty()) {
        group.stableText = joinText(group.stableText, group.activeText);
        if (group.activeScoreAvailable) {
          group.stableLogProbabilitySum += group.activeLogProbabilitySum;
          group.stableScoredTokenCount += group.activeScoredTokenCount;
        } else {
          group.stableScoreAvailable = false;
        }
      }
      group.activeText = "";
      group.activeLogProbabilitySum = 0;
      group.activeScoredTokenCount = 0;
      group.activeScoreAvailable = false;
      group.activeUtteranceId = null;
      group.activeUtt = null;
      group.lastFinalAt = d.createdAt();
    }

    String combined = joinText(group.stableText, group.activeText);
    if (combined.isEmpty()) {
      if (fin) {
        if (group.stableText.isEmpty()) {
          group.deletePending = group.messageId != null;
          if (group.messageId == null) displayGroups.remove(new GroupKey(u.guildId, u.userId, engine, channelId), group);
          else deleteGroupMessage(new GroupKey(u.guildId, u.userId, engine, channelId), group);
        }
        settle(id, u, engine);
      }
      return;
    }

    String body = renderMessage(engine, user, escapeText(defaultFormat, combined), sharesDestination, group, defaultFormat);

    deliver(id, u, engine, group, channelId, ch, body, fin);
  }

  /** 送信か編集を行う。final の失敗は間隔を空けてやり直す。partial は次の結果で上書きされるのでやり直さない。 */
  private void deliver(String id, Utt u, String engine, Group group, long channelId, MessageChannel ch, String body, boolean fin) {
    group.retry = null;
    group.inflight = true;
    boolean unsaved = !id.equals(group.shownPartialId);  // 同じ発話の暫定表示の編集では、保存する内容が変わらない
    group.shownPartialId = fin ? null : id;
    Runnable finished = () -> {
      group.failures = 0;
      group.inflight = false;
      if (fin) settle(id, u, engine);
    };
    try {
      if (group.messageId == null) {
        ch.sendMessage(body).setAllowedMentions(List.of()).queue(
            (Message sent) -> {
              group.messageId = sent.getIdLong();
              if (!fin) persist(id, () -> db.saveMessage(id, engine, group.messageId, group.stableText));
              finished.run();
            },
            err -> deliveryFailed(id, u, engine, group, channelId, ch, body, fin, err));
      } else {
        if (!fin && unsaved) persist(id, () -> db.saveMessage(id, engine, group.messageId, group.stableText));
        ch.editMessageById(group.messageId, body).setAllowedMentions(List.of()).queue(
            x -> finished.run(), err -> deliveryFailed(id, u, engine, group, channelId, ch, body, fin, err));
      }
    } catch (RuntimeException ex) {  // JDA は権限を同期的に検査する(例: bot が「メッセージを送信」を失った場合)
      deliveryFailed(id, u, engine, group, channelId, ch, body, fin, ex);
    }
  }

  private void deliveryFailed(String id, Utt u, String engine, Group group, long channelId, MessageChannel ch, String body,
      boolean fin, Throwable err) {
    log.warn("post failed for guild {}, engine {}, channel {}", u.guildId, engine, channelId, err);
    // 削除されたメッセージは編集し直せないので、次は新しく送る
    if (isUnknownMessage(err)) group.messageId = null;
    if (fin && retryLater(group, () -> {
      MessageChannel current = channels.apply(channelId);
      deliver(id, u, engine, group, channelId, current == null ? ch : current, body, true);
    })) return;
    group.failures = 0;
    group.inflight = false;
    if (fin) settle(id, u, engine);
  }

  private static String joinText(String left, String right) {
    if (left.isEmpty()) return right;
    if (right.isEmpty()) return left;
    int last = left.codePointBefore(left.length());
    int first = right.codePointAt(0);
    if (isPunctuation(last) || isPunctuation(first)) return left + right;
    return left + "、" + right;
  }
}
