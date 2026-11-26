package dev.shard.web;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.application.Platform;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

/** Process-wide JavaFX + network-interception runtime for SHARD's Android WebView emulation. */
public final class FxRuntime {

  public static final String ASSET_SCHEME = "shardasset";

  private static final String ASSET_FILE_PREFIX = "file:///android_asset/";
  private static final String RES_FILE_PREFIX = "file:///android_res/";
  private static final String ASSET_ENGINE_PREFIX = ASSET_SCHEME + "://app/android_asset/";
  private static final String RES_ENGINE_PREFIX = ASSET_SCHEME + "://app/android_res/";
  private static final Pattern UA_TOKEN_PATTERN = Pattern.compile("\\s*ShardWV/(\\d+)");

  private static final Object START_LOCK = new Object();
  private static volatile boolean started;
  private static volatile boolean factoryInstalled;

  private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
  private static final ConcurrentHashMap<Integer, Interceptor> INTERCEPTORS = new ConcurrentHashMap<>();
  private static volatile Function<String, InputStream> assetOpener;

  private static volatile URLStreamHandler defaultHttpHandler;
  private static volatile URLStreamHandler defaultHttpsHandler;

  private FxRuntime() {}

  public interface Interceptor {
    InterceptedResponse intercept(InterceptedRequest req);
  }

  public record InterceptedRequest(
      String url,
      String method,
      Map<String, String> headers,
      boolean mainFrame) {}

  public record InterceptedResponse(
      int status,
      String reason,
      String mimeType,
      String encoding,
      Map<String, String> headers,
      InputStream data) {}

  public static void ensureStarted() {
    if (started) {
      return;
    }
    // JavaFX 18+ WebKit loads http(s) via java.net.http.HttpClient, bypassing URL handlers, which
    // would skip WebViewClient.shouldInterceptRequest. Force the URLConnection loader.
    System.setProperty("com.sun.webkit.useHTTP2Loader", "false");
    synchronized (START_LOCK) {
      if (started) {
        return;
      }
      Platform.setImplicitExit(false);
      CountDownLatch latch = new CountDownLatch(1);
      try {
        Platform.startup(latch::countDown);
      } catch (IllegalStateException alreadyStarted) {
        latch.countDown();
      }
      try {
        if (!latch.await(20, TimeUnit.SECONDS)) {
          throw new RuntimeException("JavaFX platform startup timed out after 20s");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException("Interrupted waiting for JavaFX platform startup", e);
      }
      installUrlHandlerFactory();
      started = true;
    }
  }

  public static void runLater(Runnable r) {
    Objects.requireNonNull(r, "r");
    Platform.runLater(r);
  }

  public static <T> T callAndWait(Callable<T> c, long timeoutMs) {
    Objects.requireNonNull(c, "c");
    if (Platform.isFxApplicationThread()) {
      try {
        return c.call();
      } catch (RuntimeException re) {
        throw re;
      } catch (Exception e) {
        throw new RuntimeException("FX call failed", e);
      }
    }
    FutureTask<T> task = new FutureTask<>(c);
    Platform.runLater(task);
    try {
      return timeoutMs > 0 ? task.get(timeoutMs, TimeUnit.MILLISECONDS) : task.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Interrupted waiting for FX thread", e);
    } catch (TimeoutException e) {
      task.cancel(true);
      throw new RuntimeException("Timed out waiting for FX thread after " + timeoutMs + "ms", e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new RuntimeException("FX call failed", cause != null ? cause : e);
    }
  }

  public static int register(Interceptor i) {
    Objects.requireNonNull(i, "interceptor");
    int id = NEXT_ID.getAndIncrement();
    INTERCEPTORS.put(id, i);
    return id;
  }

  public static void unregister(int id) {
    INTERCEPTORS.remove(id);
  }

  public static String uaToken(int id) {
    return " ShardWV/" + id;
  }

  public static void setAssetOpener(Function<String, InputStream> opener) {
    assetOpener = opener;
  }

  public static String toEngineUrl(String url) {
    if (url == null) {
      return null;
    }
    if (url.startsWith(ASSET_FILE_PREFIX)) {
      return ASSET_ENGINE_PREFIX + url.substring(ASSET_FILE_PREFIX.length());
    }
    if (url.startsWith(RES_FILE_PREFIX)) {
      return RES_ENGINE_PREFIX + url.substring(RES_FILE_PREFIX.length());
    }
    return url;
  }

  public static String fromEngineUrl(String url) {
    if (url == null) {
      return null;
    }
    if (url.startsWith(ASSET_ENGINE_PREFIX)) {
      return ASSET_FILE_PREFIX + url.substring(ASSET_ENGINE_PREFIX.length());
    }
    if (url.startsWith(RES_ENGINE_PREFIX)) {
      return RES_FILE_PREFIX + url.substring(RES_ENGINE_PREFIX.length());
    }
    return url;
  }

  private static void installUrlHandlerFactory() {
    if (factoryInstalled) {
      return;
    }
    factoryInstalled = true;
    defaultHttpHandler = captureDefaultHandler("http://x/");
    defaultHttpsHandler = captureDefaultHandler("https://x/");
    try {
      URL.setURLStreamHandlerFactory(proto -> {
        if (proto == null) {
          return null;
        }
        String p = proto.toLowerCase(Locale.ROOT);
        if ("http".equals(p) && defaultHttpHandler != null) {
          return new InterceptingHandler(defaultHttpHandler);
        }
        if ("https".equals(p) && defaultHttpsHandler != null) {
          return new InterceptingHandler(defaultHttpsHandler);
        }
        if (ASSET_SCHEME.equals(p)) {
          return new AssetHandler();
        }
        return null;
      });
    } catch (Error e) {
      System.out.println("[webview] request interception unavailable: " + e);
    }
  }

  private static URLStreamHandler captureDefaultHandler(String sampleUrl) {
    try {
      URL u = URI.create(sampleUrl).toURL();
      Field f = URL.class.getDeclaredField("handler");
      f.setAccessible(true);
      return (URLStreamHandler) f.get(u);
    } catch (Throwable t) {
      System.out.println("[webview] failed to capture default handler for " + sampleUrl + ": " + t);
      return null;
    }
  }

  private static String stripUaToken(String ua) {
    if (ua == null) {
      return null;
    }
    return UA_TOKEN_PATTERN.matcher(ua).replaceAll("").trim();
  }

  private static int parsePageId(String ua) {
    if (ua == null) {
      return -1;
    }
    Matcher m = UA_TOKEN_PATTERN.matcher(ua);
    if (m.find()) {
      try {
        return Integer.parseInt(m.group(1));
      } catch (NumberFormatException ignored) {
        return -1;
      }
    }
    return -1;
  }

  private static boolean isTextualMime(String mime) {
    String lower = mime.toLowerCase(Locale.ROOT);
    return lower.startsWith("text/") || lower.contains("javascript") || lower.contains("json");
  }

  private static String guessAssetContentType(String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
      return "text/javascript";
    }
    if (lower.endsWith(".css")) {
      return "text/css";
    }
    if (lower.endsWith(".json")) {
      return "application/json";
    }
    if (lower.endsWith(".svg")) {
      return "image/svg+xml";
    }
    if (lower.endsWith(".wasm")) {
      return "application/wasm";
    }
    if (lower.endsWith(".woff2")) {
      return "font/woff2";
    }
    String guessed = URLConnection.guessContentTypeFromName(path);
    return guessed != null ? guessed : "application/octet-stream";
  }

  private static final class AssetHandler extends URLStreamHandler {
    @Override
    protected URLConnection openConnection(URL u) {
      return new AssetConnection(u);
    }
  }

  private static final class AssetConnection extends URLConnection {
    private InputStream stream;
    private String contentType;

    AssetConnection(URL url) {
      super(url);
    }

    private String decodedAssetPath() {
      String raw = url.getPath();
      if (raw == null) {
        return "";
      }
      if (raw.startsWith("/")) {
        raw = raw.substring(1);
      }
      return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    @Override
    public synchronized void connect() throws IOException {
      if (connected) {
        return;
      }
      String path = decodedAssetPath();
      Function<String, InputStream> opener = assetOpener;
      InputStream in = opener != null ? opener.apply(path) : null;
      if (in == null) {
        throw new FileNotFoundException("Asset not found: " + path);
      }
      this.stream = in;
      this.contentType = guessAssetContentType(path);
      this.connected = true;
    }

    @Override
    public synchronized InputStream getInputStream() throws IOException {
      connect();
      return stream;
    }

    @Override
    public String getContentType() {
      if (contentType == null) {
        contentType = guessAssetContentType(decodedAssetPath());
      }
      return contentType;
    }

    @Override
    public long getContentLengthLong() {
      return -1L;
    }

    @Override
    public String getHeaderField(String name) {
      if ("content-type".equalsIgnoreCase(name)) {
        return getContentType();
      }
      return null;
    }
  }

  private static final class InterceptingHandler extends URLStreamHandler {
    private final URLStreamHandler defaultHandler;

    InterceptingHandler(URLStreamHandler defaultHandler) {
      this.defaultHandler = defaultHandler;
    }

    @Override
    protected URLConnection openConnection(URL u) {
      return new InterceptingConnection(u, defaultHandler, null);
    }

    @Override
    protected URLConnection openConnection(URL u, Proxy p) {
      return new InterceptingConnection(u, defaultHandler, p);
    }
  }

  private static final class InterceptingConnection extends HttpsURLConnection {
    private final URLStreamHandler defaultHandler;
    private final Proxy proxy;
    private final Map<String, List<String>> requestProps = new LinkedHashMap<>();
    private ByteArrayOutputStream requestBody;
    private HostnameVerifier localHostnameVerifier;
    private SSLSocketFactory localSslSocketFactory;

    private boolean resolved;
    private IOException resolutionError;
    private HttpURLConnection delegate;

    private boolean intercepted;
    private int interceptedStatus = 200;
    private String interceptedReason = "OK";
    private InputStream interceptedStream;
    private final List<Map.Entry<String, String>> interceptedHeaderList = new ArrayList<>();
    private final Map<String, String> interceptedHeaderLookup = new LinkedHashMap<>();
    private Map<String, List<String>> interceptedHeaderFields = Collections.emptyMap();

    InterceptingConnection(URL url, URLStreamHandler defaultHandler, Proxy proxy) {
      super(url);
      this.defaultHandler = defaultHandler;
      this.proxy = proxy;
    }

    private String findRequestPropKey(String key) {
      for (String existing : requestProps.keySet()) {
        if (existing.equalsIgnoreCase(key)) {
          return existing;
        }
      }
      return null;
    }

    @Override
    public synchronized void setRequestProperty(String key, String value) {
      if (key == null) {
        return;
      }
      String existing = findRequestPropKey(key);
      if (existing != null) {
        requestProps.remove(existing);
      }
      List<String> list = new ArrayList<>(1);
      list.add(value);
      requestProps.put(key, list);
    }

    @Override
    public synchronized void addRequestProperty(String key, String value) {
      if (key == null) {
        return;
      }
      String existing = findRequestPropKey(key);
      if (existing != null) {
        requestProps.get(existing).add(value);
      } else {
        List<String> list = new ArrayList<>(1);
        list.add(value);
        requestProps.put(key, list);
      }
    }

    @Override
    public synchronized String getRequestProperty(String key) {
      if (key == null) {
        return null;
      }
      String existing = findRequestPropKey(key);
      if (existing == null) {
        return null;
      }
      List<String> vals = requestProps.get(existing);
      return (vals == null || vals.isEmpty()) ? null : vals.get(vals.size() - 1);
    }

    @Override
    public synchronized Map<String, List<String>> getRequestProperties() {
      Map<String, List<String>> copy = new LinkedHashMap<>();
      for (Map.Entry<String, List<String>> e : requestProps.entrySet()) {
        copy.put(e.getKey(), Collections.unmodifiableList(new ArrayList<>(e.getValue())));
      }
      return Collections.unmodifiableMap(copy);
    }

    @Override
    public void setHostnameVerifier(HostnameVerifier v) {
      this.localHostnameVerifier = v;
      super.setHostnameVerifier(v);
    }

    @Override
    public void setSSLSocketFactory(SSLSocketFactory sf) {
      this.localSslSocketFactory = sf;
      super.setSSLSocketFactory(sf);
    }

    @Override
    public synchronized OutputStream getOutputStream() throws IOException {
      if (resolved && delegate != null) {
        return delegate.getOutputStream();
      }
      if (requestBody == null) {
        requestBody = new ByteArrayOutputStream();
      }
      return requestBody;
    }

    private synchronized void ensureResolved() throws IOException {
      if (resolved) {
        if (resolutionError != null) {
          throw resolutionError;
        }
        return;
      }
      resolved = true;
      connected = true;
      try {
        resolveInternal();
      } catch (IOException ioe) {
        resolutionError = ioe;
        throw ioe;
      } catch (Throwable t) {
        IOException ioe = new IOException("Connection resolution failed for " + url, t);
        resolutionError = ioe;
        throw ioe;
      }
    }

    private void resolveQuietly() {
      try {
        ensureResolved();
      } catch (IOException ignored) {
        // Stored in resolutionError for I/O methods.
      }
    }

    @SuppressWarnings("deprecation")
    private void resolveInternal() throws IOException {
      String ua = getRequestProperty("User-Agent");
      int pageId = parsePageId(ua);
      Interceptor interceptor = pageId > 0 ? INTERCEPTORS.get(pageId) : null;

      if (interceptor != null) {
        Map<String, String> cleanHeaders = new LinkedHashMap<>();
        boolean mainFrame = false;
        for (Map.Entry<String, List<String>> e : requestProps.entrySet()) {
          String k = e.getKey();
          String v = String.join(", ", e.getValue());
          if ("User-Agent".equalsIgnoreCase(k)) {
            v = stripUaToken(v);
          } else if ("Accept".equalsIgnoreCase(k) && v.toLowerCase(Locale.ROOT).contains("text/html")) {
            mainFrame = true;
          }
          cleanHeaders.put(k, v);
        }
        InterceptedRequest req = new InterceptedRequest(
            url.toString(), getRequestMethod(), Collections.unmodifiableMap(cleanHeaders), mainFrame);
        InterceptedResponse resp = null;
        try {
          resp = interceptor.intercept(req);
        } catch (Throwable t) {
          System.out.println("[webview] interceptor error for " + url + ": " + t);
        }
        if (resp != null) {
          setupInterceptedResponse(resp);
          return;
        }
      }

      URL realUrl = new URL(null, url.toString(), defaultHandler);
      URLConnection raw = proxy != null ? realUrl.openConnection(proxy) : realUrl.openConnection();
      HttpURLConnection real = (HttpURLConnection) raw;

      if (real instanceof HttpsURLConnection https) {
        if (localHostnameVerifier != null) {
          https.setHostnameVerifier(localHostnameVerifier);
        }
        if (localSslSocketFactory != null) {
          https.setSSLSocketFactory(localSslSocketFactory);
        }
      }

      real.setRequestMethod(getRequestMethod());
      real.setConnectTimeout(getConnectTimeout());
      real.setReadTimeout(getReadTimeout());
      real.setInstanceFollowRedirects(getInstanceFollowRedirects());
      real.setUseCaches(getUseCaches());
      real.setDoInput(getDoInput());

      boolean hasBody = requestBody != null && requestBody.size() > 0;
      real.setDoOutput(getDoOutput() || hasBody);

      for (Map.Entry<String, List<String>> e : requestProps.entrySet()) {
        String k = e.getKey();
        boolean isUa = "User-Agent".equalsIgnoreCase(k);
        boolean first = true;
        for (String val : e.getValue()) {
          String v = isUa ? stripUaToken(val) : val;
          if (first) {
            real.setRequestProperty(k, v);
            first = false;
          } else {
            real.addRequestProperty(k, v);
          }
        }
      }

      if (hasBody) {
        try (OutputStream os = real.getOutputStream()) {
          requestBody.writeTo(os);
          os.flush();
        }
      } else {
        real.connect();
      }
      this.delegate = real;
    }

    private void setupInterceptedResponse(InterceptedResponse resp) {
      this.intercepted = true;
      this.interceptedStatus = resp.status() > 0 ? resp.status() : 200;
      this.interceptedReason = (resp.reason() != null && !resp.reason().isEmpty()) ? resp.reason() : "OK";
      this.interceptedStream = resp.data() != null ? resp.data() : InputStream.nullInputStream();

      String statusLine = "HTTP/1.1 " + interceptedStatus + " " + interceptedReason;
      interceptedHeaderList.add(Map.entry("", statusLine));

      Map<String, List<String>> fieldsMap = new LinkedHashMap<>();
      fieldsMap.put(null, List.of(statusLine));

      boolean hasContentType = false;
      if (resp.headers() != null) {
        for (Map.Entry<String, String> e : resp.headers().entrySet()) {
          if (e.getKey() == null || e.getValue() == null) {
            continue;
          }
          if ("content-type".equalsIgnoreCase(e.getKey())) {
            hasContentType = true;
          }
          addInterceptedHeader(e.getKey(), e.getValue(), fieldsMap);
        }
      }

      if (!hasContentType && resp.mimeType() != null && !resp.mimeType().isEmpty()) {
        String ct = resp.mimeType();
        if (resp.encoding() != null && !resp.encoding().isEmpty() && isTextualMime(ct)
            && !ct.toLowerCase(Locale.ROOT).contains("charset=")) {
          ct = ct + "; charset=" + resp.encoding();
        }
        addInterceptedHeader("Content-Type", ct, fieldsMap);
      }

      Map<String, List<String>> unmodifiable = new LinkedHashMap<>();
      for (Map.Entry<String, List<String>> e : fieldsMap.entrySet()) {
        unmodifiable.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
      }
      this.interceptedHeaderFields = Collections.unmodifiableMap(unmodifiable);
    }

    private void addInterceptedHeader(String name, String value, Map<String, List<String>> fieldsMap) {
      interceptedHeaderList.add(Map.entry(name, value));
      interceptedHeaderLookup.put(name.toLowerCase(Locale.ROOT), value);
      fieldsMap.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    }

    @Override
    public void connect() throws IOException {
      ensureResolved();
    }

    @Override
    public InputStream getInputStream() throws IOException {
      ensureResolved();
      if (intercepted) {
        if (interceptedStatus >= 400) {
          throw new IOException("HTTP " + interceptedStatus + " " + interceptedReason + " for " + url);
        }
        return interceptedStream;
      }
      return delegate.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
      resolveQuietly();
      if (intercepted) {
        return interceptedStatus >= 400 ? interceptedStream : null;
      }
      return delegate != null ? delegate.getErrorStream() : null;
    }

    @Override
    public int getResponseCode() throws IOException {
      ensureResolved();
      return intercepted ? interceptedStatus : delegate.getResponseCode();
    }

    @Override
    public String getResponseMessage() throws IOException {
      ensureResolved();
      return intercepted ? interceptedReason : delegate.getResponseMessage();
    }

    @Override
    public String getHeaderField(String name) {
      resolveQuietly();
      if (intercepted) {
        if (name == null) {
          return interceptedHeaderList.isEmpty() ? null : interceptedHeaderList.get(0).getValue();
        }
        return interceptedHeaderLookup.get(name.toLowerCase(Locale.ROOT));
      }
      return delegate != null ? delegate.getHeaderField(name) : null;
    }

    @Override
    public String getHeaderField(int n) {
      resolveQuietly();
      if (intercepted) {
        if (n < 0 || n >= interceptedHeaderList.size()) {
          return null;
        }
        return interceptedHeaderList.get(n).getValue();
      }
      return delegate != null ? delegate.getHeaderField(n) : null;
    }

    @Override
    public String getHeaderFieldKey(int n) {
      resolveQuietly();
      if (intercepted) {
        if (n <= 0 || n >= interceptedHeaderList.size()) {
          return null;
        }
        return interceptedHeaderList.get(n).getKey();
      }
      return delegate != null ? delegate.getHeaderFieldKey(n) : null;
    }

    @Override
    public Map<String, List<String>> getHeaderFields() {
      resolveQuietly();
      if (intercepted) {
        return interceptedHeaderFields;
      }
      return delegate != null ? delegate.getHeaderFields() : Collections.emptyMap();
    }

    @Override
    public String getContentType() {
      resolveQuietly();
      if (intercepted) {
        return interceptedHeaderLookup.get("content-type");
      }
      return delegate != null ? delegate.getContentType() : null;
    }

    @Override
    public String getContentEncoding() {
      resolveQuietly();
      if (intercepted) {
        return interceptedHeaderLookup.get("content-encoding");
      }
      return delegate != null ? delegate.getContentEncoding() : null;
    }

    @Override
    public long getContentLengthLong() {
      resolveQuietly();
      if (intercepted) {
        String cl = interceptedHeaderLookup.get("content-length");
        if (cl != null) {
          try {
            return Long.parseLong(cl.trim());
          } catch (NumberFormatException ignored) {
            return -1L;
          }
        }
        return -1L;
      }
      return delegate != null ? delegate.getContentLengthLong() : -1L;
    }

    @Override
    public int getContentLength() {
      long len = getContentLengthLong();
      return (len > Integer.MAX_VALUE) ? -1 : (int) len;
    }

    @Override
    public long getDate() {
      resolveQuietly();
      if (intercepted) {
        return getHeaderFieldDate("date", 0L);
      }
      return delegate != null ? delegate.getDate() : 0L;
    }

    @Override
    public long getExpiration() {
      resolveQuietly();
      if (intercepted) {
        return getHeaderFieldDate("expires", 0L);
      }
      return delegate != null ? delegate.getExpiration() : 0L;
    }

    @Override
    public long getLastModified() {
      resolveQuietly();
      if (intercepted) {
        return getHeaderFieldDate("last-modified", 0L);
      }
      return delegate != null ? delegate.getLastModified() : 0L;
    }

    @Override
    public URL getURL() {
      if (delegate != null) {
        return delegate.getURL();
      }
      return super.getURL();
    }

    @Override
    public boolean usingProxy() {
      if (delegate != null) {
        return delegate.usingProxy();
      }
      return proxy != null && proxy.type() != Proxy.Type.DIRECT;
    }

    @Override
    public void disconnect() {
      if (delegate != null) {
        delegate.disconnect();
      }
      if (interceptedStream != null) {
        try {
          interceptedStream.close();
        } catch (IOException ignored) {
          // Ignore close error on disconnect.
        }
      }
    }

    @Override
    public String getCipherSuite() {
      resolveQuietly();
      return delegate instanceof HttpsURLConnection https ? https.getCipherSuite() : null;
    }

    @Override
    public Certificate[] getLocalCertificates() {
      resolveQuietly();
      return delegate instanceof HttpsURLConnection https ? https.getLocalCertificates() : new Certificate[0];
    }

    @Override
    public Certificate[] getServerCertificates() throws SSLPeerUnverifiedException {
      resolveQuietly();
      return delegate instanceof HttpsURLConnection https ? https.getServerCertificates() : new Certificate[0];
    }

    @Override
    public Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
      resolveQuietly();
      return delegate instanceof HttpsURLConnection https ? https.getPeerPrincipal() : null;
    }

    @Override
    public Principal getLocalPrincipal() {
      resolveQuietly();
      return delegate instanceof HttpsURLConnection https ? https.getLocalPrincipal() : null;
    }
  }
}
