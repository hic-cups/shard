package dev.shard.desktop;

import com.sun.jna.platform.win32.Shell32;
import com.sun.jna.platform.win32.WinDef;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Windows desktop shell integration for SHARD: ICO generation, Start Menu shortcuts,
 * and .apk file association in HKCU.
 *
 * <p>Outer-world class (also callable from inside the sandbox); uses only JDK and JNA APIs.
 */
public final class WinShell {

  private static final int[] ICO_SIZES = {256, 64, 48, 32, 24, 16};
  private static final long PROCESS_TIMEOUT_SECONDS = 60L;
  private static final String PROG_ID = "Shard.apk";
  private static final String KEY_EXT = "HKCU\\Software\\Classes\\.apk";
  private static final String KEY_PROG = "HKCU\\Software\\Classes\\" + PROG_ID;
  private static final Pattern INVALID_FILENAME_CHARS = Pattern.compile("[\\\\/:*?\"<>|]");
  private static final Pattern REG_DEFAULT_VALUE = Pattern.compile("\\(Default\\)\\s+REG_\\w+\\s+(.*)");

  private WinShell() {}

  /**
   * Converts a PNG image into a multi-resolution Windows ICO file containing
   * 256, 64, 48, 32, 24, and 16 px PNG-encoded frames. Written atomically.
   */
  public static void writeIco(Path png, Path ico) throws IOException {
    Objects.requireNonNull(png, "png");
    Objects.requireNonNull(ico, "ico");

    BufferedImage src = ImageIO.read(png.toFile());
    if (src == null) {
      throw new IOException("Unable to decode PNG image: " + png);
    }

    byte[][] payloads = new byte[ICO_SIZES.length][];
    for (int i = 0; i < ICO_SIZES.length; i++) {
      int size = ICO_SIZES[i];
      BufferedImage scaled = scaleCentered(src, size);
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      if (!ImageIO.write(scaled, "png", baos)) {
        throw new IOException("No PNG ImageWriter available");
      }
      payloads[i] = baos.toByteArray();
    }

    int count = ICO_SIZES.length;
    int headerSize = 6 + (16 * count);
    int totalSize = headerSize;
    for (byte[] payload : payloads) {
      totalSize += payload.length;
    }

    ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);

    // ICONDIR: idReserved (0), idType (1 = ICO), idCount
    buf.putShort((short) 0);
    buf.putShort((short) 1);
    buf.putShort((short) count);

    // ICONDIRENTRY per image
    int offset = headerSize;
    for (int i = 0; i < count; i++) {
      int size = ICO_SIZES[i];
      byte dim = (size == 256) ? 0 : (byte) size;
      buf.put(dim);                  // bWidth (0 means 256)
      buf.put(dim);                  // bHeight (0 means 256)
      buf.put((byte) 0);             // bColorCount
      buf.put((byte) 0);             // bReserved
      buf.putShort((short) 1);       // wPlanes
      buf.putShort((short) 32);      // wBitCount
      buf.putInt(payloads[i].length); // dwBytesInRes
      buf.putInt(offset);            // dwImageOffset
      offset += payloads[i].length;
    }

    // PNG payloads
    for (byte[] payload : payloads) {
      buf.put(payload);
    }

    Path parent = ico.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), "shard-ico-", ".tmp");
    try {
      Files.write(tmp, buf.array());
      try {
        Files.move(tmp, ico, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, ico, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // Best-effort cleanup
      }
      throw e;
    }
  }

  /**
   * Returns the Start Menu folder used for SHARD app shortcuts.
   */
  public static Path startMenuDir() {
    String appData = System.getenv("APPDATA");
    if (appData == null || appData.isBlank()) {
      return Path.of(System.getProperty("user.home"), "AppData", "Roaming",
          "Microsoft", "Windows", "Start Menu", "Programs", "SHARD");
    }
    return Path.of(appData, "Microsoft", "Windows", "Start Menu", "Programs", "SHARD");
  }

  /**
   * Creates or updates a Start Menu shortcut (.lnk) for the given Android package.
   */
  public static void createShortcut(String pkg, String label, Path ico) throws IOException {
    Objects.requireNonNull(pkg, "pkg");
    String displayLabel = (label == null || label.isBlank()) ? pkg : label;
    String safeName = sanitizeFileName(displayLabel, pkg);

    Path menuDir = startMenuDir();
    Files.createDirectories(menuDir);
    Path lnk = menuDir.resolve(safeName + ".lnk").toAbsolutePath();

    List<String> cmd = launcherCommand("run", pkg);
    String javaw = cmd.get(0);
    String cp = cmd.get(2);
    String arguments = "-cp \"" + cp + "\" dev.shard.Shard run " + pkg;
    String workDir = System.getProperty("user.home");
    String iconLoc = (ico != null ? ico.toAbsolutePath().toString() : javaw) + ",0";
    String description = displayLabel + " (Android app via SHARD)";

    String script = String.join("; ",
        "$ws = New-Object -ComObject WScript.Shell",
        "$sc = $ws.CreateShortcut(" + psQuote(lnk.toString()) + ")",
        "$sc.TargetPath = " + psQuote(javaw),
        "$sc.Arguments = " + psQuote(arguments),
        "$sc.WorkingDirectory = " + psQuote(workDir),
        "$sc.IconLocation = " + psQuote(iconLoc),
        "$sc.Description = " + psQuote(description),
        "$sc.Save()"
    );

    run(List.of(
        "powershell.exe",
        "-NoProfile",
        "-NonInteractive",
        "-ExecutionPolicy", "Bypass",
        "-Command", script
    ));
  }

  /**
   * Removes the Start Menu shortcut (.lnk) for the given app label, if it exists.
   */
  public static void removeShortcut(String label) throws IOException {
    if (label == null || label.isBlank()) {
      return;
    }
    String safeName = sanitizeFileName(label, "");
    if (safeName.isEmpty()) {
      return;
    }
    Path lnk = startMenuDir().resolve(safeName + ".lnk");
    Files.deleteIfExists(lnk);
  }

  /**
   * Registers the .apk file extension in HKCU to open with SHARD.
   */
  public static void registerApkAssociation() throws IOException {
    List<String> cmd = launcherCommand("open", "%1");
    String javaw = cmd.get(0);
    String cp = cmd.get(2);
    String openCommand = "\"" + javaw + "\" -cp \"" + cp + "\" dev.shard.Shard open \"%1\"";

    run(List.of("reg", "add", KEY_EXT, "/ve", "/d", PROG_ID, "/f"));
    run(List.of("reg", "add", KEY_PROG, "/ve", "/d", "Android package (SHARD)", "/f"));
    run(List.of("reg", "add", KEY_PROG + "\\DefaultIcon", "/ve", "/d", javaw + ",0", "/f"));
    run(List.of("reg", "add", KEY_PROG + "\\shell\\open\\command", "/ve", "/d", openCommand, "/f"));

    notifyShellAssocChanged();
  }

  /**
   * Unregisters the SHARD .apk file association from HKCU. Leaves .apk intact if it
   * currently points to another handler.
   */
  public static void unregisterApkAssociation() throws IOException {
    // Delete Shard.apk ProgID tree; ignore failure if already absent
    runAllowFail(List.of("reg", "delete", KEY_PROG, "/f"));

    // Only delete .apk default value if it currently equals Shard.apk
    ProcessResult query = runAllowFail(List.of("reg", "query", KEY_EXT, "/ve"));
    if (query.exitCode == 0 && isApkAssociatedWithShard(query.output)) {
      runAllowFail(List.of("reg", "delete", KEY_EXT, "/ve", "/f"));
    }

    notifyShellAssocChanged();
  }

  /**
   * Builds the base launcher command: [javawExe, "-cp", classpath, "dev.shard.Shard", subcommand...].
   */
  private static List<String> launcherCommand(String... subcommand) {
    String javaw = Path.of(System.getProperty("java.home"), "bin", "javaw.exe")
        .toAbsolutePath()
        .toString();
    String cp = resolveClasspath();

    List<String> cmd = new ArrayList<>(4 + subcommand.length);
    cmd.add(javaw);
    cmd.add("-cp");
    cmd.add(cp);
    cmd.add("dev.shard.Shard");
    for (String arg : subcommand) {
      cmd.add(arg);
    }
    return cmd;
  }

  /**
   * Resolves the runtime classpath:
   * 1) shard.libdir system property + "\*" if non-empty,
   * 2) parent directory of the JAR containing WinShell + "\*",
   * 3) java.class.path fallback for dev/exploded builds.
   */
  private static String resolveClasspath() {
    String libDirProp = System.getProperty("shard.libdir");
    if (libDirProp != null && !libDirProp.isBlank()) {
      return Path.of(libDirProp).toAbsolutePath().toString() + "\\*";
    }

    try {
      CodeSource cs = WinShell.class.getProtectionDomain().getCodeSource();
      if (cs != null && cs.getLocation() != null) {
        URI uri = cs.getLocation().toURI();
        Path loc = Path.of(uri).toAbsolutePath();
        if (Files.isRegularFile(loc) && loc.getFileName().toString().toLowerCase().endsWith(".jar")) {
          Path parent = loc.getParent();
          if (parent != null) {
            return parent.toString() + "\\*";
          }
        }
      }
    } catch (Exception ignored) {
      // Fall through to java.class.path
    }

    String cp = System.getProperty("java.class.path");
    return cp != null ? cp : "";
  }

  /**
   * Scales an image to fit inside a transparent size x size square while preserving aspect ratio.
   */
  private static BufferedImage scaleCentered(BufferedImage src, int size) {
    BufferedImage dst = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = dst.createGraphics();
    try {
      g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

      int srcW = src.getWidth();
      int srcH = src.getHeight();
      double scale = Math.min((double) size / srcW, (double) size / srcH);
      int drawW = Math.max(1, (int) Math.round(srcW * scale));
      int drawH = Math.max(1, (int) Math.round(srcH * scale));
      int x = (size - drawW) / 2;
      int y = (size - drawH) / 2;

      g.drawImage(src, x, y, drawW, drawH, null);
    } finally {
      g.dispose();
    }
    return dst;
  }

  /**
   * Strips characters illegal in Windows file names.
   */
  private static String sanitizeFileName(String label, String fallback) {
    String cleaned = INVALID_FILENAME_CHARS.matcher(label).replaceAll("").trim();
    // Windows also disallows trailing dots/spaces in file names
    while (cleaned.endsWith(".") || cleaned.endsWith(" ")) {
      cleaned = cleaned.substring(0, cleaned.length() - 1);
    }
    return cleaned.isEmpty() ? fallback : cleaned;
  }

  /**
   * Wraps a string as a PowerShell single-quoted literal with single quotes doubled.
   */
  private static String psQuote(String value) {
    return "'" + value.replace("'", "''") + "'";
  }

  /**
   * Checks whether `reg query` output shows the default value is Shard.apk.
   */
  private static boolean isApkAssociatedWithShard(String regQueryOutput) {
    if (regQueryOutput == null) {
      return false;
    }
    for (String line : regQueryOutput.split("\\R")) {
      Matcher m = REG_DEFAULT_VALUE.matcher(line);
      if (m.find() && PROG_ID.equals(m.group(1).trim())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Notifies Windows Explorer that file associations have changed (SHCNE_ASSOCCHANGED).
   */
  /** Minimal JNA binding (jna-platform's Shell32 does not map SHChangeNotify). */
  private interface ShellNotify extends com.sun.jna.win32.StdCallLibrary {
    ShellNotify I = com.sun.jna.Native.load("shell32", ShellNotify.class);
    void SHChangeNotify(int wEventId, int uFlags, com.sun.jna.Pointer dwItem1, com.sun.jna.Pointer dwItem2);
  }

  private static void notifyShellAssocChanged() {
    try {
      ShellNotify.I.SHChangeNotify(0x08000000, 0, null, null);
    } catch (Throwable ignored) {
      // Ignore failures when Shell32 is unavailable
    }
  }

  /**
   * Executes an external command with a 60-second timeout, throwing IOException on non-zero exit.
   */
  private static String run(List<String> cmd) throws IOException {
    ProcessResult res = runAllowFail(cmd);
    if (res.exitCode != 0) {
      throw new IOException("Command failed (exit " + res.exitCode + "): " + cmd
          + (res.output.isBlank() ? "" : "\n" + res.output.trim()));
    }
    return res.output;
  }

  /**
   * Executes an external command with a 60-second timeout and returns exit code + merged output.
   */
  private static ProcessResult runAllowFail(List<String> cmd) throws IOException {
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    Process p = pb.start();

    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    Thread reader = Thread.ofVirtual().start(() -> {
      try (var in = p.getInputStream()) {
        in.transferTo(baos);
      } catch (IOException ignored) {
        // Stream closed on destroy
      }
    });

    boolean finished;
    try {
      finished = p.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      p.destroyForcibly();
      throw new IOException("Interrupted waiting for command: " + cmd, e);
    }

    if (!finished) {
      p.destroyForcibly();
      throw new IOException("Command timed out after " + PROCESS_TIMEOUT_SECONDS + "s: " + cmd);
    }

    try {
      reader.join(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    String output = baos.toString(StandardCharsets.UTF_8);
    return new ProcessResult(p.exitValue(), output);
  }

  private record ProcessResult(int exitCode, String output) {}
}
