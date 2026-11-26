package dev.shard.host;

import android.app.Application;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.shadows.ShadowViewRootImpl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Software compositor for the SHARD sandbox world.
 *
 * <p>Enumerates all attached Android windows via {@code android.view.WindowManagerGlobal},
 * computes screen bounds, sorts bottom-to-top by window layer, renders each visible root
 * (plus dim-behind scrims and Robolectric {@link Toast} overlays) into a reusable ARGB_8888
 * frame buffer, and tracks redraw dirtiness with minimal per-frame allocation.
 */
public final class Compositor {

    /**
     * Snapshot of a single visible, laid-out Android window managed by {@code WindowManagerGlobal}.
     */
    public static final class Win {
        public final View root;
        public final Object viewRootImpl;
        public final WindowManager.LayoutParams lp;
        public final Rect bounds;

        public Win(View root, Object viewRootImpl, WindowManager.LayoutParams lp, Rect bounds) {
            this.root = root;
            this.viewRootImpl = viewRootImpl;
            this.lp = lp;
            this.bounds = bounds;
        }

        public boolean focusable() {
            return lp == null || (lp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0;
        }

        public boolean touchModal() {
            return lp == null || (lp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) == 0;
        }

        public boolean watchOutside() {
            return lp != null && (lp.flags & WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0;
        }
    }

    private static final long TOAST_SHORT_MS = 2000L;
    private static final long TOAST_LONG_MS = 3500L;
    private static final long TOAST_FADE_IN_MS = 150L;
    private static final long TOAST_FADE_OUT_MS = 300L;
    private static final int TOAST_BG_BASE_ALPHA = 0xE6;
    private static final int TOAST_BG_RGB = 0x32;

    // Logical viewport size in physical pixels
    private int width;
    private int height;
    private Predicate<View> hiddenFilter = v -> false;

    // Cached WindowManagerGlobal reflection handles
    private boolean reflectionInitialized;
    private boolean reflectionOk;
    private Object wmgInstance;
    private Object wmgLock;
    private Field mViewsField;
    private Field mRootsField;
    private Field mParamsField;

    // Reusable raw snapshot buffers (avoids allocations per frame)
    private View[] tmpViews = new View[16];
    private Object[] tmpRoots = new Object[16];
    private WindowManager.LayoutParams[] tmpParams = new WindowManager.LayoutParams[16];
    private int[] sortedIndices = new int[16];
    private int prevTmpCount;

    // Reusable query/render lists and Rect scratchpads
    private final ArrayList<Win> queryWinList = new ArrayList<>(16);
    private final ArrayList<Win> renderWinList = new ArrayList<>(16);
    private final Rect containerRect = new Rect();
    private final Rect tmpBoundsRect = new Rect();

    // Reusable render surface (lazily allocated and resized)
    private Bitmap frame;
    private Canvas frameCanvas;
    private int frameWidth;
    private int frameHeight;

    // Redraw tracking state from the previous completed render
    private boolean hasRenderedOnce;
    private boolean sizeDirty;
    private int lastRenderedWidth = -1;
    private int lastRenderedHeight = -1;
    private long renderGeneration;
    private View[] lastRenderedRoots = new View[16];
    private Rect[] lastRenderedBounds = initRectArray(16);
    private int[] lastRenderedDimAlpha = new int[16];
    private long[] lastRenderedGen = new long[16];
    private int lastRenderedCount;
    private boolean lastRenderedHadToast;

    // Draw failure deduplication (log once per root class)
    private final Set<String> loggedDrawFailures = new HashSet<>();

    // Robolectric toast overlay tracking and reusable drawing objects
    private Toast lastToast;
    private String toastText;
    private View toastView;
    private long toastStartUptime;
    private long toastDurationMs;

    private final TextPaint toastTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint toastBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF toastBgRect = new RectF();
    private StaticLayout cachedToastLayout;
    private Toast cachedToastLayoutOwner;
    private String cachedToastLayoutText;
    private int cachedToastLayoutMaxWidth = -1;
    private float cachedToastLayoutDensity = -1f;
    private float cachedToastContentWidth;

    public Compositor(int width, int height) {
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.toastTextPaint.setColor(Color.WHITE);
        this.toastBgPaint.setStyle(Paint.Style.FILL);
    }

    public void setSize(int width, int height) {
        int w = Math.max(0, width);
        int h = Math.max(0, height);
        if (this.width != w || this.height != h) {
            this.width = w;
            this.height = h;
            this.sizeDirty = true;
        }
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public void setHiddenFilter(Predicate<View> hidden) {
        this.hiddenFilter = (hidden != null) ? hidden : (v -> false);
    }

    /**
     * Returns all visible, laid-out, non-hidden windows ordered bottom-to-top by layer and add order.
     */
    public List<Win> windows() {
        collectWindows(queryWinList, width, height);
        if (queryWinList.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(queryWinList);
    }

    private final java.util.Map<Object, Long> focusRequests = new java.util.WeakHashMap<>();
    private static java.lang.reflect.Method windowFocusChanged;

    /**
     * Keeps Android window focus consistent with the host: while the host window is focused, the
     * topmost focusable window owns window focus and every other window does not. Transient window
     * churn (menus, popups, toasts) can otherwise leave no window focused, and ViewRootImpl then
     * drops every key event ("no window focus"). Requests are rate-limited per window because
     * ViewRootImpl applies them asynchronously.
     */
    public void syncWindowFocus(boolean hostFocused) {
        if (!hostFocused) {
            return;
        }
        List<Win> wins = windows();
        if (wins.isEmpty()) {
            return;
        }
        Win target = focusedWindow();
        long now = System.nanoTime();
        for (Win w : wins) {
            if (w.viewRootImpl == null) {
                continue;
            }
            boolean want = w == target;
            if (w.root.hasWindowFocus() == want) {
                focusRequests.remove(w.viewRootImpl);
                continue;
            }
            Long last = focusRequests.get(w.viewRootImpl);
            if (last != null && now - last < 300_000_000L) {
                continue;
            }
            try {
                if (windowFocusChanged == null) {
                    windowFocusChanged =
                        w.viewRootImpl.getClass().getMethod("windowFocusChanged", boolean.class);
                }
                windowFocusChanged.invoke(w.viewRootImpl, want);
                focusRequests.put(w.viewRootImpl, now);
            } catch (ReflectiveOperationException | RuntimeException e) {
                System.out.println("[shard] windowFocusChanged failed: " + e);
            }
        }
    }

    /**
     * Returns the topmost visible window, or {@code null} if none exist.
     */
    public Win topWindow() {
        collectWindows(queryWinList, width, height);
        int n = queryWinList.size();
        return n > 0 ? queryWinList.get(n - 1) : null;
    }

    /**
     * Returns the topmost focusable window, falling back to {@link #topWindow()} if none are focusable.
     */
    public Win focusedWindow() {
        collectWindows(queryWinList, width, height);
        int n = queryWinList.size();
        if (n == 0) {
            return null;
        }
        for (int i = n - 1; i >= 0; i--) {
            Win w = queryWinList.get(i);
            if (w.focusable()) {
                return w;
            }
        }
        return queryWinList.get(n - 1);
    }

    /**
     * Returns the topmost visible window whose bounds contain {@code (x, y)}, or {@code null}.
     */
    public Win windowAt(float x, float y) {
        collectWindows(queryWinList, width, height);
        for (int i = queryWinList.size() - 1; i >= 0; i--) {
            Win w = queryWinList.get(i);
            Rect b = w.bounds;
            if (b.left < b.right && b.top < b.bottom
                    && x >= b.left && x < b.right
                    && y >= b.top && y < b.bottom) {
                return w;
            }
        }
        return null;
    }

    /**
     * Invokes {@link ShadowViewRootImpl#callDispatchResized()} on every currently registered root.
     */
    public void dispatchResizedAll() {
        if (!ensureReflection()) {
            return;
        }
        Object[] rootsCopy;
        int count;
        try {
            Object lock = (wmgLock != null) ? wmgLock : wmgInstance;
            synchronized (lock) {
                List<?> roots = (List<?>) mRootsField.get(wmgInstance);
                if (roots == null || roots.isEmpty()) {
                    return;
                }
                count = roots.size();
                rootsCopy = new Object[count];
                for (int i = 0; i < count; i++) {
                    rootsCopy[i] = roots.get(i);
                }
            }
        } catch (Throwable t) {
            System.out.println("[shard] dispatchResizedAll failed reading roots: " + t);
            return;
        }

        for (int i = 0; i < count; i++) {
            Object vri = rootsCopy[i];
            if (vri == null) {
                continue;
            }
            try {
                ShadowViewRootImpl shadow = (ShadowViewRootImpl) Shadow.extract(vri);
                if (shadow != null) {
                    shadow.callDispatchResized();
                }
            } catch (Throwable t) {
                System.out.println("[shard] callDispatchResized failed: " + t);
            }
        }
    }

    /**
     * Reports whether the composed output may differ from the last rendered frame.
     */
    public boolean needsRedraw() {
        if (!hasRenderedOnce || sizeDirty || width != lastRenderedWidth || height != lastRenderedHeight) {
            return true;
        }

        pollToast();
        long now = SystemClock.uptimeMillis();
        if (isToastActive(now) || lastRenderedHadToast) {
            return true;
        }

        try {
            int visibleCount = snapshotAndSortVisible();
            if (visibleCount < 0) {
                return true;
            }
            if (visibleCount != lastRenderedCount) {
                return true;
            }
            for (int i = 0; i < visibleCount; i++) {
                int idx = sortedIndices[i];
                View root = tmpViews[idx];
                WindowManager.LayoutParams lp = tmpParams[idx];
                if (root != lastRenderedRoots[i]) {
                    return true;
                }
                if (lastRenderedGen[i] != renderGeneration) {
                    return true;
                }
                if (root.isDirty() || root.isLayoutRequested()) {
                    return true;
                }
                if (dimAlphaOf(lp) != lastRenderedDimAlpha[i]) {
                    return true;
                }
                computeBounds(root, lp, width, height, tmpBoundsRect);
                if (!tmpBoundsRect.equals(lastRenderedBounds[i])) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Composites all visible windows and any active toast overlay into {@code out} (ARGB int pixels).
     */
    public void render(int[] out, int width, int height) {
        if (out == null || width <= 0 || height <= 0 || (long) width * height > out.length) {
            return;
        }

        ensureFrameSurface(width, height);
        frameCanvas.drawColor(Color.BLACK);

        collectWindows(renderWinList, width, height);
        int count = renderWinList.size();
        long nextGen = renderGeneration + 1L;
        ensureLastRenderedCapacity(count);

        for (int i = 0; i < count; i++) {
            Win win = renderWinList.get(i);
            View root = win.root;
            WindowManager.LayoutParams lp = win.lp;
            Rect bounds = win.bounds;

            int dimAlpha = dimAlphaOf(lp);
            if (dimAlpha > 0) {
                frameCanvas.drawColor(Color.argb(dimAlpha, 0, 0, 0));
            }

            int save = frameCanvas.save();
            try {
                frameCanvas.translate(bounds.left, bounds.top);
                frameCanvas.clipRect(0, 0, bounds.width(), bounds.height());
                root.draw(frameCanvas);
            } catch (Throwable t) {
                String cls = root.getClass().getName();
                if (loggedDrawFailures.add(cls)) {
                    System.out.println("[shard] draw failed (" + cls + "): " + t);
                }
            } finally {
                frameCanvas.restoreToCount(save);
            }

            lastRenderedRoots[i] = root;
            lastRenderedBounds[i].set(bounds);
            lastRenderedDimAlpha[i] = dimAlpha;
            lastRenderedGen[i] = nextGen;
        }

        // Release stale View references when window count shrinks
        for (int i = count; i < lastRenderedCount; i++) {
            lastRenderedRoots[i] = null;
            lastRenderedDimAlpha[i] = 0;
            lastRenderedGen[i] = 0L;
        }
        lastRenderedCount = count;
        renderGeneration = nextGen;

        pollToast();
        lastRenderedHadToast = drawToastOverlay(frameCanvas, width, height);

        frame.getPixels(out, 0, width, 0, 0, width, height);

        lastRenderedWidth = width;
        lastRenderedHeight = height;
        hasRenderedOnce = true;
        if (this.width == width && this.height == height) {
            sizeDirty = false;
        }
    }

    // -------------------------------------------------------------------------
    // Window enumeration, sorting, and geometry
    // -------------------------------------------------------------------------

    private boolean ensureReflection() {
        if (reflectionInitialized) {
            return reflectionOk;
        }
        reflectionInitialized = true;
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Method getInstance = wmgClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            wmgInstance = getInstance.invoke(null);

            mViewsField = wmgClass.getDeclaredField("mViews");
            mViewsField.setAccessible(true);

            mRootsField = wmgClass.getDeclaredField("mRoots");
            mRootsField.setAccessible(true);

            mParamsField = wmgClass.getDeclaredField("mParams");
            mParamsField.setAccessible(true);

            try {
                Field lockField = wmgClass.getDeclaredField("mLock");
                lockField.setAccessible(true);
                wmgLock = lockField.get(wmgInstance);
            } catch (Throwable t) {
                System.out.println("[shard] WindowManagerGlobal.mLock reflection fallback: " + t);
                wmgLock = wmgInstance;
            }

            reflectionOk = (wmgInstance != null);
        } catch (Throwable t) {
            System.out.println("[shard] WindowManagerGlobal reflection failed: " + t);
            reflectionOk = false;
        }
        return reflectionOk;
    }

    /**
     * Copies {@code mViews}/{@code mRoots}/{@code mParams} under {@code mLock}, filters visible
     * non-hidden windows, and stable-sorts their indices into {@link #sortedIndices} by layer.
     *
     * @return number of visible windows in {@code sortedIndices[0..count)}, or {@code -1} on error
     */
    private int snapshotAndSortVisible() {
        if (!ensureReflection()) {
            return -1;
        }

        int rawCount;
        try {
            Object lock = (wmgLock != null) ? wmgLock : wmgInstance;
            synchronized (lock) {
                List<?> views = (List<?>) mViewsField.get(wmgInstance);
                List<?> roots = (List<?>) mRootsField.get(wmgInstance);
                List<?> params = (List<?>) mParamsField.get(wmgInstance);
                if (views == null || roots == null || params == null) {
                    clearTrailingRawSlots(0);
                    return 0;
                }
                rawCount = Math.min(views.size(), Math.min(roots.size(), params.size()));
                ensureTmpCapacity(rawCount);
                for (int i = 0; i < rawCount; i++) {
                    tmpViews[i] = (View) views.get(i);
                    tmpRoots[i] = roots.get(i);
                    tmpParams[i] = (WindowManager.LayoutParams) params.get(i);
                }
            }
            clearTrailingRawSlots(rawCount);
        } catch (Throwable t) {
            System.out.println("[shard] Failed to snapshot WindowManagerGlobal: " + t);
            return -1;
        }

        int visibleCount = 0;
        for (int i = 0; i < rawCount; i++) {
            View root = tmpViews[i];
            if (root == null) {
                continue;
            }
            if (root.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (root.getWidth() <= 0 || root.getHeight() <= 0) {
                continue;
            }
            if (hiddenFilter.test(root)) {
                continue;
            }
            sortedIndices[visibleCount++] = i;
        }

        // Stable insertion sort by window type layer (preserves add order within each layer)
        for (int i = 1; i < visibleCount; i++) {
            int idx = sortedIndices[i];
            int layer = windowLayer(tmpParams[idx]);
            int j = i - 1;
            while (j >= 0 && windowLayer(tmpParams[sortedIndices[j]]) > layer) {
                sortedIndices[j + 1] = sortedIndices[j];
                j--;
            }
            sortedIndices[j + 1] = idx;
        }

        return visibleCount;
    }

    private void collectWindows(ArrayList<Win> target, int viewWidth, int viewHeight) {
        target.clear();
        int visibleCount = snapshotAndSortVisible();
        if (visibleCount <= 0) {
            return;
        }
        target.ensureCapacity(visibleCount);
        for (int i = 0; i < visibleCount; i++) {
            int idx = sortedIndices[i];
            View root = tmpViews[idx];
            Object vri = tmpRoots[idx];
            WindowManager.LayoutParams lp = tmpParams[idx];
            Rect bounds = new Rect();
            computeBounds(root, lp, viewWidth, viewHeight, bounds);
            target.add(new Win(root, vri, lp, bounds));
        }
    }

    private void computeBounds(
            View root,
            WindowManager.LayoutParams lp,
            int containerWidth,
            int containerHeight,
            Rect out) {
        int w = root.getWidth();
        int h = root.getHeight();
        if (w >= containerWidth && h >= containerHeight) {
            out.set(0, 0, w, h);
            return;
        }
        int gravity = (lp != null && lp.gravity != 0)
                ? lp.gravity
                : (Gravity.TOP | Gravity.START);
        int xAdj = (lp != null) ? lp.x : 0;
        int yAdj = (lp != null) ? lp.y : 0;
        containerRect.set(0, 0, containerWidth, containerHeight);
        Gravity.apply(gravity, w, h, containerRect, xAdj, yAdj, out, root.getLayoutDirection());
    }

    private static int windowLayer(WindowManager.LayoutParams lp) {
        if (lp == null) {
            return 1;
        }
        int type = lp.type;
        if (type < WindowManager.LayoutParams.FIRST_SUB_WINDOW) {
            return 1;
        }
        if (type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) {
            // Sub-windows stay in layer 1; stable sort keeps them after their parent
            return 1;
        }
        if (type == WindowManager.LayoutParams.TYPE_TOAST
                || type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY) {
            return 3;
        }
        return 2;
    }

    private static int dimAlphaOf(WindowManager.LayoutParams lp) {
        if (lp == null || (lp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) == 0) {
            return 0;
        }
        float clamped = Math.max(0f, Math.min(1f, lp.dimAmount));
        return Math.round(clamped * 255f);
    }

    // -------------------------------------------------------------------------
    // Surface and buffer management
    // -------------------------------------------------------------------------

    private void ensureFrameSurface(int w, int h) {
        if (frame != null && !frame.isRecycled() && frameWidth == w && frameHeight == h) {
            return;
        }
        if (frame != null && !frame.isRecycled()) {
            frame.recycle();
        }
        frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        frameCanvas = new Canvas(frame);
        frameWidth = w;
        frameHeight = h;
    }

    private void ensureTmpCapacity(int needed) {
        if (tmpViews.length >= needed) {
            return;
        }
        int cap = Math.max(needed, tmpViews.length * 2);
        tmpViews = new View[cap];
        tmpRoots = new Object[cap];
        tmpParams = new WindowManager.LayoutParams[cap];
        sortedIndices = new int[cap];
    }

    private void clearTrailingRawSlots(int activeCount) {
        for (int i = activeCount; i < prevTmpCount; i++) {
            tmpViews[i] = null;
            tmpRoots[i] = null;
            tmpParams[i] = null;
        }
        prevTmpCount = activeCount;
    }

    private void ensureLastRenderedCapacity(int needed) {
        if (lastRenderedRoots.length >= needed) {
            return;
        }
        int oldLen = lastRenderedRoots.length;
        int cap = Math.max(needed, oldLen * 2);

        View[] newRoots = new View[cap];
        System.arraycopy(lastRenderedRoots, 0, newRoots, 0, oldLen);
        lastRenderedRoots = newRoots;

        Rect[] newBounds = new Rect[cap];
        System.arraycopy(lastRenderedBounds, 0, newBounds, 0, oldLen);
        for (int i = oldLen; i < cap; i++) {
            newBounds[i] = new Rect();
        }
        lastRenderedBounds = newBounds;

        int[] newDim = new int[cap];
        System.arraycopy(lastRenderedDimAlpha, 0, newDim, 0, oldLen);
        lastRenderedDimAlpha = newDim;

        long[] newGen = new long[cap];
        System.arraycopy(lastRenderedGen, 0, newGen, 0, oldLen);
        lastRenderedGen = newGen;
    }

    private static Rect[] initRectArray(int size) {
        Rect[] rects = new Rect[size];
        for (int i = 0; i < size; i++) {
            rects[i] = new Rect();
        }
        return rects;
    }

    // -------------------------------------------------------------------------
    // Robolectric Toast overlay rendering
    // -------------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void pollToast() {
        try {
            Toast latest = ShadowToast.getLatestToast();
            if (latest == lastToast) {
                return;
            }
            lastToast = latest;
            cachedToastLayout = null;
            cachedToastLayoutOwner = null;
            if (latest == null) {
                toastText = null;
                toastView = null;
                toastDurationMs = 0L;
                return;
            }
            toastText = ShadowToast.getTextOfLatestToast();
            View v = null;
            try {
                v = latest.getView();
            } catch (Throwable ignored) {
                // Text-only toasts on API 30+ may have no custom view
            }
            toastView = v;
            toastStartUptime = SystemClock.uptimeMillis();
            toastDurationMs = (latest.getDuration() == Toast.LENGTH_LONG)
                    ? TOAST_LONG_MS
                    : TOAST_SHORT_MS;
        } catch (Throwable ignored) {
            // Fail soft if ShadowToast is not active
        }
    }

    private boolean isToastActive(long nowUptime) {
        if (lastToast == null || toastDurationMs <= 0L) {
            return false;
        }
        if (toastView == null && (toastText == null || toastText.isEmpty())) {
            return false;
        }
        long elapsed = nowUptime - toastStartUptime;
        return elapsed >= 0L && elapsed < toastDurationMs;
    }

    private float computeToastFadeAlpha(long nowUptime) {
        long elapsed = nowUptime - toastStartUptime;
        if (elapsed < 0L || elapsed >= toastDurationMs) {
            return 0f;
        }
        float alpha = 1f;
        if (elapsed < TOAST_FADE_IN_MS) {
            alpha = elapsed / (float) TOAST_FADE_IN_MS;
        }
        long remaining = toastDurationMs - elapsed;
        if (remaining < TOAST_FADE_OUT_MS) {
            float outAlpha = remaining / (float) TOAST_FADE_OUT_MS;
            if (outAlpha < alpha) {
                alpha = outAlpha;
            }
        }
        return Math.max(0f, Math.min(1f, alpha));
    }

    private boolean drawToastOverlay(Canvas canvas, int canvasWidth, int canvasHeight) {
        long now = SystemClock.uptimeMillis();
        if (!isToastActive(now)) {
            return false;
        }

        float fadeAlpha = computeToastFadeAlpha(now);
        float d = resolveDensity();

        if (toastView != null) {
            if (drawCustomToastView(canvas, toastView, canvasWidth, canvasHeight, d, fadeAlpha)) {
                return true;
            }
            // Fall through to text bubble if custom view measured to zero or failed
        }

        if (toastText != null && !toastText.isEmpty()) {
            drawTextToastBubble(canvas, toastText, canvasWidth, canvasHeight, d, fadeAlpha);
            return true;
        }

        return false;
    }

    private boolean drawCustomToastView(
            Canvas canvas,
            View view,
            int canvasWidth,
            int canvasHeight,
            float d,
            float fadeAlpha) {
        int save = -1;
        try {
            int maxW = Math.max(1, Math.round(canvasWidth - 48f * d));
            int maxH = Math.max(1, Math.round(canvasHeight - 64f * d));
            int wSpec = View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST);
            int hSpec = View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST);
            view.measure(wSpec, hSpec);

            int tw = view.getMeasuredWidth();
            int th = view.getMeasuredHeight();
            if (tw <= 0 || th <= 0) {
                return false;
            }

            view.layout(0, 0, tw, th);

            float left = (canvasWidth - tw) * 0.5f;
            float top = Math.max(8f * d, canvasHeight - 64f * d - th);

            if (fadeAlpha < 0.999f) {
                int alphaInt = Math.max(0, Math.min(255, Math.round(fadeAlpha * 255f)));
                save = canvas.saveLayerAlpha(left, top, left + tw, top + th, alphaInt);
            } else {
                save = canvas.save();
            }
            canvas.translate(left, top);
            view.draw(canvas);
            return true;
        } catch (Throwable t) {
            String cls = view.getClass().getName();
            if (loggedDrawFailures.add("toast:" + cls)) {
                System.out.println("[shard] toast view draw failed (" + cls + "): " + t);
            }
            return false;
        } finally {
            if (save != -1) {
                canvas.restoreToCount(save);
            }
        }
    }

    private void drawTextToastBubble(
            Canvas canvas,
            String text,
            int canvasWidth,
            int canvasHeight,
            float d,
            float fadeAlpha) {
        float padH = 16f * d;
        float padV = 10f * d;
        float radius = 20f * d;

        float maxBubbleW = Math.min(canvasWidth - 48f * d, 360f * d);
        int maxTextW = Math.max(1, Math.round(maxBubbleW - 2f * padH));

        toastTextPaint.setColor(Color.WHITE);
        toastTextPaint.setTextSize(14f * d);

        StaticLayout layout = obtainToastLayout(text, maxTextW, d);
        float textW = Math.min(maxTextW, cachedToastContentWidth);
        float textH = layout.getHeight();

        float bubbleW = textW + 2f * padH;
        float bubbleH = textH + 2f * padV;
        float bubbleLeft = (canvasWidth - bubbleW) * 0.5f;
        float bubbleBottom = canvasHeight - 64f * d;
        float bubbleTop = Math.max(8f * d, bubbleBottom - bubbleH);

        toastBgRect.set(bubbleLeft, bubbleTop, bubbleLeft + bubbleW, bubbleTop + bubbleH);

        int bgAlpha = Math.max(0, Math.min(255, Math.round(TOAST_BG_BASE_ALPHA * fadeAlpha)));
        toastBgPaint.setColor(Color.argb(bgAlpha, TOAST_BG_RGB, TOAST_BG_RGB, TOAST_BG_RGB));
        canvas.drawRoundRect(toastBgRect, radius, radius, toastBgPaint);

        int textAlpha = Math.max(0, Math.min(255, Math.round(255f * fadeAlpha)));
        toastTextPaint.setAlpha(textAlpha);

        int save = canvas.save();
        try {
            canvas.translate(bubbleLeft + padH, bubbleTop + padV);
            layout.draw(canvas);
        } finally {
            canvas.restoreToCount(save);
        }
    }

    private StaticLayout obtainToastLayout(String text, int maxTextW, float density) {
        if (cachedToastLayout != null
                && cachedToastLayoutOwner == lastToast
                && text.equals(cachedToastLayoutText)
                && cachedToastLayoutMaxWidth == maxTextW
                && cachedToastLayoutDensity == density) {
            return cachedToastLayout;
        }

        StaticLayout initial = StaticLayout.Builder
                .obtain(text, 0, text.length(), toastTextPaint, maxTextW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build();

        float maxLineW = 0f;
        int lines = initial.getLineCount();
        for (int i = 0; i < lines; i++) {
            float lw = initial.getLineWidth(i);
            if (lw > maxLineW) {
                maxLineW = lw;
            }
        }

        StaticLayout resolved = initial;
        if (lines > 1) {
            int tightW = Math.max(1, Math.min(maxTextW, (int) Math.ceil(maxLineW)));
            resolved = StaticLayout.Builder
                    .obtain(text, 0, text.length(), toastTextPaint, tightW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .build();
        }

        cachedToastLayout = resolved;
        cachedToastLayoutOwner = lastToast;
        cachedToastLayoutText = text;
        cachedToastLayoutMaxWidth = maxTextW;
        cachedToastLayoutDensity = density;
        cachedToastContentWidth = maxLineW;
        return resolved;
    }

    private static float resolveDensity() {
        try {
            Resources sys = Resources.getSystem();
            if (sys != null
                    && sys.getDisplayMetrics() != null
                    && sys.getDisplayMetrics().density > 0f) {
                return sys.getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        try {
            Application app = RuntimeEnvironment.getApplication();
            if (app != null
                    && app.getResources() != null
                    && app.getResources().getDisplayMetrics() != null
                    && app.getResources().getDisplayMetrics().density > 0f) {
                return app.getResources().getDisplayMetrics().density;
            }
        } catch (Throwable ignored) {
        }
        return 1.0f;
    }
}
