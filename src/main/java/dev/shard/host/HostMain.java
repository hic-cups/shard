package dev.shard.host;

import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/**
 * Entry point of the per-app child JVM spawned by dev.shard.launch.AppLauncher.
 * Must stay free of android.* references (see SandboxEntry).
 */
public final class HostMain {
  private HostMain() {}

  public static void main(String[] args) throws Exception {
    // Robolectric flips java.awt.headless=true; AWT caches headlessness on first query, so
    // initialise the toolkit for real before the sandbox boots.
    if (!Boolean.getBoolean("shard.headless")) {
      System.setProperty("java.awt.headless", "false");
      java.awt.GraphicsEnvironment.isHeadless();
      java.awt.Toolkit.getDefaultToolkit();
    }
    Class<?> entry = Class.forName("dev.shard.host.SandboxEntry", false, HostMain.class.getClassLoader());
    Result r = new JUnitCore().run(Request.method(entry, "shard"));
    int code = 0;
    for (Failure f : r.getFailures()) {
      System.err.println("[shard] app crashed:");
      System.err.println(f.getTrace());
      code = 3;
    }
    if (code != 0) {
      String log = System.getProperty("shard.log");
      CrashDialog.show(System.getProperty("shard.label", "App"),
          r.getFailures().isEmpty() ? "" : r.getFailures().get(0).getTrace(), log);
    }
    System.exit(code);
  }
}
