package dev.shard.host;

import java.awt.image.BufferedImage;
import java.io.File;

/**
 * Developer hooks (no-ops unless enabled):
 *  -Dshard.debug.shot=<file.png>  write the latest rendered frame at most once per second.
 *  -Dshard.debug.script="wait 2000; tap 200 540; wait 800; shot a.png; type hello; key ENTER;
 *        drag 200 700 200 200; scroll 200 400 3; back; resize 600 900; close"
 *        runs on a daemon thread and injects HostEvents as if the user did them
 *        ("shot <file>" forces the next frame into that file).
 */
final class DebugHooks {
  private DebugHooks() {}

  private static final String SHOT = System.getProperty("shard.debug.shot");
  private static long lastShot;

  private static volatile String forcedShot;

  static void maybeShot(int[] buf, int w, int h) {
    String forced = forcedShot;
    if (forced != null) {
      forcedShot = null;
      write(buf, w, h, forced);
      return;
    }
    if (SHOT == null) return;
    long now = System.currentTimeMillis();
    if (now - lastShot < 1000) return;
    lastShot = now;
    write(buf, w, h, SHOT);
  }

  private static void write(int[] buf, int w, int h, String path) {
    try {
      BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
      img.setRGB(0, 0, w, h, buf, 0, w);
      File f = new File(path);
      File tmp = new File(path + ".tmp.png");
      javax.imageio.ImageIO.write(img, "png", tmp);
      f.delete();
      tmp.renameTo(f);
    } catch (Throwable t) {
      System.out.println("[shard] shot failed: " + t);
    }
  }

  /** Starts the debug script thread if -Dshard.debug.script is set. */
  static void startScript(dev.shard.ui.HostWindow win) {
    String script = System.getProperty("shard.debug.script");
    if (script == null || script.isBlank()) return;
    Thread t = new Thread(() -> {
      try {
        for (String raw : script.split(";")) {
          String[] a = raw.trim().split("\s+");
          if (a.length == 0 || a[0].isEmpty()) continue;
          long now = System.currentTimeMillis();
          System.out.println("[script] " + raw.trim());
          switch (a[0]) {
            case "wait" -> Thread.sleep(Long.parseLong(a[1]));
            case "tap" -> {
              // A real click focuses the host window; scripted runs are usually in the background.
              win.inject(new dev.shard.ui.HostEvent.Focus(true));
              float x = Float.parseFloat(a[1]), y = Float.parseFloat(a[2]);
              win.inject(new dev.shard.ui.HostEvent.Pointer(dev.shard.ui.HostEvent.Pointer.Action.DOWN, x, y, now));
              Thread.sleep(60);
              win.inject(new dev.shard.ui.HostEvent.Pointer(dev.shard.ui.HostEvent.Pointer.Action.UP, x, y, now + 60));
            }
            case "drag" -> {
              float x0 = Float.parseFloat(a[1]), y0 = Float.parseFloat(a[2]);
              float x1 = Float.parseFloat(a[3]), y1 = Float.parseFloat(a[4]);
              win.inject(new dev.shard.ui.HostEvent.Pointer(dev.shard.ui.HostEvent.Pointer.Action.DOWN, x0, y0, now));
              for (int i = 1; i <= 12; i++) {
                Thread.sleep(16);
                float f = i / 12f;
                win.inject(new dev.shard.ui.HostEvent.Pointer(dev.shard.ui.HostEvent.Pointer.Action.MOVE,
                    x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, now + i * 16L));
              }
              win.inject(new dev.shard.ui.HostEvent.Pointer(dev.shard.ui.HostEvent.Pointer.Action.UP, x1, y1, now + 220));
            }
            case "scroll" -> win.inject(new dev.shard.ui.HostEvent.Scroll(Float.parseFloat(a[1]),
                Float.parseFloat(a[2]), 0, Float.parseFloat(a[3]), false, now));
            case "type" -> win.inject(new dev.shard.ui.HostEvent.Text(raw.trim().substring(5), now));
            case "key" -> {
              int vk = java.awt.event.KeyEvent.class.getField("VK_" + a[1]).getInt(null);
              int mods = a.length > 2 && a[2].equalsIgnoreCase("ctrl") ? java.awt.event.InputEvent.CTRL_DOWN_MASK : 0;
              win.inject(new dev.shard.ui.HostEvent.Key(true, vk, mods, java.awt.event.KeyEvent.CHAR_UNDEFINED, now));
              win.inject(new dev.shard.ui.HostEvent.Key(false, vk, mods, java.awt.event.KeyEvent.CHAR_UNDEFINED, now));
            }
            case "back" -> win.inject(new dev.shard.ui.HostEvent.Back(now));
            case "resize" -> win.inject(new dev.shard.ui.HostEvent.Resize(Integer.parseInt(a[1]), Integer.parseInt(a[2])));
            case "shot" -> forcedShot = a[1];
            case "tree" -> new android.os.Handler(android.os.Looper.getMainLooper()).post(DebugHooks::dumpTree);
            case "js" -> { String expr = raw.trim().substring(3); new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> evalJs(expr)); }
            case "watch" -> new android.os.Handler(android.os.Looper.getMainLooper()).post(DebugHooks::watchFocused);
            case "close" -> win.inject(new dev.shard.ui.HostEvent.Close());
            default -> System.out.println("[script] unknown command " + a[0]);
          }
        }
      } catch (Throwable t2) {
        System.out.println("[script] error " + t2);
      }
    }, "shard-debug-script");
    t.setDaemon(true);
    t.start();
  }

  /** Debug: log every edit of the focused TextView of the top window (shard.debug.script "watch"). */
  static Compositor comp;

  private static void evalJs(String expr) {
    for (Compositor.Win w : comp.windows()) {
      android.webkit.WebView wv = findWebView(w.root);
      if (wv != null) {
        wv.evaluateJavascript(expr, r -> System.out.println("[js] " + expr + " => " + r));
        return;
      }
    }
    System.out.println("[js] no WebView");
  }

  private static android.webkit.WebView findWebView(android.view.View v) {
    if (v instanceof android.webkit.WebView wv) return wv;
    if (v instanceof android.view.ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) {
        android.webkit.WebView r = findWebView(g.getChildAt(i));
        if (r != null) return r;
      }
    return null;
  }

  private static void dumpTree() {
    try {
      for (Compositor.Win w : comp.windows()) dump(w.root, "");
    } catch (Throwable t) {
      System.out.println("[tree] failed " + t);
    }
  }

  private static void dump(android.view.View v, String ind) {
    System.out.println("[tree] " + ind + v.getClass().getName() + " " + v.getLeft() + "," + v.getTop() + " "
        + v.getWidth() + "x" + v.getHeight() + " vis=" + v.getVisibility() + " a=" + v.getAlpha()
        + " lr=" + v.isLayoutRequested() + " lp=" + (v.getLayoutParams()==null?"null":v.getLayoutParams().width+"/"+v.getLayoutParams().height) + " mw=" + v.getMeasuredWidth() + " wnd=" + v.willNotDraw() + " bg=" + v.getBackground());
    if (v instanceof android.view.ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) dump(g.getChildAt(i), ind + "  ");
  }

  private static void watchFocused() {
    try {
      Compositor.Win w = comp == null ? null : comp.focusedWindow();
      android.view.View f = w == null ? null : w.root.findFocus();
      System.out.println("[watch] focused=" + f);
      if (f instanceof android.widget.TextView tv) {
        tv.addTextChangedListener(new android.text.TextWatcher() {
          public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
          public void onTextChanged(CharSequence s, int st, int before, int count) {
            String ins = s.subSequence(st, st + count).toString().replace("\n", "\n");
            System.out.println("[watch] at " + st + " -" + before + " +'" + ins + "' len=" + s.length());
            if (ins.isEmpty() || before > 0) new Throwable("[watch] stack").printStackTrace(System.out);
          }
          public void afterTextChanged(android.text.Editable e) {}
        });
        tv.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
          System.out.println("[watch] windowFocus=" + has);
          new Throwable("[watch] focus stack").printStackTrace(System.out);
        });
        tv.setOnKeyListener((v, code, ev) -> {
          System.out.println("[watch] key " + ev);
          return false;
        });
      }
    } catch (Throwable t) {
      System.out.println("[watch] failed " + t);
    }
  }
}
