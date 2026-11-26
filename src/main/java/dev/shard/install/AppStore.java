package dev.shard.install;

import dev.shard.ShardHome;
import dev.shard.apk.ApkInfo;
import dev.shard.dex.DexConverter;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

public final class AppStore {
  private static final int DEFAULT_WIDTH_DP = 411;
  private static final int DEFAULT_HEIGHT_DP = 840;
  private static final double DEFAULT_DPI_SCALE = 1.0;
  private static final int DEFAULT_FPS = 60;
  private static final String DEFAULT_RESIZE = "relayout";

  private static final long MIN_FRAMEWORK_BYTES = 100L * 1024L * 1024L;
  private static final long FALLBACK_FRAMEWORK_BYTES = 207L * 1024L * 1024L;
  private static final int DOWNLOAD_BUFFER_SIZE = 1024 * 1024;
  private static final int HASH_BUFFER_SIZE = 64 * 1024;

  private AppStore() {}

  public record InstalledApp(
      ApkInfo info,
      Path dir,
      Path apk,
      Path classesJar,
      Properties profile) {

    public String pkg() {
      return info.packageName();
    }

    public int widthDp() {
      return parseInt(profile, "widthDp", DEFAULT_WIDTH_DP);
    }

    public int heightDp() {
      return parseInt(profile, "heightDp", DEFAULT_HEIGHT_DP);
    }

    public double dpiScale() {
      return parseDouble(profile, "dpiScale", DEFAULT_DPI_SCALE);
    }

    public int fps() {
      return parseInt(profile, "fps", DEFAULT_FPS);
    }

    public String resize() {
      if (profile == null) {
        return DEFAULT_RESIZE;
      }
      String value = profile.getProperty("resize");
      return (value == null || value.isBlank()) ? DEFAULT_RESIZE : value.trim();
    }

    private static int parseInt(Properties props, String key, int defaultValue) {
      if (props == null) {
        return defaultValue;
      }
      String raw = props.getProperty(key);
      if (raw == null || raw.isBlank()) {
        return defaultValue;
      }
      try {
        return Integer.parseInt(raw.trim());
      } catch (NumberFormatException e) {
        return defaultValue;
      }
    }

    private static double parseDouble(Properties props, String key, double defaultValue) {
      if (props == null) {
        return defaultValue;
      }
      String raw = props.getProperty(key);
      if (raw == null || raw.isBlank()) {
        return defaultValue;
      }
      try {
        return Double.parseDouble(raw.trim());
      } catch (NumberFormatException e) {
        return defaultValue;
      }
    }
  }

  public static void ensureFramework(PrintStream out) throws IOException {
    Path depsDir = ShardHome.depsDir();
    Files.createDirectories(depsDir);

    Path target = depsDir.resolve(ShardHome.ANDROID_ALL_JAR);
    Path marker = depsDir.resolve(ShardHome.ANDROID_ALL_JAR + ".sha1ok");

    if (Files.isRegularFile(target)) {
      if (Files.size(target) > MIN_FRAMEWORK_BYTES && Files.isRegularFile(marker)) {
        return;
      }
      String existingSha1 = digestHex(target, "SHA-1");
      if (ShardHome.ANDROID_ALL_SHA1.equalsIgnoreCase(existingSha1)) {
        writeMarker(marker);
        return;
      }
      Files.deleteIfExists(target);
      Files.deleteIfExists(marker);
    }

    out.println("[setup] one-time download of the Android 15 framework (~207 MB)");

    HttpClient client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(30))
        .build();

    HttpRequest request = HttpRequest.newBuilder(URI.create(ShardHome.ANDROID_ALL_URL))
        .GET()
        .build();

    HttpResponse<InputStream> response;
    try {
      response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while downloading AOSP 15 framework", e);
    }

    if (response.statusCode() != 200) {
      try (InputStream ignored = response.body()) {
        throw new IOException(
            "Failed to download AOSP 15 framework: HTTP " + response.statusCode()
                + " from " + ShardHome.ANDROID_ALL_URL);
      }
    }

    long totalBytes = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
    if (totalBytes <= 0L) {
      totalBytes = FALLBACK_FRAMEWORK_BYTES;
    }

    Path part = depsDir.resolve(ShardHome.ANDROID_ALL_JAR + ".part");
    MessageDigest sha1 = newDigest("SHA-1");
    long downloaded = 0L;
    int lastReportedPct = -5;
    byte[] buffer = new byte[DOWNLOAD_BUFFER_SIZE];

    try (InputStream in = response.body();
         OutputStream fileOut = Files.newOutputStream(part)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        fileOut.write(buffer, 0, read);
        sha1.update(buffer, 0, read);
        downloaded += read;

        int pct = (int) Math.min(100L, (downloaded * 100L) / totalBytes);
        if (pct >= lastReportedPct + 5) {
          lastReportedPct = (pct / 5) * 5;
          long downloadedMb = downloaded / (1024L * 1024L);
          long totalMb = Math.max(1L, totalBytes / (1024L * 1024L));
          out.printf(
              "[setup] downloading AOSP 15 framework: %d%% (%d/%d MB)%n",
              pct, downloadedMb, totalMb);
        }
      }
    } catch (IOException e) {
      Files.deleteIfExists(part);
      throw e;
    }

    if (lastReportedPct < 100) {
      long downloadedMb = downloaded / (1024L * 1024L);
      long totalMb = Math.max(1L, totalBytes / (1024L * 1024L));
      out.printf(
          "[setup] downloading AOSP 15 framework: 100%% (%d/%d MB)%n",
          downloadedMb, totalMb);
    }

    String actualSha1 = HexFormat.of().formatHex(sha1.digest());
    if (!ShardHome.ANDROID_ALL_SHA1.equalsIgnoreCase(actualSha1)) {
      Files.deleteIfExists(part);
      throw new IOException(
          "SHA-1 verification failed for " + ShardHome.ANDROID_ALL_JAR
              + ": expected " + ShardHome.ANDROID_ALL_SHA1 + ", got " + actualSha1);
    }

    moveReplacing(part, target);
    writeMarker(marker);
  }

  public static String sha256(Path file) throws IOException {
    return digestHex(file, "SHA-256");
  }

  public static InstalledApp install(Path apk, PrintStream out) throws IOException {
    ApkInfo info = ApkInfo.read(apk);
    String pkg = info.packageName();

    if (info.launcherActivity() == null || info.launcherActivity().isBlank()) {
      throw new IllegalArgumentException("APK has no launcher activity: " + pkg);
    }
    if (info.minSdk() > ShardHome.SDK) {
      throw new IllegalArgumentException(
          "APK requires Android API " + info.minSdk() + ", SHARD runs API " + ShardHome.SDK);
    }

    Path dir = ShardHome.appDir(pkg);
    Path configDir = dir.resolve("config");
    Path dataDir = dir.resolve("data");
    Path logsDir = dir.resolve("logs");
    Files.createDirectories(dir);
    Files.createDirectories(configDir);
    Files.createDirectories(dataDir);
    Files.createDirectories(logsDir);

    Path baseApk = dir.resolve("base.apk");
    if (!Files.exists(baseApk) || !Files.isSameFile(apk, baseApk)) {
      Files.copy(apk, baseApk, StandardCopyOption.REPLACE_EXISTING);
    }

    String sha = sha256(baseApk);
    Path cacheEntryDir = translatedDir(sha);
    Path classesJar = cacheEntryDir.resolve("classes.jar");
    if (!Files.isRegularFile(classesJar)) {
      out.println("[install] translating DEX -> JVM bytecode...");
      Files.createDirectories(cacheEntryDir);
      DexConverter.convert(baseApk, classesJar, out::println);
    }

    Properties appProps = info.toProperties();
    appProps.setProperty("sha256", sha);
    appProps.setProperty("classesJar", classesJar.toAbsolutePath().toString());
    appProps.setProperty("installedAt", Instant.now().toString());
    storeProperties(dir.resolve("app.properties"), appProps, "SHARD installed app metadata");

    Path profileFile = dir.resolve("profile.properties");
    Properties profile;
    if (!Files.isRegularFile(profileFile)) {
      profile = defaultProfile();
      storeProperties(profileFile, profile, "SHARD app profile");
    } else {
      profile = loadProperties(profileFile);
    }

    Path manifestFile = configDir.resolve("AndroidManifest.xml");
    String textManifest = info.textManifest() != null ? info.textManifest() : "";
    Files.writeString(manifestFile, textManifest, StandardCharsets.UTF_8);

    Path testConfigFile = configDir
        .resolve("com")
        .resolve("android")
        .resolve("tools")
        .resolve("test_config.properties");
    Files.createDirectories(testConfigFile.getParent());
    Properties testConfig = new Properties();
    testConfig.setProperty(
        "android_merged_manifest", manifestFile.toAbsolutePath().toUri().toString());
    testConfig.setProperty(
        "android_resource_apk", baseApk.toAbsolutePath().toUri().toString());
    testConfig.setProperty("android_custom_package", pkg);
    storeProperties(testConfigFile, testConfig, "SHARD Robolectric test config");

    InstalledApp installed = new InstalledApp(info, dir, baseApk, classesJar, profile);
    int dpi = Math.max(1, (int) Math.round(160.0 * installed.dpiScale()));
    int widthPx = Math.max(1, (int) Math.round(installed.widthDp() * dpi / 160.0));
    int heightPx = Math.max(1, (int) Math.round(installed.heightDp() * dpi / 160.0));
    writeRuntimeConfig(installed, widthPx, heightPx, dpi);

    if (info.nativeAbis() != null && !info.nativeAbis().isEmpty()) {
      out.println(
          "[install] warning: this APK ships native code for " + info.nativeAbis()
              + ". Native .so support (WinELF, Phase 3) is not implemented yet"
              + " - the app may fail when it loads native libraries.");
    }

    String displayLabel = (info.label() != null && !info.label().isBlank()) ? info.label() : pkg;
    String version = (info.versionName() != null && !info.versionName().isBlank())
        ? info.versionName() + " (" + info.versionCode() + ")"
        : String.valueOf(info.versionCode());
    out.println("[install] installed " + displayLabel + " (" + pkg + ")");
    out.println("[install]   version:  " + version);
    out.println("[install]   launcher: " + info.launcherActivity());

    return find(pkg).orElseThrow();
  }

  /** Cache dir of the DEX->JVM translation for an APK hash and the current converter version. */
  public static Path translatedDir(String sha) {
    return ShardHome.cacheDir().resolve(sha + "-d" + DexConverter.VERSION);
  }

  /** Re-translates the APK when the cache is missing (first run after a converter upgrade). */
  public static void ensureTranslated(InstalledApp app, java.io.PrintStream out) throws IOException {
    if (Files.isRegularFile(app.classesJar())) return;
    out.println("[install] translating DEX -> JVM bytecode (converter v" + DexConverter.VERSION + ")...");
    Files.createDirectories(app.classesJar().getParent());
    DexConverter.convert(app.apk(), app.classesJar(), out::println);
  }

  public static Optional<InstalledApp> find(String pkg) {
    if (pkg == null || pkg.isBlank()) {
      return Optional.empty();
    }
    Path dir = ShardHome.appDir(pkg);
    Path appPropsFile = dir.resolve("app.properties");
    if (!Files.isRegularFile(appPropsFile)) {
      return Optional.empty();
    }

    try {
      Properties appProps = loadProperties(appPropsFile);
      ApkInfo info = ApkInfo.fromProperties(appProps);
      Path apk = dir.resolve("base.apk");
      String sha = appProps.getProperty("sha256", "");
      Path classesJar = translatedDir(sha).resolve("classes.jar");

      Path profileFile = dir.resolve("profile.properties");
      Properties profile = Files.isRegularFile(profileFile)
          ? loadProperties(profileFile)
          : new Properties();

      return Optional.of(new InstalledApp(info, dir, apk, classesJar, profile));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  public static List<InstalledApp> list() {
    Path appsDir = ShardHome.appsDir();
    if (!Files.isDirectory(appsDir)) {
      return List.of();
    }

    List<InstalledApp> apps = new ArrayList<>();
    try (Stream<Path> entries = Files.list(appsDir)) {
      Iterator<Path> it = entries.iterator();
      while (it.hasNext()) {
        Path entry = it.next();
        if (Files.isDirectory(entry) && Files.isRegularFile(entry.resolve("app.properties"))) {
          find(entry.getFileName().toString()).ifPresent(apps::add);
        }
      }
    } catch (IOException e) {
      return List.of();
    }

    apps.sort(
        Comparator.comparing(AppStore::sortLabel, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(InstalledApp::pkg, String.CASE_INSENSITIVE_ORDER));
    return List.copyOf(apps);
  }

  public static void uninstall(String pkg, boolean keepData) throws IOException {
    Path dir = ShardHome.appDir(pkg);
    Path appPropsFile = dir.resolve("app.properties");
    if (!Files.isRegularFile(appPropsFile)) {
      throw new IOException("App is not installed: " + pkg);
    }

    if (!keepData) {
      deleteRecursively(dir);
      return;
    }

    try (Stream<Path> children = Files.list(dir)) {
      List<Path> toDelete = new ArrayList<>();
      Iterator<Path> it = children.iterator();
      while (it.hasNext()) {
        Path child = it.next();
        String name = child.getFileName().toString();
        if (!"data".equals(name) && !"profile.properties".equals(name)) {
          toDelete.add(child);
        }
      }
      for (Path path : toDelete) {
        deleteRecursively(path);
      }
    }
  }

  public static void saveProfile(InstalledApp app) throws IOException {
    Files.createDirectories(app.dir());
    Properties props = app.profile() != null ? app.profile() : new Properties();
    storeProperties(app.dir().resolve("profile.properties"), props, "SHARD app profile");
  }

  public static void writeRuntimeConfig(InstalledApp app, int widthPx, int heightPx, int dpi)
      throws IOException {
    int safeDpi = Math.max(1, dpi);
    int wDp = Math.max(1, (int) Math.round(widthPx * 160.0 / safeDpi));
    int hDp = Math.max(1, (int) Math.round(heightPx * 160.0 / safeDpi));

    Path roboProps = app.dir()
        .resolve("config")
        .resolve("dev")
        .resolve("shard")
        .resolve("host")
        .resolve("robolectric.properties");
    Files.createDirectories(roboProps.getParent());

    String content = "sdk=" + ShardHome.SDK + System.lineSeparator()
        + "qualifiers=w" + wDp + "dp-h" + hDp + "dp-" + safeDpi + "dpi" + System.lineSeparator()
        + "shadows=dev.shard.host.ShardSurfaceView,dev.shard.host.ShardSurface,dev.shard.web.ShardWebView" + System.lineSeparator();
    Files.writeString(roboProps, content, StandardCharsets.UTF_8);
  }

  private static String sortLabel(InstalledApp app) {
    String label = app.info().label();
    return (label != null && !label.isBlank()) ? label : app.pkg();
  }

  private static Properties defaultProfile() {
    Properties props = new Properties();
    props.setProperty("widthDp", Integer.toString(DEFAULT_WIDTH_DP));
    props.setProperty("heightDp", Integer.toString(DEFAULT_HEIGHT_DP));
    props.setProperty("dpiScale", Double.toString(DEFAULT_DPI_SCALE));
    props.setProperty("fps", Integer.toString(DEFAULT_FPS));
    props.setProperty("resize", DEFAULT_RESIZE);
    return props;
  }

  private static Properties loadProperties(Path file) throws IOException {
    Properties props = new Properties();
    try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      props.load(reader);
    }
    return props;
  }

  private static void storeProperties(Path file, Properties props, String comment)
      throws IOException {
    Path parent = file.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      props.store(writer, comment);
    }
  }

  private static void writeMarker(Path marker) throws IOException {
    Files.writeString(
        marker, ShardHome.ANDROID_ALL_SHA1 + System.lineSeparator(), StandardCharsets.UTF_8);
  }

  private static void moveReplacing(Path source, Path target) throws IOException {
    try {
      Files.move(
          source,
          target,
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static String digestHex(Path file, String algorithm) throws IOException {
    MessageDigest digest = newDigest(algorithm);
    byte[] buffer = new byte[HASH_BUFFER_SIZE];
    try (InputStream in = Files.newInputStream(file)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        digest.update(buffer, 0, read);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static MessageDigest newDigest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Missing digest algorithm: " + algorithm, e);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(root)) {
      paths = walk.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path p : paths) {
      Files.deleteIfExists(p);
    }
  }
}
