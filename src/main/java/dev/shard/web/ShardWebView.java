package dev.shard.web;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ConsoleMessage;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javafx.scene.input.KeyCode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowWebView;

/**
 * Robolectric shadow backing {@link WebView} with a real JavaFX WebEngine via {@link FxWebPage}.
 *
 * <p>Registered via the {@code shadows=} line of the per-app robolectric.properties.
 */
@Implements(className = "android.webkit.WebView", isInAndroidSdk = false)
public class ShardWebView extends ShadowWebView {
  private static final int DEFAULT_WIDTH = 411;
  private static final int DEFAULT_HEIGHT = 840;
  private static final AtomicBoolean ASSET_OPENER_INSTALLED = new AtomicBoolean(false);

  @RealObject private WebView self;

  private final Paint whitePaint = createWhitePaint();
  private final Paint scalePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Rect destRect = new Rect();

  private Handler mainHandler;
  private FxWebPage page;
  private boolean destroyed;

  private volatile String requestedUrl;
  private volatile String originalUrl;
  private String lastAppliedUserAgent;
  private Boolean lastAppliedJsEnabled;
  private boolean hasBackgroundColor;
  private int backgroundColor;

  private Bitmap cachedBitmap;
  private long lastFrameSeq = Long.MIN_VALUE;
  private boolean paintedInOnDraw;
  static final boolean DEBUG = Boolean.getBoolean("shard.debug.webview");
  private int dbgPaints;

  private float lastTouchX;
  private float lastTouchY;

  private static Paint createWhitePaint() {
    Paint p = new Paint();
    p.setColor(Color.WHITE);
    p.setStyle(Paint.Style.FILL);
    return p;
  }

  private Handler mainHandler() {
    if (mainHandler == null) {
      mainHandler = new Handler(Looper.getMainLooper());
    }
    return mainHandler;
  }

  private void postMain(Runnable r) {
    mainHandler().post(r);
  }

  private void configureView() {
    if (self == null) return;
    self.setWillNotDraw(false);
    self.setFocusable(true);
    self.setFocusableInTouchMode(true);
  }

  private float density() {
    if (self != null && self.getResources() != null && self.getResources().getDisplayMetrics() != null) {
      float d = self.getResources().getDisplayMetrics().density;
      if (d > 0f) return d;
    }
    return 1.0f;
  }

  private void installAssetOpenerOnce() {
    if (self == null) return;
    Context ctx = self.getContext();
    if (ctx == null) return;
    Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
    if (ASSET_OPENER_INSTALLED.compareAndSet(false, true)) {
      FxRuntime.setAssetOpener(path -> openAndroidAssetOrResource(appCtx, path));
    }
  }

  private static InputStream openAndroidAssetOrResource(Context context, String rawPath) {
    if (rawPath == null || rawPath.isEmpty()) return null;
    String path = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
    try {
      if (path.startsWith("android_asset/")) {
        String assetPath = path.substring("android_asset/".length());
        return context.getAssets().open(assetPath);
      }
      if (path.startsWith("android_res/")) {
        String rest = path.substring("android_res/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash >= rest.length() - 1) return null;
        String type = rest.substring(0, slash);
        String name = rest.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        String nameWithoutExt = dot > 0 ? name.substring(0, dot) : name;
        Resources res = context.getResources();
        int id = res.getIdentifier(nameWithoutExt, type, context.getPackageName());
        if (id == 0) return null;
        return res.openRawResource(id);
      }
    } catch (Throwable ignored) {
      return null;
    }
    return null;
  }

  private String resolveCustomUserAgent() {
    WebSettings settings = getSettings();
    if (settings == null) return null;
    String ua = settings.getUserAgentString();
    if (ua == null || ua.isEmpty()) return null;
    try {
      String defaultUa = WebSettings.getDefaultUserAgent(self.getContext());
      if (ua.equals(defaultUa)) return null;
    } catch (Throwable ignored) {
      // Fall through and use configured user agent string.
    }
    return ua;
  }

  private FxWebPage ensurePage() {
    int w = self != null && self.getWidth() > 0 ? self.getWidth() : DEFAULT_WIDTH;
    int h = self != null && self.getHeight() > 0 ? self.getHeight() : DEFAULT_HEIGHT;
    return ensurePage(w, h);
  }

  private FxWebPage ensurePage(int widthPx, int heightPx) {
    if (destroyed) return null;
    if (page != null) return page;
    installAssetOpenerOnce();
    configureView();
    int w = widthPx > 0 ? widthPx : DEFAULT_WIDTH;
    int h = heightPx > 0 ? heightPx : DEFAULT_HEIGHT;
    String customUa = resolveCustomUserAgent();
    lastAppliedUserAgent = customUa;
    if (DEBUG) System.out.println("[webview] creating page " + w + "x" + h);
    page = new FxWebPage(new PageListener(), this::interceptRequest, w, h, density(), customUa);
    if (hasBackgroundColor) {
      page.setBackgroundColor(backgroundColor);
    }
    syncSettings();
    return page;
  }

  private void syncSettings() {
    FxWebPage p = page;
    WebSettings settings = getSettings();
    if (p == null || settings == null) return;
    boolean jsEnabled = settings.getJavaScriptEnabled();
    if (lastAppliedJsEnabled == null || lastAppliedJsEnabled != jsEnabled) {
      lastAppliedJsEnabled = jsEnabled;
      p.setJavaScriptEnabled(jsEnabled);
    }
    String customUa = resolveCustomUserAgent();
    if (customUa != null && !customUa.equals(lastAppliedUserAgent)) {
      lastAppliedUserAgent = customUa;
      p.setUserAgent(customUa);
    }
  }

  private void loadUrlInternal(String url, Map<String, String> headers) {
    FxWebPage p = ensurePage();
    if (p == null) return;
    syncSettings();
    requestedUrl = url;
    if (originalUrl == null && url != null) {
      originalUrl = url;
    }
    p.loadUrl(url, headers);
  }

  private static String decodeData(String data, String encoding) {
    if (data == null) return "";
    if ("base64".equalsIgnoreCase(encoding)) {
      byte[] bytes = Base64.getMimeDecoder().decode(data);
      return new String(bytes, StandardCharsets.UTF_8);
    }
    return data;
  }

  // ---- ShadowWebView overrides ----

  @Implementation
  protected void loadUrl(String url) {
    if (DEBUG) System.out.println("[webview] loadUrl " + url);
    super.loadUrl(url);
    loadUrlInternal(url, null);
  }

  @Implementation
  protected void loadUrl(String url, Map<String, String> additionalHttpHeaders) {
    super.loadUrl(url, additionalHttpHeaders);
    loadUrlInternal(url, additionalHttpHeaders);
  }

  @Implementation
  protected void loadDataWithBaseURL(
      String baseUrl, String data, String mimeType, String encoding, String historyUrl) {
    super.loadDataWithBaseURL(baseUrl, data, mimeType, encoding, historyUrl);
    FxWebPage p = ensurePage();
    if (p == null) return;
    syncSettings();
    String content = decodeData(data, encoding);
    String mime = (mimeType == null || mimeType.isEmpty()) ? "text/html" : mimeType;
    requestedUrl = baseUrl;
    if (originalUrl == null && baseUrl != null) {
      originalUrl = baseUrl;
    }
    p.loadContent(content, mime, baseUrl);
  }

  @Implementation
  protected void loadData(String data, String mimeType, String encoding) {
    super.loadData(data, mimeType, encoding);
    FxWebPage p = ensurePage();
    if (p == null) return;
    syncSettings();
    String content = decodeData(data, encoding);
    String mime = (mimeType == null || mimeType.isEmpty()) ? "text/html" : mimeType;
    requestedUrl = null;
    p.loadContent(content, mime, null);
  }

  @Implementation
  protected String getOriginalUrl() {
    if (originalUrl != null) return originalUrl;
    if (page != null) return page.getUrl();
    return super.getOriginalUrl();
  }

  @Implementation
  protected String getUrl() {
    return page != null ? page.getUrl() : super.getUrl();
  }

  @Implementation
  protected String getTitle() {
    return page != null ? page.getTitle() : super.getTitle();
  }

  @Implementation
  protected void addJavascriptInterface(Object obj, String interfaceName) {
    super.addJavascriptInterface(obj, interfaceName);
    FxWebPage p = ensurePage();
    if (p != null) {
      p.addJavascriptInterface(obj, interfaceName);
    }
  }

  @Implementation
  protected void removeJavascriptInterface(String name) {
    super.removeJavascriptInterface(name);
    if (page != null) {
      page.removeJavascriptInterface(name);
    }
  }

  @Implementation
  protected void reload() {
    if (page != null) {
      syncSettings();
      page.reload();
    }
  }

  @Implementation
  protected void destroy() {
    super.destroy();
    destroyed = true;
    FxWebPage p = page;
    page = null;
    if (p != null) {
      p.destroy();
    }
    cachedBitmap = null;
    lastFrameSeq = Long.MIN_VALUE;
  }

  @Implementation
  protected boolean canGoBack() {
    return page != null && page.canGoBack();
  }

  @Implementation
  protected boolean canGoForward() {
    return page != null && page.canGoForward();
  }

  @Implementation
  protected void goBack() {
    if (page != null) {
      page.goBack();
    }
  }

  @Implementation
  protected void goForward() {
    if (page != null) {
      page.goForward();
    }
  }

  @Implementation
  protected void goBackOrForward(int steps) {
    if (page != null) {
      page.goBackOrForward(steps);
    }
  }

  @Implementation
  protected void evaluateJavascript(String script, ValueCallback<String> callback) {
    FxWebPage p = ensurePage();
    if (p == null) return;
    syncSettings();
    p.evaluate(
        script,
        json -> {
          if (callback != null) {
            postMain(
                () -> {
                  try {
                    callback.onReceiveValue(json);
                  } catch (Throwable t) {
                    System.out.println("[webview] evaluateJavascript callback threw: " + t);
                  }
                });
          }
        });
  }

  @Implementation
  protected void setBackgroundColor(int color) {
    super.setBackgroundColor(color);
    backgroundColor = color;
    hasBackgroundColor = true;
    if (page != null) {
      page.setBackgroundColor(color);
    }
  }

  @Implementation
  protected void onPause() {
    if (page != null) {
      page.setActive(false);
    }
  }

  @Implementation
  protected void onResume() {
    if (page != null) {
      page.setActive(true);
    }
  }

  @Implementation
  protected void clearHistory() {
    if (page != null) {
      page.clearHistory();
    }
  }

  // ---- Additional WebView @Implementation methods ----

  @Implementation
  public int getProgress() {
    return page != null ? page.getProgress() : 0;
  }

  @Implementation
  public void stopLoading() {
    if (page != null) {
      page.stopLoading();
    }
  }

  @Implementation
  public void postUrl(String url, byte[] postData) {
    super.loadUrl(url);
    loadUrlInternal(url, null);
  }

  @Implementation
  protected void onDraw(Canvas c) {
    paintedInOnDraw = true;
    paintFrame(c);
  }

  @Implementation
  protected void dispatchDraw(Canvas c) {
    if (!paintedInOnDraw) {
      paintFrame(c);
    }
    paintedInOnDraw = false;
  }

  private void paintFrame(Canvas c) {
    if (c == null || self == null) return;
    int vw = self.getWidth();
    int vh = self.getHeight();
    int sx = self.getScrollX();
    int sy = self.getScrollY();

    FxWebPage p = page;
    FxWebPage.Frame frame = p != null ? p.latestFrame() : null;
    if (DEBUG && (dbgPaints++ % 60) == 0) {
      System.out.println("[webview] paint #" + dbgPaints + " view=" + vw + "x" + vh + " vis=" + self.getVisibility()
          + " shown=" + self.isShown() + " alpha=" + self.getAlpha() + " frame=" + (frame == null ? "null"
          : frame.width() + "x" + frame.height() + " seq=" + frame.seq()
          + " px=" + (frame.argb() == null ? "-" : Integer.toHexString(frame.argb()[frame.argb().length / 2]))));
    }
    if (frame == null || frame.width() <= 0 || frame.height() <= 0 || frame.argb() == null) {
      if (vw > 0 && vh > 0) {
        c.drawRect(sx, sy, sx + vw, sy + vh, whitePaint);
      } else {
        c.drawColor(Color.WHITE);
      }
      return;
    }

    int fw = frame.width();
    int fh = frame.height();
    if (cachedBitmap == null || cachedBitmap.getWidth() != fw || cachedBitmap.getHeight() != fh) {
      cachedBitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
      lastFrameSeq = Long.MIN_VALUE;
    }
    if (frame.seq() != lastFrameSeq) {
      cachedBitmap.setPixels(frame.argb(), 0, fw, 0, 0, fw, fh);
      lastFrameSeq = frame.seq();
    }

    if (vw <= 0 || vh <= 0 || (vw == fw && vh == fh)) {
      c.drawBitmap(cachedBitmap, sx, sy, null);
    } else {
      destRect.set(sx, sy, sx + vw, sy + vh);
      c.drawBitmap(cachedBitmap, null, destRect, scalePaint);
    }
  }

  private static java.lang.reflect.Method setMeasured;

  /** WebView.onMeasure delegates to the (absent) Chromium provider; behave like a plain View. */
  @Implementation
  protected void onMeasure(int widthSpec, int heightSpec) {
    int w = android.view.View.getDefaultSize(self.getMinimumWidth(), widthSpec);
    int h = android.view.View.getDefaultSize(self.getMinimumHeight(), heightSpec);
    if (DEBUG) System.out.println("[webview] onMeasure " + android.view.View.MeasureSpec.toString(widthSpec) + " " + android.view.View.MeasureSpec.toString(heightSpec) + " -> " + w + "x" + h);
    try {
      if (setMeasured == null) {
        setMeasured = android.view.View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
        setMeasured.setAccessible(true);
      }
      setMeasured.invoke(self, w, h);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static java.lang.invoke.MethodHandle viewSetFrame;

  /** WebView.setFrame delegates to the provider too; run View.setFrame (non-virtually). */
  @Implementation
  protected boolean setFrame(int left, int top, int right, int bottom) {
    try {
      if (viewSetFrame == null) {
        java.lang.invoke.MethodHandles.Lookup lk =
            java.lang.invoke.MethodHandles.privateLookupIn(WebView.class, java.lang.invoke.MethodHandles.lookup());
        viewSetFrame = lk.findSpecial(android.view.View.class, "setFrame",
            java.lang.invoke.MethodType.methodType(boolean.class, int.class, int.class, int.class, int.class),
            WebView.class);
      }
      return (boolean) viewSetFrame.invoke((WebView) self, left, top, right, bottom);
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  private static java.lang.invoke.MethodHandle groupRequestFocus;

  /** WebView.requestFocus(int, Rect) asks the provider; take focus like a normal ViewGroup. */
  @Implementation
  public boolean requestFocus(int direction, Rect previouslyFocusedRect) {
    try {
      if (groupRequestFocus == null) {
        java.lang.invoke.MethodHandles.Lookup lk =
            java.lang.invoke.MethodHandles.privateLookupIn(WebView.class, java.lang.invoke.MethodHandles.lookup());
        groupRequestFocus = lk.findSpecial(android.view.ViewGroup.class, "requestFocus",
            java.lang.invoke.MethodType.methodType(boolean.class, int.class, Rect.class), WebView.class);
      }
      boolean ok = (boolean) groupRequestFocus.invoke((WebView) self, direction, previouslyFocusedRect);
      return ok;
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  /** WebView.findFocus asks the provider; a WebView with focus is its own focused view. */
  @Implementation
  public android.view.View findFocus() {
    return self.isFocused() ? self : null;
  }

  @Implementation
  protected void onSizeChanged(int w, int h, int ow, int oh) {
    if (w <= 0 || h <= 0) return;
    FxWebPage p = ensurePage(w, h);
    if (p != null) {
      p.resize(w, h, density());
    }
  }

  @Implementation
  protected void onAttachedToWindow() {
    configureView();
    if (page != null) {
      page.setActive(true);
    }
  }

  @Implementation
  protected void onDetachedFromWindow() {
    if (page != null) {
      page.setActive(false);
    }
  }

  // ShadowView already has a void onTouchEvent filter, so bind by name.
  @Implementation(methodName = "onTouchEvent")
  public boolean webViewOnTouchEvent(MotionEvent ev) {
    if (ev == null) return false;
    FxWebPage p = page;
    if (p == null) return false;
    float x = ev.getX();
    float y = ev.getY();
    int act = ev.getActionMasked();
    if (act == MotionEvent.ACTION_DOWN) {
        self.requestFocus();
        lastTouchX = x;
        lastTouchY = y;
        p.touchDown(x, y);
      }
    else if (act == MotionEvent.ACTION_MOVE) {
        lastTouchX = x;
        lastTouchY = y;
        p.touchMove(x, y);
      }
    else if (act == MotionEvent.ACTION_UP) {
        lastTouchX = x;
        lastTouchY = y;
        p.touchUp(x, y);
      }
    else if (act == MotionEvent.ACTION_CANCEL) {p.touchUp(lastTouchX, lastTouchY);}
    return true;
  }

  @Implementation
  public boolean onGenericMotionEvent(MotionEvent ev) {
    if (ev == null || page == null) return false;
    if ((ev.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0
        && ev.getActionMasked() == MotionEvent.ACTION_SCROLL) {
      float dx = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
      float dy = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
      page.wheel(ev.getX(), ev.getY(), dx, dy);
      return true;
    }
    return false;
  }

  @Implementation
  public boolean dispatchKeyEvent(KeyEvent ev) {
    if (ev == null) return false;
    if (ev.getKeyCode() == KeyEvent.KEYCODE_BACK) {
      return false;
    }
    FxWebPage p = page;
    if (p == null) return false;
    int action = ev.getAction();
    if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
      return false;
    }
    boolean down = action == KeyEvent.ACTION_DOWN;
    KeyCode code = mapKeyCode(ev.getKeyCode());
    int unicode = ev.getUnicodeChar();
    String text =
        (unicode > 0 && !Character.isISOControl(unicode)) ? String.valueOf((char) unicode) : "";
    p.key(down, code, text, ev.isShiftPressed(), ev.isCtrlPressed(), ev.isAltPressed());
    return true;
  }

  @Implementation
  public boolean onCheckIsTextEditor() {
    return true;
  }

  @Implementation
  public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
    if (outAttrs != null) {
      outAttrs.inputType = InputType.TYPE_CLASS_TEXT;
      outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;
    }
    return new BaseInputConnection(self, false) {
      @Override
      public boolean commitText(CharSequence text, int newCursorPosition) {
        FxWebPage p = page;
        if (text != null && p != null) {
          p.typeText(text.toString());
        }
        return true;
      }

      @Override
      public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        FxWebPage p = page;
        if (p != null) {
          for (int i = 0; i < beforeLength; i++) {
            p.key(true, KeyCode.BACK_SPACE, "", false, false, false);
            p.key(false, KeyCode.BACK_SPACE, "", false, false, false);
          }
          for (int i = 0; i < afterLength; i++) {
            p.key(true, KeyCode.DELETE, "", false, false, false);
            p.key(false, KeyCode.DELETE, "", false, false, false);
          }
        }
        return true;
      }

      @Override
      public boolean sendKeyEvent(KeyEvent event) {
        return dispatchKeyEvent(event);
      }
    };
  }

  // ---- Interceptor & WebResourceRequest helpers ----

  @SuppressWarnings("deprecation")
  private FxRuntime.InterceptedResponse interceptRequest(FxRuntime.InterceptedRequest req) {
      if (DEBUG) System.out.println("[webview] intercept " + req.url());
    WebViewClient client = getWebViewClient();
    if (client == null || req == null) return null;

    WebResourceRequest androidReq =
        createWebResourceRequest(req.url(), req.method(), req.headers(), req.mainFrame());
    WebResourceResponse resp = null;
    try {
      resp = client.shouldInterceptRequest(self, androidReq);
    } catch (Throwable t) {
      System.out.println("[webview] shouldInterceptRequest(request) threw: " + t);
    }
    if (resp == null) {
      try {
        resp = client.shouldInterceptRequest(self, req.url());
      } catch (Throwable t) {
        System.out.println("[webview] shouldInterceptRequest(url) threw: " + t);
      }
    }
    if (resp == null) return null;

    int status = resp.getStatusCode();
    if (status <= 0) status = 200;
    String reason = resp.getReasonPhrase();
    if (reason == null || reason.isEmpty()) reason = "OK";
    Map<String, String> headers = resp.getResponseHeaders();
    return new FxRuntime.InterceptedResponse(
        status,
        reason,
        resp.getMimeType(),
        resp.getEncoding(),
        headers != null ? headers : Map.of(),
        resp.getData());
  }

  private static WebResourceRequest createWebResourceRequest(
      String url, String method, Map<String, String> headers, boolean mainFrame) {
    Uri uri = Uri.parse(url != null ? url : "");
    String httpMethod = (method == null || method.isEmpty()) ? "GET" : method;
    Map<String, String> requestHeaders = headers != null ? headers : Map.of();
    return new WebResourceRequest() {
      @Override
      public Uri getUrl() {
        return uri;
      }

      @Override
      public boolean isForMainFrame() {
        return mainFrame;
      }

      @Override
      public boolean isRedirect() {
        return false;
      }

      @Override
      public boolean hasGesture() {
        return false;
      }

      @Override
      public String getMethod() {
        return httpMethod;
      }

      @Override
      public Map<String, String> getRequestHeaders() {
        return requestHeaders;
      }
    };
  }

  // ---- FxWebPage.Listener marshalling ----

  private final class PageListener implements FxWebPage.Listener {
    @Override
    public void onPageStarted(String url) {
      if (DEBUG) System.out.println("[webview] started " + url);
      postMain(
          () -> {
            WebViewClient client = getWebViewClient();
            if (client == null) return;
            String reqUrl = requestedUrl;
            if (url != null && !url.equals(reqUrl)) {
              WebResourceRequest req = createWebResourceRequest(url, "GET", Map.of(), true);
              boolean overridden = false;
              try {
                overridden = client.shouldOverrideUrlLoading(self, req);
              } catch (Throwable t) {
                System.out.println("[webview] shouldOverrideUrlLoading threw: " + t);
              }
              if (overridden) {
                FxWebPage p = page;
                if (p != null) {
                  p.stopLoading();
                  if (p.canGoBack()) {
                    p.goBack();
                  }
                }
                return;
              }
            }
            try {
              client.onPageStarted(self, url, null);
            } catch (Throwable t) {
              System.out.println("[webview] onPageStarted threw: " + t);
            }
          });
    }

    @Override
    public void onPageFinished(String url) {
      if (DEBUG) System.out.println("[webview] finished " + url);
      postMain(
          () -> {
            WebViewClient client = getWebViewClient();
            if (client == null) return;
            try {
              client.onPageFinished(self, url);
            } catch (Throwable t) {
              System.out.println("[webview] onPageFinished threw: " + t);
            }
          });
    }

    @Override
    public void onProgress(int progress) {
      postMain(
          () -> {
            WebChromeClient chrome = getWebChromeClient();
            if (chrome == null) return;
            try {
              chrome.onProgressChanged(self, progress);
            } catch (Throwable t) {
              System.out.println("[webview] onProgressChanged threw: " + t);
            }
          });
    }

    @Override
    public void onTitle(String title) {
      postMain(
          () -> {
            WebChromeClient chrome = getWebChromeClient();
            if (chrome == null) return;
            try {
              chrome.onReceivedTitle(self, title);
            } catch (Throwable t) {
              System.out.println("[webview] onReceivedTitle threw: " + t);
            }
          });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onError(String description, String url) {
      System.out.println("[webview] error " + description + " " + url);
      postMain(
          () -> {
            WebViewClient client = getWebViewClient();
            if (client == null) return;
            try {
              client.onReceivedError(self, WebViewClient.ERROR_UNKNOWN, description, url);
            } catch (Throwable t) {
              System.out.println("[webview] onReceivedError threw: " + t);
            }
          });
    }

    @Override
    public void onConsole(String level, String message, int line, String source) {
      System.out.println("[webview] console." + level + ": " + message);
      postMain(
          () -> {
            WebChromeClient chrome = getWebChromeClient();
            if (chrome == null) return;
            ConsoleMessage cm =
                new ConsoleMessage(
                    message != null ? message : "",
                    source != null ? source : "",
                    line,
                    mapConsoleLevel(level));
            try {
              chrome.onConsoleMessage(cm);
            } catch (Throwable t) {
              System.out.println("[webview] onConsoleMessage threw: " + t);
            }
          });
    }

    @Override
    public void onFrame() {
      postMain(
          () -> {
            if (self != null) {
              self.postInvalidate();
            }
          });
    }

    @Override
    public void onAlert(String message) {
      System.out.println("[webview] alert: " + message);
    }

    @Override
    public void onHistoryChanged() {}
  }

  private static ConsoleMessage.MessageLevel mapConsoleLevel(String level) {
    if (level == null) return ConsoleMessage.MessageLevel.LOG;
    return switch (level.toLowerCase()) {
      case "error" -> ConsoleMessage.MessageLevel.ERROR;
      case "warn", "warning" -> ConsoleMessage.MessageLevel.WARNING;
      case "debug" -> ConsoleMessage.MessageLevel.DEBUG;
      case "tip" -> ConsoleMessage.MessageLevel.TIP;
      default -> ConsoleMessage.MessageLevel.LOG;
    };
  }

  private static KeyCode mapKeyCode(int keyCode) {
    if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
      return KeyCode.valueOf(String.valueOf((char) ('A' + (keyCode - KeyEvent.KEYCODE_A))));
    }
    if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
      return KeyCode.valueOf("DIGIT" + (keyCode - KeyEvent.KEYCODE_0));
    }
    if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) return KeyCode.ENTER;
    if (keyCode == KeyEvent.KEYCODE_DEL) return KeyCode.BACK_SPACE;
    if (keyCode == KeyEvent.KEYCODE_FORWARD_DEL) return KeyCode.DELETE;
    if (keyCode == KeyEvent.KEYCODE_TAB) return KeyCode.TAB;
    if (keyCode == KeyEvent.KEYCODE_ESCAPE) return KeyCode.ESCAPE;
    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) return KeyCode.LEFT;
    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return KeyCode.RIGHT;
    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) return KeyCode.UP;
    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return KeyCode.DOWN;
    if (keyCode == KeyEvent.KEYCODE_MOVE_HOME) return KeyCode.HOME;
    if (keyCode == KeyEvent.KEYCODE_MOVE_END) return KeyCode.END;
    if (keyCode == KeyEvent.KEYCODE_PAGE_UP) return KeyCode.PAGE_UP;
    if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) return KeyCode.PAGE_DOWN;
    if (keyCode == KeyEvent.KEYCODE_SPACE) return KeyCode.SPACE;
    return KeyCode.UNDEFINED;
  }
}
