package dev.shard.host;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

/**
 * The only class JUnit/Robolectric ever sees. Robolectric is used purely as a bootstrapper:
 * it builds the sandbox classloader (real AOSP framework + instrumentation), loads the
 * native runtime (libhwui/Skia/ICU/SQLite for Windows), parses the APK and creates the
 * app's Application. Then {@link #shard()} hands control to {@code AppRuntime.run()} which
 * never returns until the user closes the window.
 *
 * <p>Rule: this class must not reference any android.* type, because the outer JVM loads and
 * verifies it with only a stub android.jar. AppRuntime is reached by reflection from inside
 * the sandbox so that it is loaded (and instrumented) by the sandbox classloader.
 *
 * <p>sdk and initial qualifiers come from dev/shard/host/robolectric.properties, generated
 * per app into home/apps/&lt;pkg&gt;/config/ which is on the classpath.
 */
@RunWith(ShardRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class SandboxEntry {
  @Test
  public void shard() throws Throwable {
    try {
      Class.forName("dev.shard.host.AppRuntime").getMethod("run").invoke(null);
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
