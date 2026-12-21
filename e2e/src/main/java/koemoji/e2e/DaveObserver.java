package koemoji.e2e;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Set;
import net.dv8tion.jda.api.audio.dave.DaveProtocolCallbacks;
import net.dv8tion.jda.api.audio.dave.DaveSession;
import net.dv8tion.jda.api.audio.dave.DaveSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** DAVE のセッションを素通しで包み、鍵交換と epoch 遷移の呼び出しをログに残す。PoC で完了の検出方法を決める材料で、判定には使わない。 */
final class DaveObserver implements DaveSessionFactory {
  private static final Logger log = LoggerFactory.getLogger(DaveObserver.class);
  /** フレームごとに呼ばれるものは出さない。 */
  private static final Set<String> QUIET = Set.of("encrypt", "decrypt", "getMaxEncryptedFrameSize", "getMaxDecryptedFrameSize", "assignSsrcToCodec");

  private final DaveSessionFactory delegate;

  DaveObserver(DaveSessionFactory delegate) { this.delegate = delegate; }

  @Override public DaveSession createDaveSession(DaveProtocolCallbacks callbacks, long userId, long channelId) {
    DaveSession session = delegate.createDaveSession(callbacks, userId, channelId);
    log.info("dave: session created channel={}", channelId);
    return (DaveSession) Proxy.newProxyInstance(DaveSession.class.getClassLoader(), new Class<?>[] {DaveSession.class}, (proxy, method, args) -> {
      if (!QUIET.contains(method.getName())) log.info("dave: {}", method.getName());
      try { return method.invoke(session, args); }
      catch (InvocationTargetException e) { throw e.getCause(); }
    });
  }
}
