package koemoji.capture;

import static koemoji.capture.BotVoiceTest.fake;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** パイプラインの後始末、ログイン後の定期処理、/join と /leave、AFK と切断を確かめる。偽の JDA は {@link BotVoiceTest} のものを使う。 */
class BotLifecycleTest {
  private final BotVoiceTest f = new BotVoiceTest();
  private final AtomicBoolean released = new AtomicBoolean();
  private Member alice;

  @BeforeEach void setUp() throws Exception {
    f.setUp();
    alice = f.person(1, false);
  }

  @AfterEach void stop() { f.bot.stop(); }

  private UserPipeline pipeline() {
    var p = new UserPipeline(f.config, f.db, "alice", 1L, id -> {}, new UserPipeline.VadDetector() {
      @Override public float compute(float[] samples) { return 1; }
      @Override public void reset() {}
      @Override public void release() { released.set(true); }
    }, System::currentTimeMillis);
    ((Bot.Handler) f.bot.handlers.get(1L)).users.put(1L, p);
    return p;
  }

  private void startUtterance() {
    var p = pipeline();
    for (int i = 0; i < 50; i++) p.accept(new byte[3840]);
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    assertTrue(condition.getAsBoolean());
  }

  @Test void evictingAnIdlePipelineReleasesItsVad() {
    f.move(alice, 10L);
    pipeline();
    f.bot.idleEvictMs = -1;
    f.bot.tickHandlers();

    assertTrue(released.get());
  }

  @Test void leavingRegistersTheFinalOfTheOpenUtterance() {
    f.move(alice, 10L);
    startUtterance();
    f.move(alice, null);

    assertEquals(1, f.db.pendingJobCount());
  }

  @Test void aForcedDisconnectCleansUpTheGuild() {
    f.move(alice, 10L);
    startUtterance();
    f.move(f.guild.getSelfMember(), null);

    assertEquals(List.of("connect:10", "disconnect"), f.calls);
    assertEquals(1, f.db.pendingJobCount());
  }

  @Test void doesNotJoinTheAfkChannel() {
    f.afkChannel = 20L;
    f.move(alice, 20L);

    assertEquals(List.of(), f.calls);
  }

  @Test void afterLoginKeepsTickingTheHandlers() throws Exception {
    f.move(alice, 10L);
    f.bot.startBackgroundWork();
    startUtterance();

    await(() -> f.db.pendingJobCount() == 1);  // 音声が途絶えた発話は、定期処理が閉じる
  }

  @Test void afterARestartRejoinsWithoutAVoiceEvent() {
    f.place(alice, 20L);
    f.bot.startBackgroundWork();

    assertEquals(List.of("connect:20"), f.calls);
  }

  @Test void resumingFromADrainRejoinsTheChannelJoinedMeanwhile() throws Exception {
    f.bot.beginDrain();
    f.move(alice, 10L);
    assertEquals(List.of(), f.calls);
    f.bot.resumeDrain();

    await(() -> f.calls.equals(List.of("connect:10")));
  }

  @Test void stopWaitsForAcceptedWrites() {
    var written = new AtomicBoolean();
    f.bot.writer.execute(() -> {
      try { Thread.sleep(300); } catch (InterruptedException e) { return; }
      written.set(true);
    });
    f.bot.stop();

    assertTrue(written.get());
  }

  @Test void joinAndLeaveCommandsConnectAndDisconnect() {
    f.place(alice, 10L);
    command("join");
    command("leave");

    assertEquals(List.of("connect:10", "disconnect"), f.calls);
  }

  private void command(String name) {
    var sent = fake(WebhookMessageCreateAction.class, (m, a) -> null);
    var hook = fake(InteractionHook.class, (m, a) -> m.equals("sendMessage") ? sent : null);
    var reply = fake(ReplyCallbackAction.class, (m, a) -> null);
    var interaction = fake(SlashCommandInteraction.class, (m, a) -> switch (m) {
      case "getName" -> name;
      case "getGuild" -> f.guild;
      case "getMember" -> alice;
      case "getOptions" -> List.of();
      case "deferReply" -> reply;
      case "getHook" -> hook;
      default -> null;
    });
    f.bot.onSlashCommandInteraction(new SlashCommandInteractionEvent(f.bot.jda, 0, interaction));
  }
}
