package dev.shard.host;

import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;

/**
 * Robolectric runner with SHARD's classloader policy: JavaFX (the WebView backend) must be loaded
 * once, by the application loader, never re-acquired by the sandbox loader. Otherwise JavaFX's
 * toolkit thread and the sandbox see two copies of the same classes (LinkageError).
 */
public class ShardRunner extends RobolectricTestRunner {
  private static final String[] PARENT_PACKAGES = {
    "javafx.", "com.sun.javafx.", "com.sun.glass.", "com.sun.prism.", "com.sun.webkit.",
    "com.sun.scenario.", "com.sun.media.", "com.sun.marlin.", "com.sun.pisces.",
    "com.sun.openpisces.", "netscape.javascript."
  };

  public ShardRunner(Class<?> testClass) throws InitializationError {
    super(testClass);
  }

  @Override
  protected InstrumentationConfiguration createClassLoaderConfig(FrameworkMethod method) {
    InstrumentationConfiguration.Builder b =
        new InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method));
    for (String p : PARENT_PACKAGES) b.doNotAcquirePackage(p);
    return b.build();
  }
}
