package koemoji.e2e;

import java.util.ArrayList;
import java.util.List;
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus;

/** 発話側の接続状態の記録。入室中に DISCONNECTED_* と ERROR_* になったことを、異常として数える。自分で退出したときの遷移は数えない。 */
final class ConnectionTimeline {
  private final List<String> abnormal = new ArrayList<>();
  private boolean leaving;

  synchronized void expectLeave() { leaving = true; }

  synchronized void expectJoin() { leaving = false; }

  synchronized void onStatus(ConnectionStatus status) {
    String name = status.name();
    if (!leaving && (name.startsWith("DISCONNECTED_") || name.startsWith("ERROR_"))) abnormal.add(name);
  }

  synchronized List<String> abnormal() { return List.copyOf(abnormal); }
}
