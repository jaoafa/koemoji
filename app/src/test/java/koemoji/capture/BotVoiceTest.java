package koemoji.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import koemoji.Config;
import koemoji.ModelFixtures;
import koemoji.TestDirs;
import koemoji.queue.Db;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.audio.UserAudio;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 偽の JDA を使って、自動参加、追従、退出、再起動後の再参加、停止、音声の受け付けを確かめる。 */
class BotVoiceTest {
  private final List<String> calls = new ArrayList<>();
  private final Map<Long, Person> people = new HashMap<>();
  private final Map<Long, AudioChannelUnion> channels = new java.util.TreeMap<>();
  private AudioChannelUnion connected;
  private Object receiver;
  private Guild guild;
  private SelfMember self;
  private Db db;
  private Bot bot;

  private static final class Person {
    final boolean isBot;
    Long channel;
    Member member;
    Person(boolean isBot) { this.isBot = isBot; }
  }

  private interface Answer { Object of(String method, Object[] args); }

  private static <T> T fake(Class<T> type, Answer answer) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> switch (method.getName()) {
      case "equals" -> proxy == args[0];
      case "hashCode" -> System.identityHashCode(proxy);
      case "toString" -> type.getSimpleName();
      default -> answer.of(method.getName(), args);
    }));
  }

  private Member person(long id, boolean isBot) { return person(Member.class, id, isBot); }

  private <T extends Member> T person(Class<T> type, long id, boolean isBot) {
    var p = new Person(isBot);
    var user = fake(User.class, (m, a) -> switch (m) {
      case "isBot" -> p.isBot;
      case "getIdLong" -> id;
      case "getName" -> "user" + id;
      default -> null;
    });
    var state = fake(GuildVoiceState.class, (m, a) -> m.equals("getChannel") && p.channel != null ? channels.get(p.channel) : null);
    T member = fake(type, (m, a) -> switch (m) {
      case "getUser" -> user;
      case "getGuild" -> guild;
      case "getVoiceState" -> state;
      default -> null;
    });
    p.member = member;
    people.put(id, p);
    return member;
  }

  private AudioChannelUnion channel(long id) {
    var ch = fake(AudioChannelUnion.class, (m, a) -> switch (m) {
      case "getIdLong" -> id;
      case "getId" -> Long.toString(id);
      case "getGuild" -> guild;
      case "getMembers" -> people.values().stream().filter(p -> p.channel != null && p.channel == id).map(p -> p.member).toList();
      default -> null;
    });
    channels.put(id, ch);
    return ch;
  }

  @BeforeEach void setUp() throws Exception {
    var tmp = TestDirs.create("cwvoice");
    var env = Map.of("MODE", "capture", "AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString());
    var c = Config.of(env::get);
    db = new Db(c);
    var audio = fake(AudioManager.class, (m, a) -> {
      switch (m) {
        case "openAudioConnection" -> { connected = (AudioChannelUnion) a[0]; people.get(99L).channel = connected.getIdLong(); calls.add("connect:" + connected.getId()); }
        case "closeAudioConnection" -> { connected = null; people.get(99L).channel = null; calls.add("disconnect"); }
        case "setReceivingHandler" -> receiver = a[0];
        case "getConnectedChannel" -> { return connected; }
        case "isConnected" -> { return connected != null; }
        default -> {}
      }
      return null;
    });
    guild = fake(Guild.class, (m, a) -> switch (m) {
      case "getIdLong" -> 1L;
      case "getId" -> "1";
      case "getAudioManager" -> audio;
      case "getSelfMember" -> self;
      case "getVoiceChannels" -> List.copyOf(channels.values());
      case "getStageChannels" -> List.of();
      case "getChannelById" -> channels.get((Long) a[1]);
      default -> null;
    });
    self = person(SelfMember.class, 99, true);
    channel(10);
    channel(20);
    bot = new Bot(c, db);
    bot.jda = fake(JDA.class, (m, a) -> switch (m) {
      case "getGuilds" -> List.of(guild);
      case "getGuildById" -> guild;
      case "shutdown" -> { calls.add("shutdown"); yield null; }
      default -> null;
    });
    db.register(1, 100);
  }

  private void move(Member member, Long to) {
    Person p = people.values().stream().filter(x -> x.member == member).findFirst().orElseThrow();
    var from = p.channel == null ? null : channels.get(p.channel);
    p.channel = to;
    bot.onGuildVoiceUpdate(new GuildVoiceUpdateEvent(bot.jda, 0, member, from));
  }

  @Test void joinsFollowsTheLastHumanAndLeaves() {
    var alice = person(1, false);
    move(alice, 10L);
    move(alice, 20L);
    move(alice, null);

    assertEquals(List.of("connect:10", "connect:20", "disconnect"), calls);
  }

  @Test void ignoresOtherBotsAndUnregisteredGuilds() {
    move(person(2, true), 10L);
    db.unregister(1);
    move(person(1, false), 10L);

    assertEquals(List.of(), calls);
  }

  @Test void rejoinsTheChannelWithHumansAfterARestart() {
    person(1, false);
    people.get(1L).channel = 20L;
    bot.syncVoiceChannels();

    assertEquals(List.of("connect:20"), calls);
  }

  @Test void stopClosesTheConnectionAndShutsJdaDown() {
    move(person(1, false), 10L);
    bot.stop();

    assertEquals(List.of("connect:10", "disconnect", "shutdown"), calls);
  }

  private void speak(Member member) {
    ((Bot.Handler) receiver).handleUserAudio(new UserAudio(member.getUser(), new short[1920]));
  }

  @Test void transcribesBotsOnlyWhenIncludeBotsAndEvictsIdlePipelines() throws Exception {
    ModelFixtures.vad();
    var alice = person(1, false);
    var music = person(2, true);
    move(alice, 10L);

    speak(alice);
    speak(music);
    assertEquals(2, bot.activePipelines(), "INCLUDE_BOTS is true by default");

    bot.idleEvictMs = -1;
    bot.tickHandlers();
    assertEquals(0, bot.activePipelines());
  }

  @Test void leavesBotAudioOutWhenIncludeBotsIsFalse() throws Exception {
    ModelFixtures.vad();
    var tmp = TestDirs.create("cwvoice");
    var env = Map.of("MODE", "capture", "INCLUDE_BOTS", "false", "AUDIO_DIR", tmp.resolve("audio").toString(), "QUEUE_DB", tmp.resolve("q.db").toString());
    var quiet = new Bot(Config.of(env::get), db);
    quiet.jda = bot.jda;
    bot = quiet;
    var alice = person(1, false);
    move(alice, 10L);

    speak(person(2, true));
    assertEquals(0, bot.activePipelines());
    speak(alice);
    assertEquals(1, bot.activePipelines());
  }
}
