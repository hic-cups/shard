package dev.shard.web;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.animation.AnimationTimer;
import javafx.collections.ListChangeListener;
import javafx.concurrent.Worker;
import javafx.event.Event;
import javafx.scene.Scene;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.paint.Color;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebHistory;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import netscape.javascript.JSObject;

/**
 * Offscreen JavaFX WebKit page backing a single Android WebView instance in SHARD.
 * All public methods are safe to call from any thread; Listener callbacks always run on the FX thread.
 */
public final class FxWebPage {

  private static final String DEFAULT_USER_AGENT =
      "Mozilla/5.0 (Linux; Android 15; SHARD) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Version/4.0 Chrome/124.0.0.0 Mobile Safari/537.36";

  private static final long INIT_TIMEOUT_MS = 15_000L;
  private static final Pattern HEAD_OPEN_PATTERN = Pattern.compile("(?i)<head\\b[^>]*>");

  private static final String CONSOLE_WRAP_SCRIPT =
      "(function(){"
          + "if(window.__shardConsoleWrapped)return;"
          + "window.__shardConsoleWrapped=true;"
          + "var levels=['log','info','warn','error','debug'];"
          + "for(var i=0;i<levels.length;i++){"
          + "(function(lvl){"
          + "var orig=console[lvl];"
          + "console[lvl]=function(){"
          + "try{"
          + "var parts=[];"
          + "for(var j=0;j<arguments.length;j++){parts.push(String(arguments[j]));}"
          + "if(window.__shardConsole){window.__shardConsole.log(lvl,parts.join(' '));}"
          + "}catch(e){}"
          + "if(typeof orig==='function'){return orig.apply(console,arguments);}"
          + "};"
          + "})(levels[i]);"
          + "}"
          + "})();";

  public interface Listener {
    default void onPageStarted(String url) {}
    default void onPageFinished(String url) {}
    default void onProgress(int percent) {}
    default void onTitle(String title) {}
    default void onError(String description, String url) {}
    default void onConsole(String level, String message, int line, String source) {}
    default void onFrame() {}
    default void onAlert(String message) {}
    default void onHistoryChanged() {}
  }

  public record Frame(int width, int height, int[] argb, long seq) {}

  public static final class ConsoleSink {
    private final FxWebPage owner;

    ConsoleSink(FxWebPage owner) {
      this.owner = owner;
    }

    public void log(String level, String msg) {
      try {
        String source = owner.currentUrl;
        owner.listener.onConsole(
            level != null ? level : "log",
            msg != null ? msg : "",
            0,
            source != null ? source : "");
      } catch (Throwable t) {
        logError("console callback failed", t);
      }
    }
  }

  private final Listener listener;
  private final int interceptorId;
  private final Map<String, Object> jsInterfaces = new LinkedHashMap<>();
  private final ConsoleSink consoleSink;
  private final AtomicBoolean destroyed = new AtomicBoolean(false);
  private final Object frameLock = new Object();

  private Stage stage;
  private WebView webView;
  private WebEngine engine;
  private AnimationTimer frameTimer;

  private WritableImage reuseImage;
  private Frame latestFrame;
  private long frameSeq;
  private long lastSnapshotNs;

  private volatile int widthPx;
  private volatile int heightPx;
  private volatile float density;
  private volatile int maxFps = 30;
  private volatile boolean active = true;

  private volatile String currentUrl = "";
  private volatile String title = "";
  private volatile int progress = 0;
  private volatile boolean canGoBack = false;
  private volatile boolean canGoForward = false;

  private boolean touchActive = false;
  private boolean scrolling = false;
  private double touchStartX;
  private double touchStartY;
  private double touchLastX;
  private double touchLastY;
  private long touchDownTimeNs;
  private double totalScrollX;
  private double totalScrollY;

  public FxWebPage(
      Listener l,
      FxRuntime.Interceptor interceptor,
      int widthPx,
      int heightPx,
      float density,
      String userAgent) {
    this.listener = (l != null) ? l : new Listener() {};
    this.widthPx = Math.max(1, widthPx);
    this.heightPx = Math.max(1, heightPx);
    this.density = (density > 0f && Float.isFinite(density)) ? density : 1.0f;
    this.consoleSink = new ConsoleSink(this);

    FxRuntime.ensureStarted();
    this.interceptorId = FxRuntime.register(interceptor);

    final String initialUa = resolveUserAgent(userAgent);
    try {
      FxRuntime.callAndWait(() -> {
        initOnFx(initialUa);
        return null;
      }, INIT_TIMEOUT_MS);
    } catch (Throwable t) {
      FxRuntime.unregister(interceptorId);
      destroyed.set(true);
      logError("init failed", t);
      throw new RuntimeException("Failed to initialize FxWebPage", t);
    }
  }

  private void initOnFx(String resolvedUserAgent) {
    int w = this.widthPx;
    int h = this.heightPx;
    float d = this.density;

    webView = new WebView();
    webView.setContextMenuEnabled(false);
    webView.setZoom(d);
    webView.setMinSize(w, h);
    webView.setPrefSize(w, h);
    webView.setMaxSize(w, h);

    engine = webView.getEngine();
    engine.setUserAgent(resolvedUserAgent + FxRuntime.uaToken(interceptorId));
    hookWindowObjectCleared();

    stage = new Stage(StageStyle.UTILITY);
    stage.setX(-32000);
    stage.setY(-32000);
    stage.setOpacity(0.0);
    stage.setScene(new Scene(webView, w, h));
    stage.show();

    wireEngineListeners();
    setupFrameTimer();
    if (active) {
      frameTimer.start();
    }
  }

  private void wireEngineListeners() {
    Worker<Void> loadWorker = engine.getLoadWorker();

    loadWorker.stateProperty().addListener((obs, oldState, newState) -> {
      if (destroyed.get()) {
        return;
      }
      try {
        String url = safeFromEngineUrl(engine.getLocation());
        currentUrl = url;
        if (newState == Worker.State.RUNNING) {
          listener.onPageStarted(url);
        } else if (newState == Worker.State.SUCCEEDED) {
          updateHistoryState(false);
          injectJsBridges();
          listener.onPageFinished(url);
        } else if (newState == Worker.State.FAILED) {
          updateHistoryState(false);
          Throwable ex = loadWorker.getException();
          String desc = (ex == null)
              ? "Load failed"
              : (ex.getMessage() != null && !ex.getMessage().isEmpty()
                  ? ex.getMessage()
                  : ex.toString());
          listener.onError(desc, url);
        } else if (newState == Worker.State.CANCELLED) {
          updateHistoryState(false);
        }
      } catch (Throwable t) {
        logError("state listener failed", t);
      }
    });

    loadWorker.progressProperty().addListener((obs, oldVal, newVal) -> {
      if (destroyed.get()) {
        return;
      }
      try {
        double p = (newVal == null) ? 0.0 : newVal.doubleValue();
        int pct = (p < 0.0) ? 0 : Math.min(100, (int) (p * 100.0));
        if (pct != this.progress) {
          this.progress = pct;
          listener.onProgress(pct);
        }
      } catch (Throwable t) {
        logError("progress listener failed", t);
      }
    });

    engine.titleProperty().addListener((obs, oldTitle, newTitle) -> {
      if (destroyed.get()) {
        return;
      }
      try {
        String t = (newTitle != null) ? newTitle : "";
        this.title = t;
        listener.onTitle(t);
      } catch (Throwable t) {
        logError("title listener failed", t);
      }
    });

    engine.locationProperty().addListener((obs, oldLoc, newLoc) -> {
      if (destroyed.get()) {
        return;
      }
      try {
        this.currentUrl = safeFromEngineUrl(newLoc);
      } catch (Throwable t) {
        logError("location listener failed", t);
      }
    });

    engine.documentProperty().addListener((obs, oldDoc, newDoc) -> {
      if (destroyed.get() || newDoc == null) {
        return;
      }
      try {
        injectJsBridges();
      } catch (Throwable t) {
        logError("document listener failed", t);
      }
    });

    engine.setOnAlert(ev -> {
      if (destroyed.get()) {
        return;
      }
      try {
        listener.onAlert(ev != null && ev.getData() != null ? ev.getData() : "");
      } catch (Throwable t) {
        logError("alert handler failed", t);
      }
    });

    engine.setConfirmHandler(msg -> true);

    engine.setPromptHandler(promptData -> {
      if (promptData == null) {
        return "";
      }
      String def = promptData.getDefaultValue();
      return def != null ? def : "";
    });

    WebHistory history = engine.getHistory();
    history.currentIndexProperty().addListener((obs, oldIdx, newIdx) -> {
      if (destroyed.get()) {
        return;
      }
      try {
        updateHistoryState(true);
      } catch (Throwable t) {
        logError("history index listener failed", t);
      }
    });

    history.getEntries().addListener((ListChangeListener<WebHistory.Entry>) change -> {
      if (destroyed.get()) {
        return;
      }
      try {
        updateHistoryState(true);
      } catch (Throwable t) {
        logError("history entries listener failed", t);
      }
    });
  }

  private void updateHistoryState(boolean notify) {
    WebHistory history = engine.getHistory();
    int idx = history.getCurrentIndex();
    int size = history.getEntries().size();
    this.canGoBack = idx > 0;
    this.canGoForward = idx >= 0 && idx < size - 1;
    if (notify) {
      listener.onHistoryChanged();
    }
  }

  /**
   * Android exposes addJavascriptInterface objects before any page script runs (WebKit's
   * didClearWindowObject). JavaFX has the same callback internally (WebPageClient), but its
   * implementation is empty, so wrap the page client and inject there.
   */
  private void hookWindowObjectCleared() {
    try {
      java.lang.reflect.Method getPage = WebEngine.class.getDeclaredMethod("getPage");
      getPage.setAccessible(true);
      Object page = getPage.invoke(engine);
      java.lang.reflect.Field f = page.getClass().getDeclaredField("pageClient");
      f.setAccessible(true);
      Object orig = f.get(page);
      if (orig == null) return;
      Class<?> clientType = Class.forName("com.sun.webkit.WebPageClient", false, page.getClass().getClassLoader());
      Object proxy = java.lang.reflect.Proxy.newProxyInstance(clientType.getClassLoader(), new Class<?>[] {clientType},
          (p, m, args) -> {
            Object r;
            try {
              r = m.invoke(orig, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
              throw e.getCause();
            }
            if ("didClearWindowObject".equals(m.getName()) && !destroyed.get()) {
              try {
                injectJsBridges();
              } catch (Throwable t) {
                logError("early bridge injection failed", t);
              }
            }
            return r;
          });
      f.set(page, proxy);
    } catch (Throwable t) {
      logError("cannot hook didClearWindowObject; JS interfaces appear late", t);
    }
  }

  private void injectJsBridges() {
    JSObject win;
    try {
      Object winObj = engine.executeScript("window");
      if (!(winObj instanceof JSObject jsWin)) {
        return;
      }
      win = jsWin;
    } catch (Throwable t) {
      logError("injectJsBridges window lookup failed", t);
      return;
    }

    List<Map.Entry<String, Object>> snapshot;
    synchronized (jsInterfaces) {
      snapshot = new ArrayList<>(jsInterfaces.entrySet());
    }

    for (Map.Entry<String, Object> entry : snapshot) {
      try {
        win.setMember(entry.getKey(), entry.getValue());
      } catch (Throwable t) {
        logError("setMember(" + entry.getKey() + ") failed", t);
      }
    }

    try {
      win.setMember("__shardConsole", consoleSink);
    } catch (Throwable t) {
      logError("setMember(__shardConsole) failed", t);
    }

    try {
      engine.executeScript(CONSOLE_WRAP_SCRIPT);
    } catch (Throwable t) {
      logError("console wrap script failed", t);
    }
  }

  private void setupFrameTimer() {
    frameTimer = new AnimationTimer() {
      @Override
      public void handle(long now) {
        if (destroyed.get() || !active) {
          return;
        }
        int fps = Math.max(1, maxFps);
        long minIntervalNs = 1_000_000_000L / fps;
        if (lastSnapshotNs != 0L && (now - lastSnapshotNs) < minIntervalNs) {
          return;
        }
        lastSnapshotNs = now;
        try {
          captureFrameOnFx();
        } catch (Throwable t) {
          logError("snapshot failed", t);
        }
      }
    };
  }

  private void captureFrameOnFx() {
    int w = Math.max(1, (int) Math.round(webView.getWidth()));
    int h = Math.max(1, (int) Math.round(webView.getHeight()));
    if (reuseImage == null
        || (int) reuseImage.getWidth() != w
        || (int) reuseImage.getHeight() != h) {
      reuseImage = new WritableImage(w, h);
    }

    WritableImage img = webView.snapshot(null, reuseImage);
    if (img == null) {
      return;
    }
    int iw = (int) img.getWidth();
    int ih = (int) img.getHeight();
    if (iw <= 0 || ih <= 0) {
      return;
    }

    PixelReader reader = img.getPixelReader();
    if (reader == null) {
      return;
    }

    int[] buf = new int[iw * ih];
    reader.getPixels(0, 0, iw, ih, PixelFormat.getIntArgbInstance(), buf, 0, iw);

    boolean changed = false;
    synchronized (frameLock) {
      if (latestFrame == null
          || latestFrame.width() != iw
          || latestFrame.height() != ih
          || !Arrays.equals(latestFrame.argb(), buf)) {
        latestFrame = new Frame(iw, ih, buf, ++frameSeq);
        changed = true;
      }
    }

    if (changed) {
      try {
        listener.onFrame();
      } catch (Throwable t) {
        logError("onFrame callback failed", t);
      }
    }
  }

  public Frame latestFrame() {
    synchronized (frameLock) {
      return latestFrame;
    }
  }

  public void setActive(boolean active) {
    this.active = active;
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get() || frameTimer == null) {
        return;
      }
      try {
        if (this.active) {
          lastSnapshotNs = 0L;
          frameTimer.start();
        } else {
          frameTimer.stop();
        }
      } catch (Throwable t) {
        logError("setActive failed", t);
      }
    });
  }

  public void setMaxFps(int fps) {
    this.maxFps = Math.max(1, fps);
  }

  public void loadUrl(String url, Map<String, String> headers) {
    if (destroyed.get()) {
      return;
    }
    String headerUa = null;
    if (headers != null) {
      for (Map.Entry<String, String> e : headers.entrySet()) {
        if (e.getKey() != null && e.getKey().equalsIgnoreCase("User-Agent") && e.getValue() != null) {
          headerUa = e.getValue();
          break;
        }
      }
    }
    final String overrideUa = headerUa;
    final String targetUrl = (url == null) ? "about:blank" : url;
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        if (overrideUa != null) {
          engine.setUserAgent(resolveUserAgent(overrideUa) + FxRuntime.uaToken(interceptorId));
        }
        engine.load(FxRuntime.toEngineUrl(targetUrl));
      } catch (Throwable t) {
        logError("loadUrl failed", t);
      }
    });
  }

  public void loadContent(String content, String mime, String baseUrl) {
    if (destroyed.get()) {
      return;
    }
    final String safeContent = (content != null) ? content : "";
    final String safeMime = (mime == null || mime.isEmpty()) ? "text/html" : mime;
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        if (baseUrl == null || baseUrl.isEmpty() || "about:blank".equalsIgnoreCase(baseUrl.trim())) {
          engine.loadContent(safeContent, safeMime);
        } else {
          String engineBase = FxRuntime.toEngineUrl(baseUrl);
          String baseTag = "<base href=\"" + escapeHtmlAttr(engineBase) + "\">";
          String withBase = insertBaseTag(safeContent, baseTag);
          engine.loadContent(withBase, safeMime);
        }
      } catch (Throwable t) {
        logError("loadContent failed", t);
      }
    });
  }

  public void evaluate(String script, Consumer<String> jsonResult) {
    if (destroyed.get()) {
      if (jsonResult != null) {
        FxRuntime.runLater(() -> {
          try {
            jsonResult.accept("null");
          } catch (Throwable t) {
            logError("evaluate callback failed", t);
          }
        });
      }
      return;
    }
    FxRuntime.runLater(() -> {
      String out = "null";
      if (!destroyed.get() && script != null) {
        try {
          String wrapped =
              "(function(){try{var r=eval("
                  + jsStringLiteral(script)
                  + ");return JSON.stringify(r===undefined?null:r);}catch(e){return 'null';}})()";
          Object res = engine.executeScript(wrapped);
          out = (res == null) ? "null" : res.toString();
        } catch (Throwable t) {
          logError("evaluate failed", t);
          out = "null";
        }
      }
      if (jsonResult != null) {
        try {
          jsonResult.accept(out);
        } catch (Throwable t) {
          logError("evaluate consumer failed", t);
        }
      }
    });
  }

  public void addJavascriptInterface(Object o, String name) {
    if (destroyed.get() || o == null || name == null || name.isEmpty()) {
      return;
    }
    synchronized (jsInterfaces) {
      jsInterfaces.put(name, o);
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get() || engine.getDocument() == null) {
        return;
      }
      try {
        Object winObj = engine.executeScript("window");
        if (winObj instanceof JSObject win) {
          win.setMember(name, o);
        }
      } catch (Throwable t) {
        logError("addJavascriptInterface(" + name + ") failed", t);
      }
    });
  }

  public void removeJavascriptInterface(String name) {
    if (name == null || name.isEmpty()) {
      return;
    }
    synchronized (jsInterfaces) {
      jsInterfaces.remove(name);
    }
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get() || engine.getDocument() == null) {
        return;
      }
      try {
        String keyLit = jsStringLiteral(name);
        engine.executeScript(
            "(function(){try{window[" + keyLit + "]=undefined;delete window[" + keyLit + "];}catch(e){}})()");
      } catch (Throwable t) {
        logError("removeJavascriptInterface(" + name + ") failed", t);
      }
    });
  }

  public void reload() {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        engine.reload();
      } catch (Throwable t) {
        logError("reload failed", t);
      }
    });
  }

  public void stopLoading() {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        engine.getLoadWorker().cancel();
      } catch (Throwable t) {
        logError("stopLoading failed", t);
      }
    });
  }

  public void goBack() {
    goBackOrForward(-1);
  }

  public void goForward() {
    goBackOrForward(1);
  }

  public void goBackOrForward(int steps) {
    if (destroyed.get() || steps == 0) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        WebHistory history = engine.getHistory();
        int idx = history.getCurrentIndex();
        int size = history.getEntries().size();
        int target = idx + steps;
        if (target >= 0 && target < size) {
          history.go(steps);
        }
      } catch (Throwable t) {
        logError("goBackOrForward(" + steps + ") failed", t);
      }
    });
  }

  public void clearHistory() {
    // JavaFX WebHistory exposes no public clear API; intentionally a best-effort no-op.
  }

  public String getUrl() {
    return currentUrl;
  }

  public String getTitle() {
    return title;
  }

  public int getProgress() {
    return progress;
  }

  public boolean canGoBack() {
    return canGoBack;
  }

  public boolean canGoForward() {
    return canGoForward;
  }

  public void setUserAgent(String ua) {
    if (destroyed.get()) {
      return;
    }
    final String resolved = resolveUserAgent(ua);
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        engine.setUserAgent(resolved + FxRuntime.uaToken(interceptorId));
      } catch (Throwable t) {
        logError("setUserAgent failed", t);
      }
    });
  }

  public void setJavaScriptEnabled(boolean enabled) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        engine.setJavaScriptEnabled(enabled);
      } catch (Throwable t) {
        logError("setJavaScriptEnabled failed", t);
      }
    });
  }

  public void resize(int w, int h, float density) {
    int cw = Math.max(1, w);
    int ch = Math.max(1, h);
    float cd = (density > 0f && Float.isFinite(density)) ? density : 1.0f;
    this.widthPx = cw;
    this.heightPx = ch;
    this.density = cd;
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        webView.setMinSize(cw, ch);
        webView.setPrefSize(cw, ch);
        webView.setMaxSize(cw, ch);
        webView.setZoom(cd);
        stage.setWidth(cw);
        stage.setHeight(ch);
      } catch (Throwable t) {
        logError("resize failed", t);
      }
    });
  }

  public void setBackgroundColor(int argb) {
    if (destroyed.get()) {
      return;
    }
    int a = (argb >>> 24) & 0xFF;
    int r = (argb >>> 16) & 0xFF;
    int g = (argb >>> 8) & 0xFF;
    int b = argb & 0xFF;
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        webView.setPageFill(Color.rgb(r, g, b, a / 255.0));
      } catch (Throwable t) {
        logError("setBackgroundColor failed", t);
      }
    });
  }

  public void touchDown(double x, double y) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        touchActive = true;
        scrolling = false;
        touchStartX = x;
        touchStartY = y;
        touchLastX = x;
        touchLastY = y;
        touchDownTimeNs = System.nanoTime();
        totalScrollX = 0.0;
        totalScrollY = 0.0;

        webView.requestFocus();

        MouseEvent moved = new MouseEvent(
            MouseEvent.MOUSE_MOVED,
            x, y, x, y,
            MouseButton.NONE,
            0,
            false, false, false, false,
            false, false, false,
            true, false, true,
            null);
        Event.fireEvent(webView, moved);

        MouseEvent pressed = new MouseEvent(
            MouseEvent.MOUSE_PRESSED,
            x, y, x, y,
            MouseButton.PRIMARY,
            1,
            false, false, false, false,
            true, false, false,
            true, false, true,
            null);
        Event.fireEvent(webView, pressed);
      } catch (Throwable t) {
        logError("touchDown failed", t);
      }
    });
  }

  public void touchMove(double x, double y) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get() || !touchActive) {
        return;
      }
      try {
        double threshold = 8.0 * density;
        if (!scrolling) {
          double dist = Math.hypot(x - touchStartX, y - touchStartY);
          if (dist <= threshold) {
            return;
          }
          scrolling = true;
          MouseEvent cancelPress = new MouseEvent(
              MouseEvent.MOUSE_RELEASED,
              touchStartX, touchStartY, touchStartX, touchStartY,
              MouseButton.PRIMARY,
              1,
              false, false, false, false,
              false, false, false,
              true, false, false,
              null);
          Event.fireEvent(webView, cancelPress);
        }

        double dx = x - touchLastX;
        double dy = y - touchLastY;
        touchLastX = x;
        touchLastY = y;
        if (dx == 0.0 && dy == 0.0) {
          return;
        }
        totalScrollX += dx;
        totalScrollY += dy;

        ScrollEvent scroll = new ScrollEvent(
            ScrollEvent.SCROLL,
            x, y, x, y,
            false, false, false, false,
            true, false,
            dx, dy,
            totalScrollX, totalScrollY,
            1.0, 1.0,
            ScrollEvent.HorizontalTextScrollUnits.NONE, 0.0,
            ScrollEvent.VerticalTextScrollUnits.NONE, 0.0,
            1,
            null);
        Event.fireEvent(webView, scroll);
      } catch (Throwable t) {
        logError("touchMove failed", t);
      }
    });
  }

  public void touchUp(double x, double y) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get() || !touchActive) {
        return;
      }
      try {
        if (!scrolling) {
          MouseEvent released = new MouseEvent(
              MouseEvent.MOUSE_RELEASED,
              x, y, x, y,
              MouseButton.PRIMARY,
              1,
              false, false, false, false,
              false, false, false,
              true, false, true,
              null);
          Event.fireEvent(webView, released);

          MouseEvent clicked = new MouseEvent(
              MouseEvent.MOUSE_CLICKED,
              x, y, x, y,
              MouseButton.PRIMARY,
              1,
              false, false, false, false,
              false, false, false,
              true, false, true,
              null);
          Event.fireEvent(webView, clicked);
        }
      } catch (Throwable t) {
        logError("touchUp failed", t);
      } finally {
        touchActive = false;
        scrolling = false;
        touchDownTimeNs = 0L;
        totalScrollX = 0.0;
        totalScrollY = 0.0;
      }
    });
  }

  public void wheel(double x, double y, float dxNotches, float dyNotches) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        double scale = 40.0 * density;
        double deltaX = dxNotches * scale;
        double deltaY = dyNotches * scale;
        ScrollEvent scroll = new ScrollEvent(
            ScrollEvent.SCROLL,
            x, y, x, y,
            false, false, false, false,
            false, false,
            deltaX, deltaY,
            deltaX, deltaY,
            1.0, 1.0,
            ScrollEvent.HorizontalTextScrollUnits.NONE, 0.0,
            ScrollEvent.VerticalTextScrollUnits.NONE, 0.0,
            0,
            null);
        Event.fireEvent(webView, scroll);
      } catch (Throwable t) {
        logError("wheel failed", t);
      }
    });
  }

  public void key(boolean down, KeyCode code, String text, boolean shift, boolean ctrl, boolean alt) {
    if (destroyed.get()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        KeyCode safeCode = (code != null) ? code : KeyCode.UNDEFINED;
        String safeText = (text != null) ? text : "";
        KeyEvent keyEvent = new KeyEvent(
            down ? KeyEvent.KEY_PRESSED : KeyEvent.KEY_RELEASED,
            KeyEvent.CHAR_UNDEFINED,
            safeText,
            safeCode,
            shift, ctrl, alt, false);
        Event.fireEvent(webView, keyEvent);

        if (down && !safeText.isEmpty() && !ctrl) {
          KeyEvent typed = new KeyEvent(
              KeyEvent.KEY_TYPED,
              safeText,
              "",
              KeyCode.UNDEFINED,
              shift, false, alt, false);
          Event.fireEvent(webView, typed);
        }
      } catch (Throwable t) {
        logError("key failed", t);
      }
    });
  }

  public void typeText(String s) {
    if (ShardWebView.DEBUG) System.out.println("[webview] typeText " + s);
    if (destroyed.get() || s == null || s.isEmpty()) {
      return;
    }
    FxRuntime.runLater(() -> {
      if (destroyed.get()) {
        return;
      }
      try {
        int i = 0;
        while (i < s.length()) {
          int cp = s.codePointAt(i);
          i += Character.charCount(cp);
          if (cp == '\n') {
            KeyEvent pressed = new KeyEvent(
                KeyEvent.KEY_PRESSED,
                KeyEvent.CHAR_UNDEFINED,
                "\r",
                KeyCode.ENTER,
                false, false, false, false);
            KeyEvent released = new KeyEvent(
                KeyEvent.KEY_RELEASED,
                KeyEvent.CHAR_UNDEFINED,
                "\r",
                KeyCode.ENTER,
                false, false, false, false);
            Event.fireEvent(webView, pressed);
            Event.fireEvent(webView, released);
          } else {
            String ch = new String(Character.toChars(cp));
            KeyEvent typed = new KeyEvent(
                KeyEvent.KEY_TYPED,
                ch,
                "",
                KeyCode.UNDEFINED,
                false, false, false, false);
            Event.fireEvent(webView, typed);
          }
        }
      } catch (Throwable t) {
        logError("typeText failed", t);
      }
    });
  }

  public void destroy() {
    if (!destroyed.compareAndSet(false, true)) {
      return;
    }
    try {
      FxRuntime.unregister(interceptorId);
    } catch (Throwable t) {
      logError("unregister failed", t);
    }
    synchronized (jsInterfaces) {
      jsInterfaces.clear();
    }
    FxRuntime.runLater(() -> {
      try {
        if (frameTimer != null) {
          frameTimer.stop();
        }
      } catch (Throwable t) {
        logError("stop frameTimer failed", t);
      }
      try {
        if (engine != null) {
          engine.loadContent("");
        }
      } catch (Throwable t) {
        logError("clear engine content failed", t);
      }
      try {
        if (stage != null) {
          stage.close();
        }
      } catch (Throwable t) {
        logError("stage close failed", t);
      }
      reuseImage = null;
    });
  }

  private static String resolveUserAgent(String ua) {
    return (ua == null || ua.isEmpty()) ? DEFAULT_USER_AGENT : ua;
  }

  private static String safeFromEngineUrl(String url) {
    if (url == null) {
      return "";
    }
    String mapped = FxRuntime.fromEngineUrl(url);
    return mapped != null ? mapped : "";
  }

  private static String insertBaseTag(String html, String baseTag) {
    Matcher m = HEAD_OPEN_PATTERN.matcher(html);
    if (m.find()) {
      return html.substring(0, m.end()) + baseTag + html.substring(m.end());
    }
    return baseTag + html;
  }

  private static String escapeHtmlAttr(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder sb = new StringBuilder(s.length() + 8);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '&' -> sb.append("&amp;");
        case '"' -> sb.append("&quot;");
        case '<' -> sb.append("&lt;");
        case '>' -> sb.append("&gt;");
        default -> sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String jsStringLiteral(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 16);
    sb.append('"');
    char prev = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        case '\b' -> sb.append("\\b");
        case '\f' -> sb.append("\\f");
        case '\u2028' -> sb.append("\\u2028");
        case '\u2029' -> sb.append("\\u2029");
        case '/' -> {
          if (prev == '<') {
            sb.append("\\/");
          } else {
            sb.append('/');
          }
        }
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
      prev = c;
    }
    sb.append('"');
    return sb.toString();
  }

  private static void logError(String msg, Throwable t) {
    System.out.println("[webview] " + msg + ": " + t);
  }
}
