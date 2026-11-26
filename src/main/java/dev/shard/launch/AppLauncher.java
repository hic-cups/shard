package dev.shard.launch;

import dev.shard.ShardHome;
import dev.shard.apk.ApkInfo;
import dev.shard.install.AppStore;

import java.awt.AWTError;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Spawns the child JVM (dev.shard.host.HostMain) for an installed Android app.
 * Outer world only — never references android.* types.
 */
public final class AppLauncher {
  private AppLauncher() {}

  public record Options(
      boolean console,
      boolean waitForExit,
      Integer widthDp,
      Integer heightDp,
      Double dpiScale) {
    public static Options defaults() {
      return new Options(false, false, null, null, null);
    }
  }

  /** Primary monitor Windows DPI scale factor (1.0 = 100%). Returns 1.0 if headless or invalid. */
  public static double windowsScale() {
    if (GraphicsEnvironment.isHeadless()) {
      return 1.0;
    }
    try {
      double scale = GraphicsEnvironment.getLocalGraphicsEnvironment()
          .getDefaultScreenDevice()
          .getDefaultConfiguration()
          .getDefaultTransform()
          .getScaleX();
      return (Double.isFinite(scale) && scale > 0.0) ? scale : 1.0;
    } catch (Exception | AWTError e) {
      return 1.0;
    }
  }

  /**
   * Directory containing the jar holding AppLauncher, or null when running from a classes
   * directory during development.
   */
  public static Path shardLibDir() {
    try {
      CodeSource cs = AppLauncher.class.getProtectionDomain().getCodeSource();
      if (cs == null || cs.getLocation() == null) {
        return null;
      }
      Path location = Path.of(cs.getLocation().toURI());
      return Files.isRegularFile(location) ? location.getParent() : null;
    } catch (Exception e) {
      return null;
    }
  }

  /** Launches the installed app in a dedicated child JVM and returns its Process handle. */
  public static Process launch(AppStore.InstalledApp app, Options o) throws IOException {
    AppStore.ensureTranslated(app, System.out);
    Options opts = (o != null) ? o : Options.defaults();
    ApkInfo info = app.info();
    Path appDir = app.dir().toAbsolutePath();

    // 1. Compute target density (dpi) from Windows display scale and per-app/override dpiScale.
    double scale = windowsScale();
    double dpiScale = (opts.dpiScale() != null) ? opts.dpiScale() : app.dpiScale();
    int dpi = Math.clamp(Math.round(160.0 * scale * dpiScale), 120, 640);

    // 2. Compute physical window dimensions and clamp to usable screen bounds (min 240x320).
    int widthDp = (opts.widthDp() != null) ? opts.widthDp() : app.widthDp();
    int heightDp = (opts.heightDp() != null) ? opts.heightDp() : app.heightDp();
    int widthPx = (int) Math.round(widthDp * dpi / 160.0);
    int heightPx = (int) Math.round(heightDp * dpi / 160.0);

    if (!GraphicsEnvironment.isHeadless()) {
      try {
        Rectangle usable = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        int maxW = (int) Math.floor(usable.width * scale * 0.95);
        int maxH = (int) Math.floor(usable.height * scale * 0.92) - 40;
        if (maxW > 0) {
          widthPx = Math.min(widthPx, maxW);
        }
        if (maxH > 0) {
          heightPx = Math.min(heightPx, maxH);
        }
      } catch (Exception | AWTError ignored) {
      }
    }
    widthPx = Math.max(240, widthPx);
    heightPx = Math.max(320, heightPx);

    // 3. Persist runtime qualifiers for Robolectric before starting the child JVM.
    AppStore.writeRuntimeConfig(app, widthPx, heightPx, dpi);

    // 4. Build classpath: current JVM classpath entries, translated app classes.jar, app config/.
    List<String> cpEntries = new ArrayList<>();
    String currentCp = System.getProperty("java.class.path", "");
    if (!currentCp.isEmpty()) {
      for (String entry : currentCp.split(Pattern.quote(File.pathSeparator))) {
        if (!entry.isEmpty()) {
          cpEntries.add(entry);
        }
      }
    }
    cpEntries.add(app.classesJar().toAbsolutePath().toString());
    cpEntries.add(appDir.resolve("config").toString());
    String classpath = String.join(File.pathSeparator, cpEntries);

    // 5. Resolve java.exe / javaw.exe from current runtime.
    Path javaExe = resolveJavaExe(opts.console());

    // 6. Assemble JVM options and write them to app.dir()/launch.args (UTF-8).
    Path dataDir = appDir.resolve("data");
    Path logsDir = appDir.resolve("logs");
    Path lastLog = logsDir.resolve("last.log");
    Path prevLog = logsDir.resolve("prev.log");
    Files.createDirectories(dataDir);
    Files.createDirectories(logsDir);

    String label = (info.label() != null && !info.label().isBlank()) ? info.label() : app.pkg();
    String activity = (info.launcherActivity() != null) ? info.launcherActivity() : "";
    Path libDir = shardLibDir();
    String libDirStr = (libDir != null) ? libDir.toAbsolutePath().toString() : "";

    List<String> argLines = new ArrayList<>();
    argLines.add("-cp " + quoteArg(classpath));

    List<String> jvmOpts = new ArrayList<>(List.of(
        "-Xmx2g",
        "-Xss4m",
        "-XX:+UseG1GC",
        "-XX:+IgnoreUnrecognizedVMOptions",
        // Translated DEX is type-correct at runtime but not always provably so to the JVM verifier
        // (dex2jar can't reproduce ART's in-place check-cast refinement), so skip bytecode
        // verification for non-boot classes, as other DEX-on-JVM runners do.
        "-XX:+UnlockDiagnosticVMOptions",
        "-XX:-BytecodeVerificationRemote",
        "-XX:+AutoCreateSharedArchive",
        "-Xlog:cds=off",
        "-Xlog:cds+dynamic=off",
        "-XX:SharedArchiveFile=" + appDir.resolve("app.jsa"),
        "-Dfile.encoding=UTF-8",
        "-Dstdout.encoding=UTF-8",
        "-Dsun.java2d.uiScale=1",
        "-Dsun.java2d.uiScale.enabled=false",
        "-Dsun.java2d.d3d=true",
        "-Dawt.useSystemAAFontSettings=on",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED",
        "-Drobolectric.offline=true",
        "-Drobolectric.dependency.dir=" + ShardHome.depsDir().toAbsolutePath(),
        "-Drobolectric.logging=stdout",
        "-Drobolectric.logging.enabled=true",
        "-Dshard.pkg=" + app.pkg(),
        "-Dshard.activity=" + activity,
        "-Dshard.label=" + label,
        "-Dshard.appdir=" + appDir,
        "-Dshard.data.root=" + dataDir,
        "-Dshard.width=" + widthPx,
        "-Dshard.height=" + heightPx,
        "-Dshard.dpi=" + dpi,
        "-Dshard.fps=" + app.fps(),
        "-Dshard.resize=" + app.resize(),
        "-Dshard.log=" + lastLog,
        "-Dshard.libdir=" + libDirStr
    ));

    // Forward any shard.debug* system properties from the launcher JVM.
    Properties sysProps = System.getProperties();
    for (String key : sysProps.stringPropertyNames()) {
      if (key.startsWith("shard.debug")) {
        String val = sysProps.getProperty(key);
        if (val != null) {
          jvmOpts.add("-D" + key + "=" + val);
        }
      }
    }

    for (String opt : jvmOpts) {
      argLines.add(quoteArg(opt));
    }

    Path argFile = appDir.resolve("launch.args");
    Files.write(argFile, argLines, StandardCharsets.UTF_8);

    // 7. Configure ProcessBuilder, rotating last.log -> prev.log for non-console runs.
    ProcessBuilder pb = new ProcessBuilder(
        javaExe.toAbsolutePath().toString(),
        "@" + argFile,
        "dev.shard.host.HostMain"
    );
    pb.directory(appDir.toFile());

    if (!opts.console()) {
      if (Files.exists(lastLog)) {
        try {
          Files.move(lastLog, prevLog, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
      }
      pb.redirectErrorStream(true);
      pb.redirectOutput(lastLog.toFile());
    } else {
      pb.inheritIO();
    }

    // 8. Start process, log PID, and optionally wait for exit.
    Process proc = pb.start();
    System.out.println("[run] " + label + " (pid " + proc.pid() + ")");
    if (opts.waitForExit()) {
      try {
        proc.waitFor();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return proc;
  }

  private static Path resolveJavaExe(boolean console) {
    Path binDir = Path.of(System.getProperty("java.home"), "bin");
    Path exe = binDir.resolve(console ? "java.exe" : "javaw.exe");
    if (!Files.isRegularFile(exe)) {
      exe = binDir.resolve("java.exe");
    }
    if (!Files.isRegularFile(exe)) {
      exe = binDir.resolve("java");
    }
    return exe;
  }

  /** Quotes a token for Java @argfile syntax, doubling backslashes and escaping quotes. */
  private static String quoteArg(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
