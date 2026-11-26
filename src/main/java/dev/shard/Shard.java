package dev.shard;

import dev.shard.apk.ApkInfo;
import dev.shard.desktop.WinShell;
import dev.shard.install.AppStore;
import dev.shard.launch.AppLauncher;

import javax.swing.JOptionPane;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;

public final class Shard {

    private static final String BANNER =
            "SHARD - run Android apps natively on Windows (no VM, no Hyper-V, no WSA)";

    private static final int EXIT_OK = 0;
    private static final int EXIT_USAGE = 1;
    private static final int EXIT_ERROR = 2;

    private Shard() {
    }

    public static void main(String[] args) {
        int code = EXIT_OK;
        boolean isOpen = args != null && args.length > 0 && "open".equalsIgnoreCase(args[0]);
        try {
            code = dispatch(args == null ? new String[0] : args);
        } catch (UsageException e) {
            System.err.println("Error: " + e.getMessage());
            if (isOpen) {
                showErrorDialog(e.getMessage());
            }
            code = EXIT_USAGE;
        } catch (Throwable t) {
            String msg = t.getMessage() != null && !t.getMessage().isBlank()
                    ? t.getMessage()
                    : t.getClass().getSimpleName();
            System.err.println("Error: " + msg);
            if (isDebug()) {
                t.printStackTrace(System.err);
            }
            if (isOpen) {
                showErrorDialog(msg);
            }
            code = EXIT_ERROR;
        }
        System.exit(code);
    }

    private static int dispatch(String[] args) throws Exception {
        if (args.length == 0) {
            printUsage();
            return EXIT_OK;
        }

        String cmd = args[0].toLowerCase(Locale.ROOT);
        switch (cmd) {
            case "help", "-h", "--help" -> {
                printUsage();
                return EXIT_OK;
            }
            case "install" -> {
                cmdInstall(args);
                return EXIT_OK;
            }
            case "run" -> {
                return cmdRun(args, false);
            }
            case "open" -> {
                cmdRun(args, true);
                return EXIT_OK;
            }
            case "list", "ls" -> {
                cmdList(args);
                return EXIT_OK;
            }
            case "info" -> {
                cmdInfo(args);
                return EXIT_OK;
            }
            case "uninstall", "rm" -> {
                cmdUninstall(args);
                return EXIT_OK;
            }
            case "shortcut" -> {
                cmdShortcut(args);
                return EXIT_OK;
            }
            case "assoc" -> {
                cmdAssoc(args);
                return EXIT_OK;
            }
            case "logcat", "logs" -> {
                cmdLogcat(args);
                return EXIT_OK;
            }
            case "setup" -> {
                cmdSetup(args);
                return EXIT_OK;
            }
            case "doctor" -> {
                cmdDoctor(args);
                return EXIT_OK;
            }
            default -> throw new UsageException("Unknown command: " + args[0] + ". Run 'shard help' for usage.");
        }
    }

    private static void cmdInstall(String[] args) throws IOException {
        String apkArg = null;
        boolean shortcut = false;

        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if ("--shortcut".equals(a)) {
                shortcut = true;
            } else if (a.startsWith("-")) {
                throw new UsageException("Unknown option for install: " + a);
            } else if (apkArg == null) {
                apkArg = a;
            } else {
                throw new UsageException("Unexpected argument: " + a);
            }
        }

        if (apkArg == null) {
            throw new UsageException("Usage: shard install <file.apk> [--shortcut]");
        }

        Path apkPath = Path.of(apkArg).toAbsolutePath().normalize();
        if (!Files.isRegularFile(apkPath)) {
            throw new IOException("APK file not found: " + apkPath);
        }

        AppStore.ensureFramework(System.out);
        AppStore.InstalledApp app = AppStore.install(apkPath, System.out);
        String label = displayLabel(app.info());
        System.out.println("Installed " + label + " (" + app.pkg() + ") -> " + app.dir());

        if (shortcut) {
            Path ico = app.dir().resolve("icon.ico");
            WinShell.createShortcut(app.pkg(), label, ico);
            Path lnk = WinShell.startMenuDir().resolve(sanitizeShortcutName(label) + ".lnk");
            System.out.println("Shortcut created: " + lnk);
        }
    }

    /** Returns the app's exit code with --wait (0 = clean exit, 3 = app crashed), else 0. */
    private static int cmdRun(String[] args, boolean openMode) throws IOException, InterruptedException {
        String target = null;
        boolean console = false;
        boolean waitForExit = false;
        Integer widthDp = null;
        Integer heightDp = null;
        Double dpiScale = null;

        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (openMode && a.startsWith("-")) {
                throw new UsageException("Unknown option for open: " + a);
            }
            switch (a) {
                case "--console" -> console = true;
                case "--wait" -> waitForExit = true;
                case "--size" -> {
                    if (i + 1 >= args.length) {
                        throw new UsageException("--size requires WxH (e.g. 450x900)");
                    }
                    int[] wh = parseSize(args[++i]);
                    widthDp = wh[0];
                    heightDp = wh[1];
                }
                case "--dpi-scale" -> {
                    if (i + 1 >= args.length) {
                        throw new UsageException("--dpi-scale requires a positive number (e.g. 1.5)");
                    }
                    dpiScale = parsePositiveDouble(args[++i], "--dpi-scale");
                }
                default -> {
                    if (a.startsWith("-")) {
                        throw new UsageException("Unknown option for run: " + a);
                    }
                    if (target == null) {
                        target = a;
                    } else {
                        throw new UsageException("Unexpected argument: " + a);
                    }
                }
            }
        }

        if (target == null) {
            throw new UsageException(openMode
                    ? "Usage: shard open <file.apk>"
                    : "Usage: shard run <pkg|file.apk> [--console] [--wait] [--size WxH] [--dpi-scale F]");
        }

        if (openMode) {
            console = false;
        }

        AppStore.ensureFramework(System.out);

        AppStore.InstalledApp app;
        Path maybeFile = Path.of(target);
        if (target.toLowerCase(Locale.ROOT).endsWith(".apk") && Files.isRegularFile(maybeFile)) {
            Path apkPath = maybeFile.toAbsolutePath().normalize();
            ApkInfo info = ApkInfo.read(apkPath);
            Optional<AppStore.InstalledApp> existing = AppStore.find(info.packageName());
            boolean needsInstall = true;
            if (existing.isPresent()) {
                String installedSha = readInstalledSha256(existing.get());
                String fileSha = AppStore.sha256(apkPath);
                if (installedSha != null && installedSha.equalsIgnoreCase(fileSha)) {
                    needsInstall = false;
                }
            }
            if (needsInstall) {
                app = AppStore.install(apkPath, System.out);
            } else {
                app = existing.get();
            }
        } else {
            if (openMode) {
                throw new IOException("APK file not found: " + maybeFile.toAbsolutePath().normalize());
            }
            app = AppStore.find(target)
                    .orElseThrow(() -> new IOException("App not installed"));
        }

        AppLauncher.Options options = new AppLauncher.Options(console, waitForExit, widthDp, heightDp, dpiScale);
        Process proc = AppLauncher.launch(app, options);
        if (waitForExit && proc != null) {
            return proc.waitFor();
        }
        return EXIT_OK;
    }

    private static void cmdList(String[] args) {
        if (args.length > 1) {
            throw new UsageException("Usage: shard list");
        }
        List<AppStore.InstalledApp> apps = AppStore.list();
        if (apps.isEmpty()) {
            System.out.println("No apps installed.");
            return;
        }

        String fmt = "%-24s %-34s %-16s %10s  %s%n";
        System.out.printf(fmt, "LABEL", "PACKAGE", "VERSION", "SIZE", "NATIVE");
        System.out.printf(fmt,
                "-".repeat(24), "-".repeat(34), "-".repeat(16), "-".repeat(10), "-".repeat(12));

        for (AppStore.InstalledApp app : apps) {
            ApkInfo info = app.info();
            String label = truncate(displayLabel(info), 24);
            String pkg = truncate(info.packageName(), 34);
            String ver = truncate(formatVersion(info), 16);
            String size = formatBytes(fileSize(app.apk()));
            String nativeFlag = (info.nativeAbis() != null && !info.nativeAbis().isEmpty())
                    ? String.join(",", info.nativeAbis())
                    : "none";
            System.out.printf(fmt, label, pkg, ver, size, nativeFlag);
        }
    }

    private static void cmdInfo(String[] args) throws IOException {
        if (args.length != 2) {
            throw new UsageException("Usage: shard info <pkg|file.apk>");
        }
        String target = args[1];
        Path maybeFile = Path.of(target);
        ApkInfo info;
        Optional<AppStore.InstalledApp> installed;

        if (target.toLowerCase(Locale.ROOT).endsWith(".apk") && Files.isRegularFile(maybeFile)) {
            info = ApkInfo.read(maybeFile.toAbsolutePath().normalize());
            installed = AppStore.find(info.packageName());
        } else {
            installed = AppStore.find(target);
            if (installed.isEmpty()) {
                throw new IOException("App not installed and file not found: " + target);
            }
            info = installed.get().info();
        }

        printApkSummary(info);
        if (installed.isPresent()) {
            AppStore.InstalledApp app = installed.get();
            System.out.println();
            System.out.println("Install dir : " + app.dir());
            System.out.println("APK size    : " + formatBytes(fileSize(app.apk())));
            System.out.println("Profile     : "
                    + app.widthDp() + "x" + app.heightDp() + "dp"
                    + ", dpiScale=" + app.dpiScale()
                    + ", fps=" + app.fps()
                    + ", resize=" + app.resize());
        }
    }

    private static void cmdUninstall(String[] args) throws IOException {
        String pkg = null;
        boolean keepData = false;

        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if ("--keep-data".equals(a)) {
                keepData = true;
            } else if (a.startsWith("-")) {
                throw new UsageException("Unknown option for uninstall: " + a);
            } else if (pkg == null) {
                pkg = a;
            } else {
                throw new UsageException("Unexpected argument: " + a);
            }
        }

        if (pkg == null) {
            throw new UsageException("Usage: shard uninstall <pkg> [--keep-data]");
        }

        Optional<AppStore.InstalledApp> existing = AppStore.find(pkg);
        if (existing.isEmpty()) {
            throw new IOException("App not installed: " + pkg);
        }

        String label = displayLabel(existing.get().info());
        AppStore.uninstall(pkg, keepData);
        try {
            WinShell.removeShortcut(label);
        } catch (Exception ignored) {
        }
        System.out.println("Uninstalled " + pkg + (keepData ? " (data kept)" : ""));
    }

    private static void cmdShortcut(String[] args) throws IOException {
        if (args.length != 2) {
            throw new UsageException("Usage: shard shortcut <pkg>");
        }
        String pkg = args[1];
        AppStore.InstalledApp app = AppStore.find(pkg)
                .orElseThrow(() -> new IOException("App not installed"));
        String label = displayLabel(app.info());
        Path ico = app.dir().resolve("icon.ico");
        WinShell.createShortcut(app.pkg(), label, ico);
        Path lnk = WinShell.startMenuDir().resolve(sanitizeShortcutName(label) + ".lnk");
        System.out.println("Shortcut created: " + lnk);
    }

    private static void cmdAssoc(String[] args) throws IOException {
        boolean remove = false;
        for (int i = 1; i < args.length; i++) {
            if ("--remove".equals(args[i])) {
                remove = true;
            } else {
                throw new UsageException("Usage: shard assoc [--remove]");
            }
        }
        if (remove) {
            WinShell.unregisterApkAssociation();
            System.out.println("Removed .apk file association.");
        } else {
            WinShell.registerApkAssociation();
            System.out.println("Registered .apk file association with SHARD.");
        }
    }

    private static void cmdLogcat(String[] args) throws IOException, InterruptedException {
        String pkg = null;
        boolean follow = false;

        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if ("-f".equals(a) || "--follow".equals(a)) {
                follow = true;
            } else if (a.startsWith("-")) {
                throw new UsageException("Unknown option for logcat: " + a);
            } else if (pkg == null) {
                pkg = a;
            } else {
                throw new UsageException("Unexpected argument: " + a);
            }
        }

        if (pkg == null) {
            throw new UsageException("Usage: shard logcat <pkg> [-f]");
        }

        AppStore.InstalledApp app = AppStore.find(pkg)
                .orElseThrow(() -> new IOException("App not installed"));
        Path logFile = app.dir().resolve("logs").resolve("last.log");

        if (!Files.exists(logFile)) {
            if (!follow) {
                throw new IOException("Log file not found: " + logFile);
            }
            System.err.println("Waiting for log file: " + logFile);
            while (!Files.exists(logFile)) {
                Thread.sleep(300L);
            }
        }

        long offset = 0L;
        byte[] buf = new byte[8192];
        while (true) {
            if (Files.exists(logFile)) {
                long len = Files.size(logFile);
                if (len < offset) {
                    offset = 0L;
                }
                if (len > offset) {
                    try (RandomAccessFile raf = new RandomAccessFile(logFile.toFile(), "r")) {
                        raf.seek(offset);
                        int n;
                        while ((n = raf.read(buf)) != -1) {
                            System.out.write(buf, 0, n);
                            offset += n;
                        }
                        System.out.flush();
                    }
                }
            }
            if (!follow) {
                break;
            }
            Thread.sleep(300L);
        }
    }

    private static void cmdSetup(String[] args) throws IOException {
        if (args.length > 1) {
            throw new UsageException("Usage: shard setup");
        }
        AppStore.ensureFramework(System.out);
        System.out.println("Setup complete.");
    }

    private static void cmdDoctor(String[] args) {
        if (args.length > 1) {
            throw new UsageException("Usage: shard doctor");
        }
        String javaVersion = System.getProperty("java.version", "unknown");
        String javaVendor = System.getProperty("java.vendor", "unknown");
        String javaHome = System.getProperty("java.home", "unknown");
        Path shardHome = ShardHome.home();
        Path frameworkJar = ShardHome.depsDir().resolve(ShardHome.ANDROID_ALL_JAR);
        boolean fwPresent = Files.isRegularFile(frameworkJar);
        long fwSize = fwPresent ? fileSize(frameworkJar) : 0L;
        double scale = AppLauncher.windowsScale();
        int appCount = AppStore.list().size();

        System.out.println(BANNER);
        System.out.println();
        System.out.println("Java version   : " + javaVersion + " (" + javaVendor + ")");
        System.out.println("Java home      : " + javaHome);
        System.out.println("SHARD home     : " + shardHome);
        System.out.println("Framework JAR  : " + (fwPresent
                ? "present (" + formatBytes(fwSize) + ") - " + frameworkJar
                : "missing - " + frameworkJar + " (run 'shard setup')"));
        System.out.printf(Locale.ROOT, "Windows scale  : %.2fx (%d%%)%n", scale, Math.round(scale * 100.0));
        System.out.println("Installed apps : " + appCount);
    }

    private static void printApkSummary(ApkInfo info) {
        System.out.println("Label       : " + displayLabel(info));
        System.out.println("Package     : " + info.packageName());
        System.out.println("Version     : " + formatVersion(info));
        System.out.println("SDK         : min=" + info.minSdk() + ", target=" + info.targetSdk());
        System.out.println("Application : " + (info.applicationClass() != null ? info.applicationClass() : "(default)"));
        System.out.println("Launcher    : " + (info.launcherActivity() != null ? info.launcherActivity() : "(none)"));
        System.out.println("Activities  : " + (info.activities() != null ? info.activities().size() : 0));
        System.out.println("Native ABIs : " + (info.nativeAbis() != null && !info.nativeAbis().isEmpty()
                ? String.join(", ", info.nativeAbis())
                : "none"));
    }

    private static void printUsage() {
        System.out.println(BANNER);
        System.out.println();
        System.out.println("Usage:");
        System.out.println("  shard install <file.apk> [--shortcut]");
        System.out.println("  shard run <pkg|file.apk> [--console] [--wait] [--size WxH] [--dpi-scale F]");
        System.out.println("  shard open <file.apk>");
        System.out.println("  shard list");
        System.out.println("  shard info <pkg|file.apk>");
        System.out.println("  shard uninstall <pkg> [--keep-data]");
        System.out.println("  shard shortcut <pkg>");
        System.out.println("  shard assoc [--remove]");
        System.out.println("  shard logcat <pkg> [-f]");
        System.out.println("  shard setup");
        System.out.println("  shard doctor");
        System.out.println("  shard help");
    }

    private static String readInstalledSha256(AppStore.InstalledApp app) {
        Path propsFile = app.dir().resolve("app.properties");
        if (!Files.isRegularFile(propsFile)) {
            return null;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(propsFile)) {
            p.load(in);
            return p.getProperty("sha256");
        } catch (IOException e) {
            return null;
        }
    }

    private static int[] parseSize(String value) {
        int x = value.toLowerCase(Locale.ROOT).indexOf('x');
        if (x <= 0 || x >= value.length() - 1) {
            throw new UsageException("Invalid --size '" + value + "'. Expected WxH (e.g. 450x900).");
        }
        try {
            int w = Integer.parseInt(value.substring(0, x).trim());
            int h = Integer.parseInt(value.substring(x + 1).trim());
            if (w <= 0 || h <= 0) {
                throw new UsageException("--size width and height must be positive.");
            }
            return new int[]{w, h};
        } catch (NumberFormatException e) {
            throw new UsageException("Invalid --size '" + value + "'. Expected WxH (e.g. 450x900).");
        }
    }

    private static double parsePositiveDouble(String value, String flag) {
        try {
            double d = Double.parseDouble(value);
            if (!Double.isFinite(d) || d <= 0.0) {
                throw new UsageException(flag + " must be a positive number.");
            }
            return d;
        } catch (NumberFormatException e) {
            throw new UsageException("Invalid " + flag + " value: " + value);
        }
    }

    private static String displayLabel(ApkInfo info) {
        String label = info.label();
        if (label == null || label.isBlank() || label.startsWith("@0x")) {
            return info.packageName();
        }
        return label;
    }

    private static String formatVersion(ApkInfo info) {
        String name = info.versionName();
        if (name == null || name.isBlank()) {
            return String.valueOf(info.versionCode());
        }
        return name + " (" + info.versionCode() + ")";
    }

    private static long fileSize(Path path) {
        if (path == null) {
            return 0L;
        }
        try {
            return Files.isRegularFile(path) ? Files.size(path) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, Math.max(0, max - 1)) + "~";
    }

    private static String sanitizeShortcutName(String label) {
        return label.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    private static boolean isDebug() {
        String v = System.getenv("SHARD_DEBUG");
        return v != null && !v.isBlank() && !"0".equals(v) && !"false".equalsIgnoreCase(v);
    }

    private static void showErrorDialog(String message) {
        try {
            JOptionPane.showMessageDialog(null, message, "SHARD Error", JOptionPane.ERROR_MESSAGE);
        } catch (Throwable ignored) {
        }
    }

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
