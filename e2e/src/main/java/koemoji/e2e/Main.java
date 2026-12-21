package koemoji.e2e;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 実 Discord の E2E テストの入口。run はシナリオ(手順 1〜5 と発話側の退出)、cleanup は前回の実行が残したものの掃除。 */
public final class Main {
  private static final Logger log = LoggerFactory.getLogger(Main.class);

  public static void main(String[] args) {
    String command = args.length == 0 ? "run" : args[0];
    if (!command.equals("run") && !command.equals("cleanup")) {
      System.err.println("Unknown subcommand: " + command + " (known: run, cleanup)");
      System.exit(2);
    }
    int code = 0;
    try {
      if (command.equals("run")) Scenario.run(Env.system());
      else Cleanup.run(Env.system());
    } catch (Throwable t) {
      log.error("e2e {} failed: {}", command, t.getMessage(), t);
      code = 1;
    }
    System.exit(code);  // JDA のスレッドが JVM を生かし続けるので、明示的に終わらせる
  }
}
