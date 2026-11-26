package dev.shard.apk;

import dev.shard.ShardHome;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Metadata extracted from an Android APK (outer world, no android.* references).
 */
public record ApkInfo(
    String packageName,
    long versionCode,
    String versionName,
    int minSdk,
    int targetSdk,
    String label,
    String applicationClass,
    String launcherActivity,
    String iconRef,
    List<String> nativeAbis,
    List<String> activities,
    String textManifest) {

  private static final String ACTION_MAIN = "android.intent.action.MAIN";
  private static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";
  private static final String CATEGORY_LEANBACK_LAUNCHER =
      "android.intent.category.LEANBACK_LAUNCHER";

  public ApkInfo {
    nativeAbis = nativeAbis == null ? List.of() : List.copyOf(nativeAbis);
    activities = activities == null ? List.of() : List.copyOf(activities);
  }

  public static ApkInfo read(Path apk) throws IOException {
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      ZipEntry manifestEntry = zip.getEntry("AndroidManifest.xml");
      if (manifestEntry == null) {
        throw new IOException("Not an APK: missing AndroidManifest.xml in " + apk);
      }

      byte[] manifestBytes = readEntry(zip, manifestEntry);
      AxmlParser.Element manifest = AxmlParser.parse(manifestBytes);

      ArscParser arsc = null;
      ZipEntry arscEntry = zip.getEntry("resources.arsc");
      if (arscEntry != null) {
        try {
          arsc = ArscParser.parse(readEntry(zip, arscEntry));
        } catch (Exception ignored) {
          arsc = null;
        }
      }

      String packageName = manifest.attr("package");
      if (packageName == null || packageName.isBlank()) {
        throw new IOException("Not an APK: missing package attribute in " + apk);
      }

      long versionCode = parseLong(manifest.attr("android:versionCode"), 0L);
      String versionName = resolveStringAttr(manifest, "android:versionName", arsc);

      AxmlParser.Element usesSdk = manifest.child("uses-sdk");
      int minSdk = usesSdk != null ? (int) parseLong(usesSdk.attr("android:minSdkVersion"), 1L) : 1;
      int targetSdk =
          usesSdk != null
              ? (int) parseLong(usesSdk.attr("android:targetSdkVersion"), minSdk)
              : minSdk;

      AxmlParser.Element app = manifest.child("application");
      String applicationClass = null;
      String label = null;
      String iconRef = null;
      List<String> activities = new ArrayList<>();
      String launcherActivity = null;

      if (app != null) {
        applicationClass = resolveClassName(packageName, app.attr("android:name"));

        Integer labelRef = app.refs.get("android:label");
        if (labelRef != null) {
          if (arsc != null) {
            label = arsc.getString(labelRef);
          }
        } else {
          label = app.attr("android:label");
        }
        if (label == null || label.isBlank()) {
          label = packageName;
        }

        Integer iconResId = app.refs.get("android:icon");
        if (iconResId == null) {
          iconResId = app.refs.get("android:roundIcon");
        }
        if (iconResId != null) {
          iconRef = String.format("@0x%08x", iconResId);
        }

        for (AxmlParser.Element act : app.children("activity")) {
          String fqcn = resolveClassName(packageName, act.attr("android:name"));
          if (fqcn != null) {
            activities.add(fqcn);
          }
        }

        launcherActivity = findLauncherActivity(app, packageName);
      } else {
        label = packageName;
      }

      List<String> nativeAbis = scanNativeAbis(zip);

      int effectiveMinSdk = Math.min(minSdk, ShardHome.SDK);
      int effectiveTargetSdk = Math.min(targetSdk, ShardHome.SDK);

      if (usesSdk != null) {
        usesSdk.attrs.put("android:minSdkVersion", Integer.toString(effectiveMinSdk));
        usesSdk.attrs.put("android:targetSdkVersion", Integer.toString(effectiveTargetSdk));
        usesSdk.refs.remove("android:minSdkVersion");
        usesSdk.refs.remove("android:targetSdkVersion");
      }
      if (app != null && applicationClass != null) {
        app.attrs.put("android:name", applicationClass);
        app.refs.remove("android:name");
      }

      String textManifest = AxmlParser.toXml(manifest, true);
      if (usesSdk == null) {
        textManifest = insertUsesSdk(textManifest, effectiveMinSdk, effectiveTargetSdk);
      }

      return new ApkInfo(
          packageName,
          versionCode,
          versionName,
          minSdk,
          targetSdk,
          label,
          applicationClass,
          launcherActivity,
          iconRef,
          nativeAbis,
          activities,
          textManifest);
    }
  }

  public Properties toProperties() {
    Properties p = new Properties();
    putIfNonNull(p, "pkg", packageName);
    p.setProperty("versionCode", Long.toString(versionCode));
    putIfNonNull(p, "versionName", versionName);
    p.setProperty("minSdk", Integer.toString(minSdk));
    p.setProperty("targetSdk", Integer.toString(targetSdk));
    putIfNonNull(p, "label", label);
    putIfNonNull(p, "applicationClass", applicationClass);
    putIfNonNull(p, "launcherActivity", launcherActivity);
    putIfNonNull(p, "iconRef", iconRef);
    p.setProperty("nativeAbis", String.join(",", nativeAbis));
    p.setProperty("activities", String.join(",", activities));
    return p;
  }

  public static ApkInfo fromProperties(Properties p) {
    String pkg = p.getProperty("pkg");
    long versionCode = parseLong(p.getProperty("versionCode"), 0L);
    String versionName = p.getProperty("versionName");
    int minSdk = (int) parseLong(p.getProperty("minSdk"), 1L);
    int targetSdk = (int) parseLong(p.getProperty("targetSdk"), minSdk);
    String label = p.getProperty("label");
    String applicationClass = p.getProperty("applicationClass");
    String launcherActivity = p.getProperty("launcherActivity");
    String iconRef = p.getProperty("iconRef");
    List<String> nativeAbis = splitCsv(p.getProperty("nativeAbis"));
    List<String> activities = splitCsv(p.getProperty("activities"));
    return new ApkInfo(
        pkg,
        versionCode,
        versionName,
        minSdk,
        targetSdk,
        label,
        applicationClass,
        launcherActivity,
        iconRef,
        nativeAbis,
        activities,
        "");
  }

  public boolean hasNativeCode() {
    return !nativeAbis.isEmpty();
  }

  public String summary() {
    StringBuilder sb = new StringBuilder();
    sb.append("Package:     ").append(packageName).append('\n');
    sb.append("Label:       ").append(label != null ? label : packageName).append('\n');
    sb.append("Version:     ")
        .append(versionName != null ? versionName : "?")
        .append(" (")
        .append(versionCode)
        .append(")\n");
    sb.append("SDK:         min=").append(minSdk).append(", target=").append(targetSdk).append('\n');
    sb.append("Launcher:    ").append(launcherActivity != null ? launcherActivity : "<none>").append('\n');
    if (applicationClass != null) {
      sb.append("Application: ").append(applicationClass).append('\n');
    }
    sb.append("Activities:  ").append(activities.size()).append('\n');
    sb.append("Native ABIs: ").append(nativeAbis.isEmpty() ? "none" : String.join(", ", nativeAbis));
    return sb.toString();
  }

  private static String findLauncherActivity(AxmlParser.Element app, String packageName) {
    String enabledLauncher = null;
    String disabledLauncher = null;
    String enabledLeanback = null;
    String disabledLeanback = null;

    for (AxmlParser.Element child : app.children) {
      boolean isActivity = "activity".equals(child.name);
      boolean isAlias = "activity-alias".equals(child.name);
      if (!isActivity && !isAlias) {
        continue;
      }

      boolean hasLauncher = false;
      boolean hasLeanback = false;
      for (AxmlParser.Element filter : child.children("intent-filter")) {
        boolean hasMain = false;
        for (AxmlParser.Element action : filter.children("action")) {
          if (ACTION_MAIN.equals(action.attr("android:name"))) {
            hasMain = true;
            break;
          }
        }
        if (!hasMain) {
          continue;
        }
        for (AxmlParser.Element cat : filter.children("category")) {
          String catName = cat.attr("android:name");
          if (CATEGORY_LAUNCHER.equals(catName)) {
            hasLauncher = true;
          } else if (CATEGORY_LEANBACK_LAUNCHER.equals(catName)) {
            hasLeanback = true;
          }
        }
      }

      if (!hasLauncher && !hasLeanback) {
        continue;
      }

      String rawTarget = isAlias ? child.attr("android:targetActivity") : child.attr("android:name");
      String resolved = resolveClassName(packageName, rawTarget);
      if (resolved == null) {
        continue;
      }

      boolean disabled = "false".equalsIgnoreCase(child.attr("android:enabled"));
      if (hasLauncher) {
        if (!disabled && enabledLauncher == null) {
          enabledLauncher = resolved;
        } else if (disabled && disabledLauncher == null) {
          disabledLauncher = resolved;
        }
      } else {
        if (!disabled && enabledLeanback == null) {
          enabledLeanback = resolved;
        } else if (disabled && disabledLeanback == null) {
          disabledLeanback = resolved;
        }
      }
    }

    if (enabledLauncher != null) return enabledLauncher;
    if (disabledLauncher != null) return disabledLauncher;
    if (enabledLeanback != null) return enabledLeanback;
    return disabledLeanback;
  }

  private static List<String> scanNativeAbis(ZipFile zip) {
    Set<String> abis = new TreeSet<>();
    Enumeration<? extends ZipEntry> entries = zip.entries();
    while (entries.hasMoreElements()) {
      String name = entries.nextElement().getName();
      if (name.startsWith("lib/") && name.endsWith(".so")) {
        int secondSlash = name.indexOf('/', 4);
        if (secondSlash > 4 && name.indexOf('/', secondSlash + 1) < 0) {
          abis.add(name.substring(4, secondSlash));
        }
      }
    }
    return List.copyOf(abis);
  }

  private static String insertUsesSdk(String xml, int minSdk, int targetSdk) {
    int manifestStart = xml.indexOf("<manifest");
    if (manifestStart < 0) {
      return xml;
    }
    int openEnd = xml.indexOf('>', manifestStart);
    if (openEnd < 0) {
      return xml;
    }
    String tag =
        "\n  <uses-sdk android:minSdkVersion=\""
            + minSdk
            + "\" android:targetSdkVersion=\""
            + targetSdk
            + "\"/>";
    return xml.substring(0, openEnd + 1) + tag + xml.substring(openEnd + 1);
  }

  private static String resolveClassName(String packageName, String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    if (name.startsWith(".")) {
      return packageName + name;
    }
    if (name.indexOf('.') < 0) {
      return packageName + "." + name;
    }
    return name;
  }

  private static String resolveStringAttr(
      AxmlParser.Element el, String attrName, ArscParser arsc) {
    Integer refId = el.refs.get(attrName);
    if (refId != null && arsc != null) {
      String resolved = arsc.getString(refId);
      if (resolved != null) {
        return resolved;
      }
    }
    return el.attr(attrName);
  }

  private static long parseLong(String value, long fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    String trimmed = value.trim();
    try {
      if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
        return Long.parseUnsignedLong(trimmed.substring(2), 16);
      }
      return Long.parseLong(trimmed);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
    try (InputStream in = zip.getInputStream(entry)) {
      return in.readAllBytes();
    }
  }

  private static void putIfNonNull(Properties p, String key, String value) {
    if (value != null) {
      p.setProperty(key, value);
    }
  }

  private static List<String> splitCsv(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    return Arrays.stream(raw.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .toList();
  }
}
