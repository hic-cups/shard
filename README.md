# shard

**Run Android apps on Windows as normal windows. No emulator, no VM, no Hyper-V.**

![Three F-Droid apps running in shard on Windows](docs/screenshot.png)
<sub>Real frames from shard: [Coffee](https://f-droid.org/packages/com.github.muellerma.coffee/), [Fossify Notes](https://f-droid.org/packages/org.fossify.notes/) (typed with a normal keyboard), and [Subz](https://f-droid.org/packages/com.flasskamp.subz/) (a Capacitor/WebView app).</sub>

## How it works

Rewriting Android's UI framework for Windows would take years. shard doesn't. It reuses the **real AOSP Android 15 framework** that Google already compiles to desktop JVM bytecode for [Robolectric](https://robolectric.org/) (`android-all-instrumented`), together with Robolectric's native Windows runtime (Skia/`libhwui`, fonts, ICU, SQLite). Robolectric uses that for headless unit tests; shard drives it as a live app:

```text
 app.apk
   │  classes*.dex ──► dex2jar + ASM fixes ──► JVM bytecode (cached per APK hash)
   │  resources.arsc, AndroidManifest.xml ──► parsed by the real framework
   ▼
 Real Android 15 framework (Robolectric sandbox class loader)
   │  Activity lifecycle, Views, layouts, resources, RecyclerView, SQLite, …
   ▼
 shard host
   • real-time main looper + Choreographer (the frame clock actually ticks)
   • compositor: Android surfaces ──► a Swing window, resizable
   • input: mouse, wheel, keyboard and text input ──► MotionEvent / KeyEvent / InputConnection
   • WebView backed by JavaFX WebKit
   • per-app data dir (/data/data/<pkg>) in %LOCALAPPDATA%\Shard\apps\<pkg>
```

Because it's the real framework, apps get real `View`/`ViewGroup` behaviour, real resource resolution and real lifecycle callbacks, not a re-implementation.

## What works

- Classic View-based apps (AppCompat, Material Components, RecyclerView, dialogs, preferences, back navigation).
- Typing, clicking, dragging, scrolling, and **resizing** the window (the layout reflows).
- Data that persists across launches.
- WebView / Capacitor apps (rendered with JavaFX WebKit).
- Start-menu shortcuts with the app's own icon, and double-click to open `.apk` files.
- Faster repeat launches: the translated bytecode is cached, and a per-app class-data-sharing archive is built.

Tested with F-Droid apps: Coffee, Fossify Notes (5,000+ classes), Subz, Bubble.

## What doesn't (yet)

- **Native code (`.so`)** isn't loaded. Apps that need their native libraries won't work. Apps that ship `.so` files but don't depend on them (like Fossify Notes) do.
- **Jetpack Compose apps** currently crash during DEX translation (`IncompatibleClassChangeError` on default interface methods).
- **Sensors, camera, location, notifications, Google Play Services.** Sensor-based apps show a static or black view.
- No GPU acceleration: rendering is Skia on the CPU, which is fine for UI apps but not for games.

## Usage

```text
shard setup                                 download the Android framework (~200 MB, once)
shard install app.apk [--shortcut]          translate and install (optionally add a Start-menu shortcut)
shard run <pkg> [--size WxH] [--dpi-scale F] [--console] [--wait]
shard open app.apk                          install if needed, then run (used for double-click)
shard list | info <pkg|apk> | uninstall <pkg> [--keep-data]
shard shortcut <pkg>                        create a Start-menu shortcut
shard assoc [--remove]                      open .apk files with shard
shard logcat <pkg> [-f]                     the app's log
shard doctor                                check Java, framework and install
```

## Building

Requirements: Windows 10/11 and **JDK 21**.

The Android framework jar is a compile-time dependency and too big for git (~200 MB). Download it into `deps/android/` first:

```powershell
mkdir deps\android
curl.exe -L -o deps\android\android-all-instrumented-15-robolectric-14663667-2-i7.jar https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented/15-robolectric-14663667-2-i7/android-all-instrumented-15-robolectric-14663667-2-i7.jar
```

Then:

```bat
gradlew installDist
build\install\shard\bin\shard setup
```

`shard setup` puts the same jar in shard's home folder (or reuses it if it's already there). The home folder must not contain spaces (Robolectric doesn't decode URLs). It's `%LOCALAPPDATA%\Shard` by default, or `C:\Users\Public\Shard` if that path has spaces; override with `SHARD_HOME`.

Debug hooks for development: `-Dshard.debug.shot=<file.png>` saves the latest frame, and `-Dshard.debug.script="wait 2000; tap 200 540; type hello; shot a.png; close"` drives an app from a script. Pass them via the `SHARD_OPTS` environment variable.

## Project layout

```text
dev.shard            CLI (Shard), home/paths (ShardHome)
dev.shard.apk        APK, binary manifest (AXML) and resources.arsc parsing
dev.shard.dex        DEX → JVM translation (dex2jar + ASM sanitizing and constructor fixes)
dev.shard.install    app store: install, translate, icons, cache
dev.shard.launch     child-JVM launcher (classpath, AppCDS, flags)
dev.shard.host       inside the sandbox: runtime, activity stack, compositor, input bridge, looper
dev.shard.ui         Swing host window
dev.shard.web        WebView on JavaFX WebKit
dev.shard.desktop    Windows integration: shortcuts, .apk association
src/stubs            the tiny android.* stub the outer JVM needs
```

## License

[MIT](LICENSE). Uses [Robolectric](https://github.com/robolectric/robolectric) and its `android-all-instrumented` AOSP artifacts (Apache 2.0), [dex2jar](https://github.com/ThexXTURBOXx/dex2jar) (Apache 2.0), [ASM](https://asm.ow2.io/) (BSD), [JNA](https://github.com/java-native-access/jna) and [OpenJFX](https://openjfx.io/). Android is a trademark of Google LLC.
