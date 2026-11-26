package dev.shard.host;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import dev.shard.ui.HostEvent;
import java.awt.HeadlessException;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Translates {@link HostEvent}s from the Swing host window into Android {@link MotionEvent},
 * {@link KeyEvent}, and {@link InputConnection} calls, and synchronizes the system clipboard
 * between Windows and Android.
 *
 * <p>Runs exclusively on the Android main thread inside the Robolectric sandbox. All event
 * timestamps are taken from {@link SystemClock#uptimeMillis()} (the sandbox fake clock) rather
 * than host wall-clock timestamps.
 */
public final class InputBridge {

  /** Base finger separation in physical pixels for synthesized Ctrl+wheel pinch-zoom. */
  private static final float PINCH_BASE_SPAN_PX = 120.0f;

  /** Scale factor per scroll wheel notch for synthesized pinch-zoom. */
  private static final double PINCH_NOTCH_FACTOR = 1.15;

  /** Number of intermediate MOVE frames in a synthesized pinch-zoom gesture. */
  private static final int PINCH_MOVE_STEPS = 4;

  /** Reflected {@code ViewRootImpl.dispatchInputEvent(InputEvent)}, or null if unavailable. */
  private static final Method DISPATCH_INPUT_EVENT;

  static {
    Method m = null;
    try {
      Class<?> vriClass = Class.forName("android.view.ViewRootImpl");
      m = vriClass.getMethod("dispatchInputEvent", InputEvent.class);
      m.setAccessible(true);
    } catch (Throwable t) {
      System.out.println(
          "[shard] ViewRootImpl.dispatchInputEvent unavailable, defaulting to direct mode: " + t);
    }
    DISPATCH_INPUT_EVENT = m;
  }

  private final Application app;
  private final Compositor compositor;
  private final ClipboardManager clipboardManager;

  /** True when dispatching through ViewRootImpl.dispatchInputEvent; permanently false on fallback. */
  private boolean usePipeline;

  // Pointer gesture capture state
  private Compositor.Win capturedWin;
  private long pointerDownTime;
  private float lastPointerX;
  private float lastPointerY;

  // Hover target tracking
  private Compositor.Win hoverWin;

  // Keyboard state tracking
  private final Map<Integer, KeyState> pressedKeys = new HashMap<>();
  private final Set<Integer> suppressedKeys = new HashSet<>();
  private int currentMetaState;

  // Lazily-refreshed text editor connection
  private View cachedView;
  private InputConnection cachedIc;
  @SuppressWarnings("unused")
  private EditorInfo cachedEi;

  // Bidirectional clipboard sync state
  private volatile boolean androidClipDirty;
  private boolean suppressNextClipEcho;
  private String lastSyncedClip;

  /** Per-keycode down timestamp and repeat count while a key is held. */
  private static final class KeyState {
    final long downTime;
    int repeatCount;

    KeyState(long downTime) {
      this.downTime = downTime;
      this.repeatCount = 0;
    }
  }

  public InputBridge(Application app, Compositor compositor) {
    this.app = Objects.requireNonNull(app, "app");
    this.compositor = Objects.requireNonNull(compositor, "compositor");

    boolean forceDirect = "direct".equals(System.getProperty("shard.input", "pipeline"));
    this.usePipeline = !forceDirect && DISPATCH_INPUT_EVENT != null;
    if (forceDirect) {
      System.out.println("[shard] input mode: direct (shard.input=direct)");
    }

    ClipboardManager cm = null;
    try {
      cm = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
      if (cm != null) {
        cm.addPrimaryClipChangedListener(() -> {
          if (suppressNextClipEcho) {
            suppressNextClipEcho = false;
            return;
          }
          androidClipDirty = true;
        });
      }
    } catch (Throwable t) {
      logError(t);
    }
    this.clipboardManager = cm;
  }

  /** Dispatches a single host input event to the appropriate Android window or editor. */
  public void dispatch(HostEvent e) {
    if (e == null) {
      return;
    }
    try {
      switch (e) {
        case HostEvent.Pointer p -> handlePointer(p);
        case HostEvent.Hover h -> handleHover(h);
        case HostEvent.Scroll s -> handleScroll(s);
        case HostEvent.Key k -> handleKey(k);
        case HostEvent.Text t -> handleText(t);
        case HostEvent.Back b -> sendBackInternal();
        case HostEvent.Focus f -> onFocusChangedInternal(f.focused());
        case HostEvent.Resize r -> {
          // Handled by AppRuntime / Compositor.
        }
        case HostEvent.Close c -> {
          // Handled by AppRuntime.
        }
      }
    } catch (Throwable t) {
      logError(t);
    }
  }

  /** Sends a synthetic {@link KeyEvent#KEYCODE_BACK} down + up pair to the focused window. */
  public void sendBack() {
    try {
      sendBackInternal();
    } catch (Throwable t) {
      logError(t);
    }
  }

  /** Notifies the bridge when the host OS window gains or loses focus. */
  public void onFocusChanged(boolean focused) {
    try {
      onFocusChangedInternal(focused);
    } catch (Throwable t) {
      logError(t);
    }
  }

  /** Per-frame housekeeping: propagates Android clipboard updates to the Windows clipboard. */
  public void tick() {
    try {
      if (!androidClipDirty || clipboardManager == null) {
        return;
      }
      androidClipDirty = false;

      ClipData clip = clipboardManager.getPrimaryClip();
      String text = null;
      if (clip != null && clip.getItemCount() > 0) {
        CharSequence coerced = clip.getItemAt(0).coerceToText(app);
        if (coerced != null) {
          text = coerced.toString();
        }
      }

      if (text != null && !text.equals(lastSyncedClip)) {
        try {
          Clipboard sys = Toolkit.getDefaultToolkit().getSystemClipboard();
          sys.setContents(new StringSelection(text), null);
          lastSyncedClip = text;
        } catch (IllegalStateException | HeadlessException | SecurityException ignored) {
          // Host clipboard may be transiently locked by another Windows process.
        }
      }
    } catch (Throwable t) {
      logError(t);
    }
  }

  // ---------------------------------------------------------------------------
  // Pointer (mouse mapped as single-finger touch)
  // ---------------------------------------------------------------------------

  private void handlePointer(HostEvent.Pointer p) {
    long now = SystemClock.uptimeMillis();
    float x = p.x();
    float y = p.y();
    lastPointerX = x;
    lastPointerY = y;

    if (p.action() == HostEvent.Pointer.Action.DOWN) {
      Compositor.Win target = compositor.windowAt(x, y);
      Compositor.Win tw = compositor.topWindow();
      if (target != tw && tw != null && tw.touchModal() && !rectContains(tw.bounds, x, y)) {
        // Redirect to the topmost touch-modal window with out-of-bounds local coordinates
        // so dialogs with canceledOnTouchOutside behave natively.
        target = tw;
      }

      notifyOutsideWatchers(target, x, y, now);

      if (target == null) {
        capturedWin = null;
        return;
      }

      capturedWin = target;
      pointerDownTime = now;
      float lx = x - target.bounds.left;
      float ly = y - target.bounds.top;
      MotionEvent ev =
          obtainTouchEvent(pointerDownTime, now, MotionEvent.ACTION_DOWN, lx, ly, currentMetaState);
      inject(target, ev);
      return;
    }

    if (capturedWin == null) {
      return;
    }

    Compositor.Win target = resolveWin(capturedWin);
    int androidAction =
        switch (p.action()) {
          case MOVE -> MotionEvent.ACTION_MOVE;
          case UP -> MotionEvent.ACTION_UP;
          case CANCEL -> MotionEvent.ACTION_CANCEL;
          case DOWN -> MotionEvent.ACTION_DOWN;
        };

    float lx = x - target.bounds.left;
    float ly = y - target.bounds.top;
    MotionEvent ev =
        obtainTouchEvent(pointerDownTime, now, androidAction, lx, ly, currentMetaState);

    if (p.action() == HostEvent.Pointer.Action.UP
        || p.action() == HostEvent.Pointer.Action.CANCEL) {
      capturedWin = null;
    }

    inject(target, ev);
  }

  private void notifyOutsideWatchers(Compositor.Win target, float x, float y, long now) {
    List<Compositor.Win> wins = compositor.windows();
    int startIdx = 0;
    if (target != null) {
      int targetIdx = -1;
      for (int i = 0; i < wins.size(); i++) {
        if (wins.get(i).root == target.root) {
          targetIdx = i;
          break;
        }
      }
      if (targetIdx < 0) {
        return;
      }
      startIdx = targetIdx + 1;
    }

    for (int i = startIdx; i < wins.size(); i++) {
      Compositor.Win w = wins.get(i);
      if (w.watchOutside()) {
        float lx = x - w.bounds.left;
        float ly = y - w.bounds.top;
        MotionEvent outside =
            obtainTouchEvent(now, now, MotionEvent.ACTION_OUTSIDE, lx, ly, currentMetaState);
        inject(w, outside);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Hover (mouse move without button pressed)
  // ---------------------------------------------------------------------------

  private void handleHover(HostEvent.Hover h) {
    if (capturedWin != null) {
      return;
    }

    long now = SystemClock.uptimeMillis();
    float x = h.x();
    float y = h.y();
    Compositor.Win target = compositor.windowAt(x, y);

    if (!sameWin(hoverWin, target)) {
      if (hoverWin != null) {
        Compositor.Win prev = findLiveWin(hoverWin);
        if (prev != null) {
          float plx = x - prev.bounds.left;
          float ply = y - prev.bounds.top;
          inject(prev, obtainMouseEvent(now, MotionEvent.ACTION_HOVER_EXIT, plx, ply, 0f, 0f));
        }
      }
      hoverWin = target;
      if (target != null) {
        float lx = x - target.bounds.left;
        float ly = y - target.bounds.top;
        inject(target, obtainMouseEvent(now, MotionEvent.ACTION_HOVER_ENTER, lx, ly, 0f, 0f));
      }
    } else if (target != null) {
      hoverWin = target;
      float lx = x - target.bounds.left;
      float ly = y - target.bounds.top;
      inject(target, obtainMouseEvent(now, MotionEvent.ACTION_HOVER_MOVE, lx, ly, 0f, 0f));
    }
  }

  // ---------------------------------------------------------------------------
  // Scroll & Ctrl+Scroll synthesized pinch-zoom
  // ---------------------------------------------------------------------------

  private void handleScroll(HostEvent.Scroll s) {
    long now = SystemClock.uptimeMillis();
    float x = s.x();
    float y = s.y();

    if (s.ctrl()) {
      Compositor.Win target = compositor.windowAt(x, y);
      if (target != null && s.dy() != 0.0f) {
        synthesizePinchZoom(target, x, y, s.dy(), now);
      }
      return;
    }

    Compositor.Win target = compositor.windowAt(x, y);
    if (target == null) {
      target = compositor.focusedWindow();
    }
    if (target == null) {
      return;
    }

    float lx = x - target.bounds.left;
    float ly = y - target.bounds.top;
    MotionEvent ev = obtainMouseEvent(now, MotionEvent.ACTION_SCROLL, lx, ly, s.dx(), -s.dy());
    inject(target, ev);
  }

  private void synthesizePinchZoom(
      Compositor.Win target, float screenX, float screenY, float dy, long now) {
    double factor = Math.pow(PINCH_NOTCH_FACTOR, -dy);
    factor = Math.max(0.25, Math.min(4.0, factor));

    float cx = screenX - target.bounds.left;
    float cy = screenY - target.bounds.top;
    float d0 = PINCH_BASE_SPAN_PX;
    float d1 = (float) (d0 * factor);
    float half0 = d0 * 0.5f;
    float half1 = d1 * 0.5f;

    // 1. Primary finger down
    inject(target, obtainSingleFingerEvent(now, now, MotionEvent.ACTION_DOWN, cx - half0, cy));

    // 2. Secondary finger down (pointer index 1)
    int ptrDownAction =
        MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    inject(
        target,
        obtainTwoFingerEvent(now, now, ptrDownAction, cx - half0, cy, cx + half0, cy));

    // 3. Four interpolated moves from d0 to d0 * factor
    for (int step = 1; step <= PINCH_MOVE_STEPS; step++) {
      float t = (float) step / PINCH_MOVE_STEPS;
      float halfSpan = (d0 + (d1 - d0) * t) * 0.5f;
      inject(
          target,
          obtainTwoFingerEvent(
              now, now, MotionEvent.ACTION_MOVE, cx - halfSpan, cy, cx + halfSpan, cy));
    }

    // 4. Secondary finger up (pointer index 1)
    int ptrUpAction =
        MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    inject(
        target,
        obtainTwoFingerEvent(now, now, ptrUpAction, cx - half1, cy, cx + half1, cy));

    // 5. Primary finger up
    inject(target, obtainSingleFingerEvent(now, now, MotionEvent.ACTION_UP, cx - half1, cy));
  }

  // ---------------------------------------------------------------------------
  // Keyboard & IME text delivery
  // ---------------------------------------------------------------------------

  private void handleKey(HostEvent.Key k) {
    int metaState = mapModifiers(k.modifiers());
    currentMetaState = metaState;

    int keyCode = mapAwtKeyCode(k.awtKeyCode());
    if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
      return;
    }

    Compositor.Win focused = compositor.focusedWindow();
    if (focused == null) {
      if (!k.down()) {
        pressedKeys.remove(keyCode);
        suppressedKeys.remove(keyCode);
      }
      return;
    }

    InputConnection ic = refreshEditor(focused);
    boolean printableForEditor = isPrintableKey(k);

    if (k.down()) {
      if (ic != null && printableForEditor) {
        // Editor InputConnection is active; the paired HostEvent.Text commits the character.
        suppressedKeys.add(keyCode);
        return;
      }
    } else {
      if (suppressedKeys.remove(keyCode)) {
        return;
      }
      if (ic != null && printableForEditor && !pressedKeys.containsKey(keyCode)) {
        return;
      }
    }

    boolean ctrl = (k.modifiers() & java.awt.event.InputEvent.CTRL_DOWN_MASK) != 0;
    boolean alt = (k.modifiers() & java.awt.event.InputEvent.ALT_DOWN_MASK) != 0;
    if (k.down() && keyCode == KeyEvent.KEYCODE_V && ctrl && !alt) {
      pullHostClipboard();
    }

    long now = SystemClock.uptimeMillis();
    long downTime;
    int repeat;
    int action;

    if (k.down()) {
      action = KeyEvent.ACTION_DOWN;
      KeyState st = pressedKeys.get(keyCode);
      if (st == null) {
        downTime = now;
        repeat = 0;
        pressedKeys.put(keyCode, new KeyState(now));
      } else {
        st.repeatCount++;
        downTime = st.downTime;
        repeat = st.repeatCount;
      }
    } else {
      action = KeyEvent.ACTION_UP;
      KeyState st = pressedKeys.remove(keyCode);
      downTime = (st != null) ? st.downTime : now;
      repeat = 0;
    }

    KeyEvent ke =
        new KeyEvent(
            downTime,
            now,
            action,
            keyCode,
            repeat,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD);
    inject(focused, ke);
  }

  @SuppressWarnings("deprecation")
  private void handleText(HostEvent.Text t) {
    String text = t.text();
    if (text == null || text.isEmpty()) {
      return;
    }

    Compositor.Win focused = compositor.focusedWindow();
    if (focused == null) {
      return;
    }

    InputConnection ic = refreshEditor(focused);
    if (Boolean.getBoolean("shard.debug.webview")) System.out.println("[input] text focus=" + cachedView + " ic=" + ic);
    if (ic != null) {
      // Key events travel through ViewRootImpl's message queue; commit through the same queue so
      // "type a; ENTER; type b" keeps its order.
      final InputConnection target = ic;
      new android.os.Handler(android.os.Looper.getMainLooper())
          .post(
              () -> {
                target.beginBatchEdit();
                try {
                  target.commitText(text, 1);
                } finally {
                  target.endBatchEdit();
                }
              });
      return;
    }

    // No active editor: ASCII characters were already delivered via the KeyEvent path.
    if (!containsNonAscii(text)) {
      return;
    }

    long now = SystemClock.uptimeMillis();
    KeyEvent[] events = null;
    try {
      KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
      if (kcm != null) {
        events = kcm.getEvents(text.toCharArray());
      }
    } catch (Throwable ignored) {
      events = null;
    }

    if (events != null && events.length > 0) {
      for (KeyEvent ev : events) {
        if (ev != null) {
          inject(focused, ev);
        }
      }
    } else {
      KeyEvent multi = new KeyEvent(now, text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0);
      inject(focused, multi);
    }
  }

  private void sendBackInternal() {
    Compositor.Win focused = compositor.focusedWindow();
    if (focused == null) {
      return;
    }
    long now = SystemClock.uptimeMillis();
    KeyEvent down =
        new KeyEvent(
            now,
            now,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_BACK,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD);
    KeyEvent up =
        new KeyEvent(
            now,
            now,
            KeyEvent.ACTION_UP,
            KeyEvent.KEYCODE_BACK,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD);
    inject(focused, down);
    inject(focused, up);
  }

  private void onFocusChangedInternal(boolean focused) {
    if (focused) {
      pullHostClipboard();
      return;
    }

    // Clear held key state on focus loss so modifiers/repeats never stick.
    pressedKeys.clear();
    suppressedKeys.clear();
    currentMetaState = 0;

    // Cancel any active touch gesture cleanly if the OS window lost focus mid-drag.
    if (capturedWin != null) {
      Compositor.Win w = resolveWin(capturedWin);
      capturedWin = null;
      long now = SystemClock.uptimeMillis();
      MotionEvent cancel =
          obtainTouchEvent(
              pointerDownTime,
              now,
              MotionEvent.ACTION_CANCEL,
              lastPointerX - w.bounds.left,
              lastPointerY - w.bounds.top,
              0);
      inject(w, cancel);
    }
  }

  // ---------------------------------------------------------------------------
  // Editor InputConnection lookup
  // ---------------------------------------------------------------------------

  private InputConnection refreshEditor(Compositor.Win focused) {
    View f = (focused != null && focused.root != null) ? focused.root.findFocus() : null;
    if (f != cachedView) {
      cachedView = f;
      cachedIc = null;
      cachedEi = null;
      if (f != null && f.onCheckIsTextEditor()) {
        EditorInfo ei = new EditorInfo();
        ei.packageName = app.getPackageName();
        cachedIc = f.onCreateInputConnection(ei);
        cachedEi = ei;
      }
    }
    return cachedIc;
  }

  // ---------------------------------------------------------------------------
  // Clipboard sync (Windows -> Android)
  // ---------------------------------------------------------------------------

  private void pullHostClipboard() {
    if (clipboardManager == null) {
      return;
    }
    String hostText;
    try {
      Clipboard sys = Toolkit.getDefaultToolkit().getSystemClipboard();
      if (!sys.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
        return;
      }
      Object data = sys.getData(DataFlavor.stringFlavor);
      if (!(data instanceof String s)) {
        return;
      }
      hostText = s;
    } catch (IllegalStateException
        | UnsupportedFlavorException
        | IOException
        | HeadlessException
        | SecurityException ignored) {
      return;
    }

    if (!hostText.equals(lastSyncedClip)) {
      lastSyncedClip = hostText;
      suppressNextClipEcho = true;
      try {
        clipboardManager.setPrimaryClip(ClipData.newPlainText("text", hostText));
      } finally {
        suppressNextClipEcho = false;
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Event injection (ViewRootImpl pipeline with permanent direct fallback)
  // ---------------------------------------------------------------------------

  private void inject(Compositor.Win w, InputEvent ev) {
    if (w == null || ev == null) {
      if (ev instanceof MotionEvent me) {
        me.recycle();
      }
      return;
    }

    if (ev instanceof KeyEvent && w.viewRootImpl != null && !w.root.hasWindowFocus()) {
      // Keys only arrive while the host window has OS focus, so the target window must have
      // window focus too; otherwise ViewRootImpl drops the key ("no window focus"). Queue the
      // focus change on the same ViewRootImpl handler first, so FIFO puts it before the key.
      try {
        w.viewRootImpl.getClass().getMethod("windowFocusChanged", boolean.class)
            .invoke(w.viewRootImpl, true);
      } catch (ReflectiveOperationException | RuntimeException e) {
        System.out.println("[shard] windowFocusChanged before key failed: " + e);
      }
    }
    if (usePipeline && w.viewRootImpl != null) {
      try {
        DISPATCH_INPUT_EVENT.invoke(w.viewRootImpl, ev);
        // Pipeline owns and recycles the event once processed on the looper.
        return;
      } catch (Throwable t) {
        usePipeline = false;
        System.out.println(
            "[shard] ViewRootImpl.dispatchInputEvent failed, switching permanently to direct mode: "
                + t);
      }
    }

    dispatchDirect(w, ev);
  }

  private void dispatchDirect(Compositor.Win w, InputEvent ev) {
    if (ev instanceof MotionEvent me) {
      try {
        if (isGenericMotion(me)) {
          w.root.dispatchGenericMotionEvent(me);
        } else {
          w.root.dispatchTouchEvent(me);
        }
      } finally {
        me.recycle();
      }
    } else if (ev instanceof KeyEvent ke) {
      boolean handled = w.root.dispatchKeyEvent(ke);
      if (!handled && ke.isCtrlPressed()) {
        w.root.dispatchKeyShortcutEvent(ke);
      }
    }
  }

  private static boolean isGenericMotion(MotionEvent me) {
    int action = me.getActionMasked();
    return action == MotionEvent.ACTION_HOVER_ENTER
        || action == MotionEvent.ACTION_HOVER_MOVE
        || action == MotionEvent.ACTION_HOVER_EXIT
        || action == MotionEvent.ACTION_SCROLL;
  }

  // ---------------------------------------------------------------------------
  // MotionEvent builders
  // ---------------------------------------------------------------------------

  private static MotionEvent obtainTouchEvent(
      long downTime, long eventTime, int action, float lx, float ly, int metaState) {
    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
    props[0] = new MotionEvent.PointerProperties();
    props[0].id = 0;
    props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
    coords[0] = new MotionEvent.PointerCoords();
    coords[0].x = lx;
    coords[0].y = ly;
    coords[0].pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
        ? 0.0f
        : 1.0f;
    coords[0].size = 1.0f;

    return MotionEvent.obtain(
        downTime,
        eventTime,
        action,
        1,
        props,
        coords,
        metaState,
        0,
        1.0f,
        1.0f,
        0,
        0,
        InputDevice.SOURCE_TOUCHSCREEN,
        0);
  }

  private static MotionEvent obtainSingleFingerEvent(
      long downTime, long eventTime, int action, float lx, float ly) {
    return obtainTouchEvent(downTime, eventTime, action, lx, ly, 0);
  }

  private static MotionEvent obtainTwoFingerEvent(
      long downTime,
      long eventTime,
      int action,
      float x0,
      float y0,
      float x1,
      float y1) {
    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
    props[0] = new MotionEvent.PointerProperties();
    props[0].id = 0;
    props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
    props[1] = new MotionEvent.PointerProperties();
    props[1].id = 1;
    props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;

    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
    coords[0] = new MotionEvent.PointerCoords();
    coords[0].x = x0;
    coords[0].y = y0;
    coords[0].pressure = 1.0f;
    coords[0].size = 1.0f;
    coords[1] = new MotionEvent.PointerCoords();
    coords[1].x = x1;
    coords[1].y = y1;
    coords[1].pressure = 1.0f;
    coords[1].size = 1.0f;

    return MotionEvent.obtain(
        downTime,
        eventTime,
        action,
        2,
        props,
        coords,
        0,
        0,
        1.0f,
        1.0f,
        0,
        0,
        InputDevice.SOURCE_TOUCHSCREEN,
        0);
  }

  private MotionEvent obtainMouseEvent(
      long now, int action, float lx, float ly, float hScroll, float vScroll) {
    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
    props[0] = new MotionEvent.PointerProperties();
    props[0].id = 0;
    props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
    coords[0] = new MotionEvent.PointerCoords();
    coords[0].x = lx;
    coords[0].y = ly;
    coords[0].pressure = 0.0f;
    coords[0].size = 0.0f;
    if (action == MotionEvent.ACTION_SCROLL) {
      coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
      coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);
    }

    return MotionEvent.obtain(
        now,
        now,
        action,
        1,
        props,
        coords,
        currentMetaState,
        0,
        1.0f,
        1.0f,
        0,
        0,
        InputDevice.SOURCE_MOUSE,
        0);
  }

  // ---------------------------------------------------------------------------
  // Key / modifier mapping helpers
  // ---------------------------------------------------------------------------

  private static boolean isPrintableKey(HostEvent.Key k) {
    char ch = k.keyChar();
    if (ch == java.awt.event.KeyEvent.CHAR_UNDEFINED || ch < 0x20 || ch == 0x7f) {
      return false;
    }
    int mods = k.modifiers();
    boolean ctrl = (mods & java.awt.event.InputEvent.CTRL_DOWN_MASK) != 0;
    boolean alt = (mods & java.awt.event.InputEvent.ALT_DOWN_MASK) != 0;
    boolean meta = (mods & java.awt.event.InputEvent.META_DOWN_MASK) != 0;
    // AltGr reports both Ctrl and Alt on Windows and is treated as printable;
    // standalone Ctrl, standalone Alt, or Meta indicate a command shortcut.
    return !(ctrl ^ alt) && !meta;
  }

  private static boolean containsNonAscii(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) > 0x7f) {
        return true;
      }
    }
    return false;
  }

  private static int mapModifiers(int awtMods) {
    int meta = 0;
    if ((awtMods & java.awt.event.InputEvent.SHIFT_DOWN_MASK) != 0) {
      meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
    }
    if ((awtMods & java.awt.event.InputEvent.CTRL_DOWN_MASK) != 0) {
      meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
    }
    if ((awtMods & java.awt.event.InputEvent.ALT_DOWN_MASK) != 0) {
      meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
    }
    if ((awtMods & java.awt.event.InputEvent.META_DOWN_MASK) != 0) {
      meta |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
    }
    return meta;
  }

  private static int mapAwtKeyCode(int vk) {
    if (vk >= java.awt.event.KeyEvent.VK_A && vk <= java.awt.event.KeyEvent.VK_Z) {
      return KeyEvent.KEYCODE_A + (vk - java.awt.event.KeyEvent.VK_A);
    }
    if (vk >= java.awt.event.KeyEvent.VK_0 && vk <= java.awt.event.KeyEvent.VK_9) {
      return KeyEvent.KEYCODE_0 + (vk - java.awt.event.KeyEvent.VK_0);
    }
    if (vk >= java.awt.event.KeyEvent.VK_F1 && vk <= java.awt.event.KeyEvent.VK_F12) {
      return KeyEvent.KEYCODE_F1 + (vk - java.awt.event.KeyEvent.VK_F1);
    }
    if (vk >= java.awt.event.KeyEvent.VK_NUMPAD0 && vk <= java.awt.event.KeyEvent.VK_NUMPAD9) {
      return KeyEvent.KEYCODE_NUMPAD_0 + (vk - java.awt.event.KeyEvent.VK_NUMPAD0);
    }
    return switch (vk) {
      case java.awt.event.KeyEvent.VK_UP, java.awt.event.KeyEvent.VK_KP_UP ->
          KeyEvent.KEYCODE_DPAD_UP;
      case java.awt.event.KeyEvent.VK_DOWN, java.awt.event.KeyEvent.VK_KP_DOWN ->
          KeyEvent.KEYCODE_DPAD_DOWN;
      case java.awt.event.KeyEvent.VK_LEFT, java.awt.event.KeyEvent.VK_KP_LEFT ->
          KeyEvent.KEYCODE_DPAD_LEFT;
      case java.awt.event.KeyEvent.VK_RIGHT, java.awt.event.KeyEvent.VK_KP_RIGHT ->
          KeyEvent.KEYCODE_DPAD_RIGHT;
      case java.awt.event.KeyEvent.VK_ENTER -> KeyEvent.KEYCODE_ENTER;
      case java.awt.event.KeyEvent.VK_BACK_SPACE -> KeyEvent.KEYCODE_DEL;
      case java.awt.event.KeyEvent.VK_DELETE -> KeyEvent.KEYCODE_FORWARD_DEL;
      case java.awt.event.KeyEvent.VK_TAB -> KeyEvent.KEYCODE_TAB;
      case java.awt.event.KeyEvent.VK_SPACE -> KeyEvent.KEYCODE_SPACE;
      case java.awt.event.KeyEvent.VK_HOME -> KeyEvent.KEYCODE_MOVE_HOME;
      case java.awt.event.KeyEvent.VK_END -> KeyEvent.KEYCODE_MOVE_END;
      case java.awt.event.KeyEvent.VK_PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP;
      case java.awt.event.KeyEvent.VK_PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN;
      case java.awt.event.KeyEvent.VK_INSERT -> KeyEvent.KEYCODE_INSERT;
      case java.awt.event.KeyEvent.VK_COMMA -> KeyEvent.KEYCODE_COMMA;
      case java.awt.event.KeyEvent.VK_PERIOD -> KeyEvent.KEYCODE_PERIOD;
      case java.awt.event.KeyEvent.VK_MINUS -> KeyEvent.KEYCODE_MINUS;
      case java.awt.event.KeyEvent.VK_EQUALS -> KeyEvent.KEYCODE_EQUALS;
      case java.awt.event.KeyEvent.VK_SLASH -> KeyEvent.KEYCODE_SLASH;
      case java.awt.event.KeyEvent.VK_BACK_SLASH -> KeyEvent.KEYCODE_BACKSLASH;
      case java.awt.event.KeyEvent.VK_SEMICOLON -> KeyEvent.KEYCODE_SEMICOLON;
      case java.awt.event.KeyEvent.VK_QUOTE -> KeyEvent.KEYCODE_APOSTROPHE;
      case java.awt.event.KeyEvent.VK_OPEN_BRACKET -> KeyEvent.KEYCODE_LEFT_BRACKET;
      case java.awt.event.KeyEvent.VK_CLOSE_BRACKET -> KeyEvent.KEYCODE_RIGHT_BRACKET;
      case java.awt.event.KeyEvent.VK_BACK_QUOTE -> KeyEvent.KEYCODE_GRAVE;
      case java.awt.event.KeyEvent.VK_SHIFT -> KeyEvent.KEYCODE_SHIFT_LEFT;
      case java.awt.event.KeyEvent.VK_CONTROL -> KeyEvent.KEYCODE_CTRL_LEFT;
      case java.awt.event.KeyEvent.VK_ALT -> KeyEvent.KEYCODE_ALT_LEFT;
      case java.awt.event.KeyEvent.VK_WINDOWS -> KeyEvent.KEYCODE_META_LEFT;
      case java.awt.event.KeyEvent.VK_CAPS_LOCK -> KeyEvent.KEYCODE_CAPS_LOCK;
      case java.awt.event.KeyEvent.VK_NUM_LOCK -> KeyEvent.KEYCODE_NUM_LOCK;
      case java.awt.event.KeyEvent.VK_MULTIPLY -> KeyEvent.KEYCODE_NUMPAD_MULTIPLY;
      case java.awt.event.KeyEvent.VK_ADD -> KeyEvent.KEYCODE_NUMPAD_ADD;
      case java.awt.event.KeyEvent.VK_SUBTRACT -> KeyEvent.KEYCODE_NUMPAD_SUBTRACT;
      case java.awt.event.KeyEvent.VK_DIVIDE -> KeyEvent.KEYCODE_NUMPAD_DIVIDE;
      case java.awt.event.KeyEvent.VK_DECIMAL -> KeyEvent.KEYCODE_NUMPAD_DOT;
      case java.awt.event.KeyEvent.VK_CONTEXT_MENU -> KeyEvent.KEYCODE_MENU;
      default -> KeyEvent.KEYCODE_UNKNOWN;
    };
  }

  // ---------------------------------------------------------------------------
  // Window & geometry helpers
  // ---------------------------------------------------------------------------

  private static boolean rectContains(Rect r, float x, float y) {
    return r != null && x >= r.left && x < r.right && y >= r.top && y < r.bottom;
  }

  private static boolean sameWin(Compositor.Win a, Compositor.Win b) {
    if (a == b) {
      return true;
    }
    return a != null && b != null && a.root == b.root;
  }

  private Compositor.Win findLiveWin(Compositor.Win ref) {
    if (ref == null) {
      return null;
    }
    List<Compositor.Win> wins = compositor.windows();
    for (int i = 0; i < wins.size(); i++) {
      Compositor.Win w = wins.get(i);
      if (w.root == ref.root) {
        return w;
      }
    }
    return null;
  }

  private Compositor.Win resolveWin(Compositor.Win ref) {
    Compositor.Win live = findLiveWin(ref);
    return (live != null) ? live : ref;
  }

  private static void logError(Throwable t) {
    System.out.println("[shard] input error: " + t);
  }
}
