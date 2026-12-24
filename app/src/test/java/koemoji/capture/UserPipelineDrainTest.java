package koemoji.capture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import koemoji.Config;
import koemoji.UpdateDrain;
import koemoji.queue.Db;
import net.dv8tion.jda.api.entities.Guild;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UserPipelineDrainTest {
  @Test void finalEnqueueFailureIsReportedToTheDrain() throws Exception {
    Fixture fixture = fixture();
    UserPipeline pipeline = fixture.pipeline();

    Bot bot = new Bot(fixture.config(), fixture.db());
    Object handler = handler(bot);
    var users = field(handler.getClass(), "users");
    ((Map<Long, UserPipeline>) users.get(handler)).put(1L, pipeline);
    var handlers = field(Bot.class, "handlers");
    ((Map<Long, Object>) handlers.get(bot)).put(1L, handler);
    var drain = new UpdateDrain(fixture.db(), bot, null);

    assertFalse(drain.begin());
    assertEquals(UpdateDrain.Phase.FAILED, drain.status().phase());
    assertTrue(field(handler.getClass(), "accepting").getBoolean(handler));
  }

  @Test void closingAPipelineAgainSucceeds() throws Exception {
    UserPipeline pipeline = fixture().pipeline();

    assertFalse(pipeline.closeForDrain());
    assertTrue(pipeline.closeForDrain());
  }

  @Test void aDrainFailureDoesNotFailTheNextDrainOnceTheCauseIsGone() throws Exception {
    Fixture fixture = fixture();
    Bot bot = new Bot(fixture.config(), fixture.db());
    Object handler = handler(bot);
    ((Map<Long, UserPipeline>) field(handler.getClass(), "users").get(handler)).put(1L, fixture.pipeline());
    ((Map<Long, Object>) field(Bot.class, "handlers").get(bot)).put(1L, handler);

    assertFalse(bot.beginDrain());

    bot.resumeDrain();
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.config().queueDb());
        var statement = connection.createStatement()) {
      statement.execute("DROP TRIGGER reject_final");
    }
    ((Map<Long, UserPipeline>) field(handler.getClass(), "users").get(handler)).put(2L, speaking(fixture.config(), fixture.db()));

    assertTrue(bot.beginDrain());
  }

  @Test void aDrainThatFailedBeforeDoesNotMakeTheUpdateDrainRefuseTheNextBegin() throws Exception {
    Fixture fixture = fixture();
    Bot bot = new Bot(fixture.config(), fixture.db());
    Object handler = handler(bot);
    ((Map<Long, UserPipeline>) field(handler.getClass(), "users").get(handler)).put(1L, fixture.pipeline());
    ((Map<Long, Object>) field(Bot.class, "handlers").get(bot)).put(1L, handler);
    var drain = new UpdateDrain(fixture.db(), bot, null);

    assertFalse(drain.begin());
    assertEquals(UpdateDrain.Phase.FAILED, drain.status().phase());

    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.config().queueDb());
        var statement = connection.createStatement()) {
      statement.execute("DROP TRIGGER reject_final");
    }
    assertTrue(drain.begin());
  }

  @Test void aFileThatFailsToCloseStillSucceedsWhenTheFinalIsRegistered() throws Exception {
    Fixture fixture = fixture();
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.config().queueDb());
        var statement = connection.createStatement()) {
      statement.execute("DROP TRIGGER reject_final");
    }
    UserPipeline pipeline = speaking(fixture.config(), fixture.db());
    field(UserPipeline.class, "out").set(pipeline, new java.io.OutputStream() {
      @Override public void write(int b) {}
      @Override public void close() throws java.io.IOException { throw new java.io.IOException("disk full"); }
    });

    assertTrue(pipeline.closeForDrain());
  }

  @Test void cancelReturnsAFailedDrainToRunning() throws Exception {
    Fixture fixture = fixture();
    Bot bot = new Bot(fixture.config(), fixture.db());
    Object handler = handler(bot);
    ((Map<Long, UserPipeline>) field(handler.getClass(), "users").get(handler)).put(1L, fixture.pipeline());
    ((Map<Long, Object>) field(Bot.class, "handlers").get(bot)).put(1L, handler);
    var drain = new UpdateDrain(fixture.db(), bot, null);
    assertFalse(drain.begin());

    assertTrue(drain.cancel());
    assertEquals(UpdateDrain.Phase.RUNNING, drain.status().phase());
  }

  private record Fixture(Config config, Db db, UserPipeline pipeline) {}

  private static Fixture fixture() throws Exception {
    Path dir = Files.createTempDirectory("koemoji-drain");
    var env = Map.of(
        "MODE", "capture",
        "AUDIO_DIR", dir.resolve("audio").toString(),
        "QUEUE_DB", dir.resolve("queue.db").toString(),
        "ASR_ENGINES", "test",
        "VAD_START_MS", "32",
        "MIN_UTTERANCE_MS", "1");
    Config config = Config.of(env::get);
    Db db = new Db(config);
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + config.queueDb());
        var statement = connection.createStatement()) {
      statement.execute("CREATE TRIGGER reject_final BEFORE INSERT ON jobs WHEN NEW.is_final=1 "
          + "BEGIN SELECT RAISE(ABORT, 'test failure'); END");
    }
    return new Fixture(config, db, speaking(config, db));
  }

  private static UserPipeline speaking(Config config, Db db) {
    var pipeline = new UserPipeline(config, db, "test", id -> {}, new UserPipeline.VadDetector() {
      @Override public float compute(float[] samples) { return 1; }
      @Override public void reset() {}
      @Override public void release() {}
    });
    pipeline.accept(new byte[UserPipeline.WIN * 3 * 4 * 5]);
    return pipeline;
  }

  private static Object handler(Bot bot) throws Exception {
    Class<?> type = java.util.Arrays.stream(Bot.class.getDeclaredClasses())
        .filter(nested -> nested.getSimpleName().equals("Handler")).findFirst().orElseThrow();
    var constructor = type.getDeclaredConstructor(Bot.class, Guild.class);
    constructor.setAccessible(true);
    Guild guild = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[] {Guild.class},
        (proxy, method, args) -> null);
    return constructor.newInstance(bot, guild);
  }

  private static java.lang.reflect.Field field(Class<?> type, String name) throws Exception {
    var field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  @Test void audioThreadOnlyQueuesTheDatabaseWrites() throws Exception {
    Fixture fixture = fixture();
    var queued = new java.util.ArrayList<Runnable>();
    var notified = new java.util.ArrayList<String>();
    var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000);
    var pipeline = new UserPipeline(fixture.config(), fixture.db(), "test", 1L, (id, startedAtMs) -> notified.add(id),
        new UserPipeline.VadDetector() {
          @Override public float compute(float[] samples) { return 1; }
          @Override public void reset() {}
          @Override public void release() {}
        }, clock::get, queued::add);

    pipeline.accept(new byte[UserPipeline.WIN * 3 * 4 * 5]);
    clock.addAndGet(60_000);
    pipeline.tick();

    assertEquals(java.util.List.of(), notified);
    assertEquals(1, queued.size());
  }
}
