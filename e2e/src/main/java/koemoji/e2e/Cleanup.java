package koemoji.e2e;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 異常終了した前回の実行が残した、発話側の音声接続と投稿の掃除。できる範囲で行い、失敗しても実行は止めない。 */
final class Cleanup {
  private static final Logger log = LoggerFactory.getLogger(Cleanup.class);

  private Cleanup() {}

  private static void purge(net.dv8tion.jda.api.entities.Guild guild, GuildMessageChannel channel, long koemoji, long self) throws Exception {
    if (channel == null) { log.warn("cleanup: a transcript channel is not visible"); return; }
    if (!guild.getSelfMember().hasPermission(channel, Permission.MESSAGE_MANAGE)) {
      log.warn("cleanup: no MESSAGE_MANAGE on a transcript channel, leaving the posts");
      return;
    }
    List<Message> mine = channel.getIterableHistory().takeAsync(100).get(30, TimeUnit.SECONDS).stream()
        .filter(m -> m.getAuthor().getIdLong() == koemoji || m.getAuthor().getIdLong() == self).toList();
    if (!mine.isEmpty()) CompletableFuture.allOf(channel.purgeMessages(mine).toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
    log.info("cleanup: removed {} posts", mine.size());
  }

  static void run(Env env) {
    JDA jda = null;
    try {
      jda = JDABuilder.createLight(env.get("E2E_SPEAKER_TOKEN"), GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.GUILD_MESSAGES).build().awaitReady();
      var guild = jda.getGuildById(env.getLong("E2E_GUILD_ID"));
      if (guild == null) { log.warn("cleanup: the speaker bot cannot see the guild"); return; }
      jda.getDirectAudioController().disconnect(guild);
      long koemoji = env.getLong("E2E_KOEMOJI_USER_ID"), self = jda.getSelfUser().getIdLong();
      for (long id : env.engineChannels().values()) purge(guild, guild.getChannelById(GuildMessageChannel.class, id), koemoji, self);
    } catch (Exception e) {
      log.warn("cleanup failed: {}", e.toString());
    } finally {
      if (jda != null) jda.shutdownNow();
    }
  }
}
