package koemoji.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

/**
 * 文字起こし先チャンネルにある koemoji の投稿の追跡。koemoji は暫定結果を同じメッセージの編集で更新し、失敗した発話は撤回(削除)するので、残っているメッセージごとに最新の内容と、最後に届いた時刻(この JVM の時計)を持つ。
 */
final class Transcripts extends ListenerAdapter {
  static final Duration SETTLE = Duration.ofSeconds(5);

  private record Post(long id, long channelId, String content, Instant touchedAt) {}

  private record Event(long id, long channelId, String content, Instant at) {}

  private final Set<Long> channelIds;
  private final long koemojiId;
  private final Duration settle;
  private final Map<Long, Post> posts = new ConcurrentHashMap<>();
  private final List<Event> history = new ArrayList<>();

  Transcripts(Set<Long> channelIds, long koemojiId) { this(channelIds, koemojiId, SETTLE); }

  Transcripts(Set<Long> channelIds, long koemojiId, Duration settle) {
    this.channelIds = Set.copyOf(channelIds);
    this.koemojiId = koemojiId;
    this.settle = settle;
  }

  @Override public void onMessageReceived(MessageReceivedEvent e) { accept(e.getMessage()); }

  @Override public void onMessageUpdate(MessageUpdateEvent e) { accept(e.getMessage()); }

  @Override public void onMessageDelete(MessageDeleteEvent e) { delete(e.getMessageIdLong()); }

  /** 撤回された投稿は、判定の対象から外す。履歴には残す。 */
  void delete(long messageId) { posts.remove(messageId); }

  private void accept(Message m) { record(m.getIdLong(), m.getChannelIdLong(), m.getAuthor().getIdLong(), m.getContentRaw()); }

  /** koemoji が対象のチャンネルへ投稿または編集した内容を記録する。 */
  void record(long messageId, long channelId, long authorId, String content) {
    if (!channelIds.contains(channelId) || authorId != koemojiId) return;
    var post = new Post(messageId, channelId, content, Instant.now());
    posts.put(post.id(), post);
    synchronized (history) { history.add(new Event(post.id(), post.channelId(), post.content(), post.touchedAt())); }
  }

  /**
   * since 以降に届いた(作成または編集された)投稿のうち Judge を満たすものが、すべての対象チャンネルにできて、settle の間、変わらなくなるまで待つ。
   * timeout までに安定しなければ、そのときの最新内容で判定する。戻り値は、Judge を満たす投稿がなかったチャンネルの ID(空なら成功)。
   */
  List<Long> await(Instant since, Duration timeout) throws InterruptedException {
    Instant end = Instant.now().plus(timeout);
    while (true) {
      Instant now = Instant.now();
      var missing = new ArrayList<Long>();
      boolean settled = true;
      for (long channelId : channelIds) {
        Optional<Post> best = posts.values().stream()
            .filter(p -> p.channelId() == channelId && !p.touchedAt().isBefore(since) && Judge.passes(p.content()))
            .max(java.util.Comparator.comparing(Post::touchedAt));
        if (best.isEmpty()) { missing.add(channelId); settled = false; }
        else if (Duration.between(best.get().touchedAt(), now).compareTo(settle) < 0) settled = false;
      }
      if (settled) return List.of();
      if (!now.isBefore(end)) return missing;
      Thread.sleep(50);
    }
  }

  /** 失敗の調査用に、届いた投稿と編集の全履歴を保存する。成功した実行でも保存する。 */
  void write(Path file) throws IOException {
    var sb = new StringBuilder("[\n");
    synchronized (history) {
      for (int i = 0; i < history.size(); i++) {
        var e = history.get(i);
        sb.append("  {\"messageId\":").append(e.id()).append(",\"channelId\":").append(e.channelId()).append(",\"at\":\"").append(e.at()).append("\",\"content\":\"")
            .append(escape(e.content())).append("\"}").append(i + 1 < history.size() ? "," : "").append('\n');
      }
    }
    Files.createDirectories(file.toAbsolutePath().getParent());
    Files.writeString(file, sb.append("]\n").toString(), StandardCharsets.UTF_8);
  }

  private static String escape(String s) {
    var sb = new StringBuilder();
    for (char c : s.toCharArray()) {
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> sb.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
      }
    }
    return sb.toString();
  }
}
