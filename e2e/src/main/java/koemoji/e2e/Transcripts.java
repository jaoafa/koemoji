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
import java.util.concurrent.ConcurrentHashMap;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

/**
 * 文字起こし先チャンネルにある koemoji の投稿の追跡。koemoji は暫定結果を同じメッセージの編集で更新するので、メッセージごとに最新の内容と、最後に届いた時刻(この JVM の時計)を持つ。
 */
final class Transcripts extends ListenerAdapter {
  static final Duration SETTLE = Duration.ofSeconds(5);

  private record Post(long id, String content, Instant touchedAt) {}

  private record Event(long id, String content, Instant at) {}

  private final long channelId;
  private final long koemojiId;
  private final Map<Long, Post> posts = new ConcurrentHashMap<>();
  private final List<Event> history = new ArrayList<>();

  Transcripts(long channelId, long koemojiId) { this.channelId = channelId; this.koemojiId = koemojiId; }

  @Override public void onMessageReceived(MessageReceivedEvent e) { accept(e.getMessage()); }

  @Override public void onMessageUpdate(MessageUpdateEvent e) { accept(e.getMessage()); }

  private void accept(Message m) {
    if (m.getChannelIdLong() != channelId || m.getAuthor().getIdLong() != koemojiId) return;
    var post = new Post(m.getIdLong(), m.getContentRaw(), Instant.now());
    posts.put(post.id(), post);
    synchronized (history) { history.add(new Event(post.id(), post.content(), post.touchedAt())); }
  }

  /**
   * since 以降に届いた(作成または編集された)投稿のうち Judge を満たすものが、SETTLE の間、変わらなくなるまで待つ。
   * timeout までに安定しなければ、そのときの最新内容で判定する。
   */
  boolean await(Instant since, Duration timeout) throws InterruptedException {
    Instant end = Instant.now().plus(timeout);
    while (true) {
      Optional<Post> best = posts.values().stream()
          .filter(p -> !p.touchedAt().isBefore(since) && Judge.passes(p.content()))
          .max(java.util.Comparator.comparing(Post::touchedAt));
      Instant now = Instant.now();
      if (best.isPresent() && Duration.between(best.get().touchedAt(), now).compareTo(SETTLE) >= 0) return true;
      if (!now.isBefore(end)) return best.isPresent();
      Thread.sleep(250);
    }
  }

  /** 失敗の調査用に、届いた投稿と編集の全履歴を保存する。成功した実行でも保存する。 */
  void write(Path file) throws IOException {
    var sb = new StringBuilder("[\n");
    synchronized (history) {
      for (int i = 0; i < history.size(); i++) {
        var e = history.get(i);
        sb.append("  {\"messageId\":").append(e.id()).append(",\"at\":\"").append(e.at()).append("\",\"content\":\"")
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
