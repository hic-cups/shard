package dev.shard.host;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Looper;
import dev.shard.desktop.WinShell;
import dev.shard.ui.HostEvent;
import dev.shard.ui.HostWindow;
import java.awt.Image;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;

/**
 * Sandbox-side real-time main loop invoked reflectively by {@link SandboxEntry} on the
 * Android main thread. Owns the activity stack, compositor, host Swing window, input bridge,
 * looper clock advancement, and frame pacing until the user closes the window or the last
 * activity finishes.
 */
public final class AppRuntime {

  private static final long RESIZE_DEBOUNCE_NS = 80_000_000L;
  private static final long INPUT_ACTIVE_NS = 300_000_000L;
  private static final long IDLE_DRAW_NS = 500_000_000L;
  private static final long DEBUG_LOG_INTERVAL_NS = 2_000_000_000L;
  private static final long MAX_TICK_MS = 250L;
  private static final int ICON_SIZE_PX = 256;

  private AppRuntime() {}

  /** Whether the host Swing window has OS focus (assumed true until told otherwise). */
  private static boolean hostFocused = true;

  public static void run() throws Exception {
    // Log background-thread crashes without exiting; main-thread exceptions propagate to HostMain.
    Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
      System.out.println("[shard] uncaught in thread " + thread.getName() + ":");
      throwable.printStackTrace(System.out);
    });

    // 1. Read runtime configuration properties.
    String pkg = requireProp("shard.pkg");
    String activity = requireProp("shard.activity");
    String label = propStr("shard.label", pkg);
    String appDirStr = System.getProperty("shard.appdir");
    Path appDir = (appDirStr != null && !appDirStr.isBlank()) ? Path.of(appDirStr) : null;
    int w = Math.max(1, propInt("shard.width", 600));
    int h = Math.max(1, propInt("shard.height", 1000));
    int dpi = Math.max(1, propInt("shard.dpi", 160));
    int fps = clamp(propInt("shard.fps", 60), 15, 240);
    String resize = propStr("shard.resize", "relayout");

    Application app = RuntimeEnvironment.getApplication();
    ShadowLooper sl = (ShadowLooper) Shadow.extract(Looper.getMainLooper());

    System.out.println(
        "[shard] booted " + pkg + " on AOSP API " + Build.VERSION.SDK_INT
            + ", " + w + "x" + h + " @ " + dpi + "dpi");

    // 2. Resolve application label from package resources if available.
    try {
      ApplicationInfo appInfo = app.getApplicationInfo();
      if (appInfo != null && Boolean.getBoolean("shard.debug.debuggable")) {
        appInfo.flags |= ApplicationInfo.FLAG_DEBUGGABLE; // lets apps' own debug logging through
      }
      if (appInfo != null) {
        CharSequence loaded = appInfo.loadLabel(app.getPackageManager());
        if (loaded != null && loaded.length() > 0) {
          String s = loaded.toString().trim();
          if (!s.isEmpty()) {
            label = s;
          }
        }
      }
    } catch (Throwable t) {
      System.out.println("[shard] failed to load app label: " + t);
    }

    // 3. Render/cache app icon (PNG + Windows ICO) and load AWT Image for the window.
    Image icon = loadAppIcon(app, appDir);

    // 4. Initialize activity stack and optional seamless resize handling.
    ActivityStack stack = new ActivityStack(app, pkg);
    if ("relayout".equals(resize)) {
      stack.injectResizableConfigChanges();
    }
    // Robolectric attaches every Activity to the Application's base ContextImpl, whose type is
    // NON_UI, so Activity.getDisplay() (and WindowManager lookups) throw on API 30+. Mark the
    // shared ContextImpl as display-associated, which is what an Activity context is on a device.
    try {
      Class<?> ci = Class.forName("android.app.ContextImpl");
      java.lang.reflect.Field typeField = ci.getDeclaredField("mContextType");
      typeField.setAccessible(true);
      java.lang.reflect.Field dc = ci.getDeclaredField("CONTEXT_TYPE_DISPLAY_CONTEXT");
      dc.setAccessible(true);
      Object base = app.getBaseContext();
      while (base instanceof android.content.ContextWrapper cw0) base = cw0.getBaseContext();
      if (ci.isInstance(base)) typeField.setInt(base, dc.getInt(null));
    } catch (Throwable t) {
      System.out.println("[shard] context type patch failed: " + t);
    }
    // A PC has no runtime-permission UI: grant everything the manifest requests up front so
    // apps don't block waiting for a dialog that can't appear.
    try {
      android.content.pm.PackageInfo pi = app.getPackageManager()
          .getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS);
      if (pi.requestedPermissions != null && pi.requestedPermissions.length > 0) {
        ((org.robolectric.shadows.ShadowApplication) org.robolectric.shadow.api.Shadow.extract(app))
            .grantPermissions(pi.requestedPermissions);
        System.out.println("[shard] granted " + pi.requestedPermissions.length + " permissions");
      }
    } catch (Throwable t) {
      System.out.println("[shard] permission grant failed: " + t);
    }

    // 5. Create compositor, host window, and input bridge.
    Compositor comp = new Compositor(w, h);
    comp.setHiddenFilter(stack::isHidden);
    HostWindow win = new HostWindow(label, w, h, icon);
    InputBridge input = new InputBridge(app, comp);

    boolean normalExit = false;
    try {
      // 6. Launch launcher activity and paint the first frame before showing the window.
      Intent launchIntent = new Intent(Intent.ACTION_MAIN)
          .addCategory(Intent.CATEGORY_LAUNCHER)
          .setClassName(pkg, activity)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      stack.launch(launchIntent);
      sl.idle();
      stack.processPending();
      sl.idle();

      if (!stack.isEmpty()) {
        int initW = comp.width();
        int initH = comp.height();
        int[] initBuf = win.beginFrame(initW, initH);
        comp.render(initBuf, initW, initH);
        win.endFrame();
        win.show();
        DebugHooks.comp = comp;
        if (System.getProperty("shard.debug.fxspike") != null) {
          dev.shard.web.FxSpike.run(System.getProperty("shard.debug.fxspike"));
        }
        DebugHooks.startScript(win);
      }

      // 7. Real-time main loop.
      final long frameNs = 1_000_000_000L / fps;
      final boolean debug = System.getProperty("shard.debug") != null;

      long startNs = System.nanoTime();
      long lastTick = startNs;
      long lastDraw = startNs - IDLE_DRAW_NS;
      long inputAt = startNs - INPUT_ACTIVE_NS;
      long lastResizeApplied = startNs - RESIZE_DEBOUNCE_NS;

      long debugWindowStart = startNs;
      long debugRenderNs = 0L;
      int debugFrames = 0;

      ArrayDeque<HostEvent> pending = new ArrayDeque<>();
      HostEvent.Resize pendingResize = null;
      String currentTitle = label;
      boolean forceRedraw = false;
      boolean closed = false;

      while (!closed && !stack.isEmpty()) {
        long frameStart = System.nanoTime();

        // a) Drain and dispatch host events in order, coalescing consecutive Hovers and Resizes.
        HostEvent polled;
        while ((polled = win.poll()) != null) {
          pending.addLast(polled);
        }
        while (!pending.isEmpty()) {
          HostEvent e = pending.pollFirst();
          switch (e) {
            case HostEvent.Close ignored -> {
              closed = true;
              inputAt = frameStart;
            }
            case HostEvent.Back ignored -> {
              input.sendBack();
              inputAt = frameStart;
            }
            case HostEvent.Resize r -> {
              pendingResize = r;
              inputAt = frameStart;
            }
            case HostEvent.Focus f -> {
              hostFocused = f.focused();
              stack.onHostFocus(f.focused());
              input.onFocusChanged(f.focused());
              inputAt = frameStart;
            }
            case HostEvent.Hover hv -> {
              HostEvent.Hover lastHover = hv;
              while (pending.peekFirst() instanceof HostEvent.Hover nextHover) {
                lastHover = nextHover;
                pending.pollFirst();
              }
              input.dispatch(lastHover);
            }
            case HostEvent.Pointer p -> {
              input.dispatch(p);
              inputAt = frameStart;
            }
            case HostEvent.Scroll s -> {
              input.dispatch(s);
              inputAt = frameStart;
            }
            case HostEvent.Key k -> {
              input.dispatch(k);
              inputAt = frameStart;
            }
            case HostEvent.Text t -> {
              input.dispatch(t);
              inputAt = frameStart;
            }
          }
          if (closed) {
            break;
          }
        }
        if (closed) {
          break;
        }

        // b) Apply debounced window resize to compositor, qualifiers, and view roots.
        if (pendingResize != null && (frameStart - lastResizeApplied) > RESIZE_DEBOUNCE_NS) {
          int newW = Math.max(1, pendingResize.width());
          int newH = Math.max(1, pendingResize.height());
          pendingResize = null;
          lastResizeApplied = frameStart;
          if (newW != w || newH != h) {
            w = newW;
            h = newH;
            comp.setSize(w, h);
            int wDp = Math.max(1, Math.round(w * 160f / dpi));
            int hDp = Math.max(1, Math.round(h * 160f / dpi));
            RuntimeEnvironment.setQualifiers("+w" + wDp + "dp-h" + hDp + "dp");
            stack.configurationChanged();
            comp.dispatchResizedAll();
            sl.idle();
            System.out.println(
                "[shard] resized to " + w + "x" + h + " (" + wDp + "x" + hDp + "dp)");
          }
          forceRedraw = true;
        }

        // c) Advance Robolectric paused main looper in real time.
        long now = System.nanoTime();
        long rawDtMs = (now - lastTick) / 1_000_000L;
        long dtMs = Math.max(0L, Math.min(rawDtMs, MAX_TICK_MS));
        if (dtMs > 0L) {
          sl.idleFor(Duration.ofMillis(dtMs));
          comp.syncWindowFocus(hostFocused);
          if (rawDtMs > MAX_TICK_MS) {
            // Avoid a catch-up spiral if the app stalled for a long time.
            lastTick = now;
          } else {
            lastTick += dtMs * 1_000_000L;
          }
        } else {
          sl.idle();
          if (rawDtMs < 0L) {
            lastTick = now;
          }
        }

        // d) Process activity transitions, flush pending work, and tick input housekeeping.
        stack.processPending();
        if (stack.isEmpty()) {
          break;
        }
        sl.idle();
        input.tick();

        // e) Sync window title with the top activity.
        Activity top = stack.top();
        CharSequence topTitle = (top != null) ? top.getTitle() : null;
        String title = (topTitle == null || topTitle.length() == 0 || topTitle.toString().equals(label))
            ? label
            : label + " - " + topTitle;
        if (!title.equals(currentTitle)) {
          currentTitle = title;
          win.setTitle(title);
        }

        // f) Composite and present when dirty, during active input, or on idle heartbeat.
        if (forceRedraw
            || (frameStart - inputAt) < INPUT_ACTIVE_NS
            || comp.needsRedraw()
            || (frameStart - lastDraw) > IDLE_DRAW_NS) {
          int cw = comp.width();
          int ch = comp.height();
          long renderStart = System.nanoTime();
          int[] buf = win.beginFrame(cw, ch);
          comp.render(buf, cw, ch);
          DebugHooks.maybeShot(buf, cw, ch);
          win.endFrame();
          long renderNs = System.nanoTime() - renderStart;

          lastDraw = frameStart;
          forceRedraw = false;

          if (debug) {
            debugFrames++;
            debugRenderNs += renderNs;
          }
        }

        if (debug) {
          long nowDebug = System.nanoTime();
          long elapsedDebugNs = nowDebug - debugWindowStart;
          if (elapsedDebugNs >= DEBUG_LOG_INTERVAL_NS) {
            double secs = elapsedDebugNs / 1_000_000_000.0;
            double actualFps = debugFrames / secs;
            double avgRenderMs = (debugFrames > 0)
                ? (debugRenderNs / 1_000_000.0) / debugFrames
                : 0.0;
            System.out.printf(
                Locale.ROOT,
                "[shard] debug: %.1f fps, avg render %.2f ms%n",
                actualFps,
                avgRenderMs);
            debugFrames = 0;
            debugRenderNs = 0L;
            debugWindowStart = nowDebug;
          }
        }

        // g) Sleep up to remaining frame budget, waking early on incoming input.
        long remaining = frameStart + frameNs - System.nanoTime();
        if (remaining > 0L) {
          try {
            HostEvent nextEvent = win.poll(remaining);
            if (nextEvent != null) {
              pending.addLast(nextEvent);
            }
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            closed = true;
          }
        }
      }

      normalExit = true;
    } finally {
      // 8. Shutdown cleanly; on uncaught exception only close window so crash propagates intact.
      if (normalExit) {
        try {
          stack.destroyAll();
        } catch (Throwable t) {
          System.out.println("[shard] error destroying activities: " + t);
        }
        try {
          sl.idle();
        } catch (Throwable t) {
          System.out.println("[shard] error during shutdown looper idle: " + t);
        }
      }
      try {
        win.close();
      } catch (Throwable t) {
        System.out.println("[shard] error closing host window: " + t);
      }
      if (normalExit) {
        System.out.println("[shard] exit");
      }
    }
  }

  private static Image loadAppIcon(Application app, Path appDir) {
    if (appDir == null) {
      return null;
    }
    try {
      Path png = appDir.resolve("icon.png");
      Path apk = appDir.resolve("base.apk");
      Path ico = appDir.resolve("icon.ico");

      boolean needRender = !Files.exists(png);
      if (!needRender && Files.exists(apk)) {
        needRender = Files.getLastModifiedTime(png).compareTo(Files.getLastModifiedTime(apk)) < 0;
      }

      if (needRender) {
        Drawable d = app.getPackageManager().getApplicationIcon(app.getApplicationInfo());
        if (d == null) {
          return null;
        }
        Bitmap bmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
        try {
          Canvas canvas = new Canvas(bmp);
          d.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX);
          d.draw(canvas);
          Files.createDirectories(appDir);
          try (OutputStream os = Files.newOutputStream(png)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
          }
        } finally {
          bmp.recycle();
        }
        try {
          WinShell.writeIco(png, ico);
        } catch (Throwable t) {
          System.out.println("[shard] failed to write icon.ico: " + t);
        }
      } else if (!Files.exists(ico)) {
        try {
          WinShell.writeIco(png, ico);
        } catch (Throwable t) {
          System.out.println("[shard] failed to write icon.ico: " + t);
        }
      }

      return ImageIO.read(png.toFile());
    } catch (Throwable t) {
      System.out.println("[shard] failed to load app icon: " + t);
      return null;
    }
  }

  private static String requireProp(String key) {
    String val = System.getProperty(key);
    if (val == null || val.isBlank()) {
      throw new IllegalStateException("Missing required system property: " + key);
    }
    return val;
  }

  private static String propStr(String key, String def) {
    String val = System.getProperty(key);
    return (val == null || val.isBlank()) ? def : val;
  }

  private static int propInt(String key, int def) {
    String val = System.getProperty(key);
    if (val == null || val.isBlank()) {
      return def;
    }
    try {
      return Integer.parseInt(val.trim());
    } catch (NumberFormatException ignored) {
      return def;
    }
  }

  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }
}
