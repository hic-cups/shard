package dev.shard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Locates SHARD's data home. Robolectric URL-encodes paths without decoding them, so the
 * home MUST NOT contain spaces: we use %LOCALAPPDATA%\Shard when it is space-free, else
 * C:\Users\Public\Shard. Override with env SHARD_HOME (must also be space-free).
 *
 * Layout:
 *   home/deps/android/android-all-instrumented-*.jar   AOSP framework jars (Robolectric offline dir)
 *   home/apps/<pkg>/base.apk                           installed APK copy
 *   home/apps/<pkg>/app.properties                     ApkInfo + install metadata
 *   home/apps/<pkg>/profile.properties                 per-app user profile (window size, dpi, ...)
 *   home/apps/<pkg>/config/                            classpath dir: robolectric + test_config props
 *   home/apps/<pkg>/data/                              persistent /data/data/<pkg> root
 *   home/apps/<pkg>/icon.png, icon.ico                 app icon (rendered by Android itself)
 *   home/apps/<pkg>/logs/last.log                      logcat + stdout of the last run
 *   home/cache/<apk-sha256>/classes.jar                DEX->JVM translated bytecode
 */
public final class ShardHome {
  private ShardHome() {}

  public static Path home() {
    String env = System.getenv("SHARD_HOME");
    Path p;
    if (env != null && !env.isBlank()) {
      p = Path.of(env);
    } else {
      String lad = System.getenv("LOCALAPPDATA");
      if (lad != null && !lad.contains(" ")) {
        p = Path.of(lad, "Shard");
      } else {
        p = Path.of("C:/Users/Public/Shard");
      }
    }
    if (p.toString().contains(" ")) {
      throw new IllegalStateException("SHARD home must not contain spaces: " + p);
    }
    try {
      Files.createDirectories(p);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return p;
  }

  public static Path depsDir() { return home().resolve("deps").resolve("android"); }
  public static Path appsDir() { return home().resolve("apps"); }
  public static Path appDir(String pkg) { return appsDir().resolve(pkg); }
  public static Path cacheDir() { return home().resolve("cache"); }

  /** AOSP API level SHARD boots, and the matching Robolectric android-all-instrumented artifact. */
  public static final int SDK = 35;
  public static final String ANDROID_ALL_VERSION = "15-robolectric-14663667-2-i7";
  public static final String ANDROID_ALL_JAR =
      "android-all-instrumented-" + ANDROID_ALL_VERSION + ".jar";
  public static final String ANDROID_ALL_URL =
      "https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented/"
          + ANDROID_ALL_VERSION + "/" + ANDROID_ALL_JAR;
  public static final String ANDROID_ALL_SHA1 = "b16dd9e0c1d05167e9a3e8910637d0daa20dc732";
}
