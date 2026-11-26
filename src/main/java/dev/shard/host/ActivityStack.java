package dev.shard.host;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.TypedArray;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.widget.Toast;

import java.awt.Desktop;
import java.awt.EventQueue;
import java.awt.FileDialog;
import java.awt.Frame;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * Manages the Android activity back stack inside the Robolectric sandbox.
 *
 * <p>Drains recorded activity starts from ShadowInstrumentation, enforces Android launch
 * modes and task flags, drives {@link ActivityController} lifecycle transitions, delivers activity
 * results, routes external intents to Windows host capabilities, and tracks stopped window visibility
 * for the compositor.
 */
public final class ActivityStack {

  private static final int MAX_PENDING_ITERATIONS = 20;
  private static final int CONFIG_WINDOW_CONFIGURATION = 0x20000000;

  private enum State {
    RESUMED,
    PAUSED,
    STOPPED,
    DESTROYED
  }

  private static final class Entry {
    final ActivityController<? extends Activity> c;
    final Intent intent;
    final Intent resultKeyIntent;
    final Activity resultTo;
    final Entry resultToEntry;
    final int requestCode;
    State state;
    boolean configDirty;

    Entry(
        ActivityController<? extends Activity> c,
        Intent intent,
        Intent resultKeyIntent,
        Activity resultTo,
        Entry resultToEntry,
        int requestCode,
        State state) {
      this.c = c;
      this.intent = intent;
      this.resultKeyIntent = resultKeyIntent;
      this.resultTo = resultTo;
      this.resultToEntry = resultToEntry;
      this.requestCode = requestCode;
      this.state = state;
    }

    Activity act() {
      return c.get();
    }

    String className() {
      Activity a = c.get();
      if (a != null) {
        return a.getClass().getName();
      }
      ComponentName cn = intent != null ? intent.getComponent() : null;
      return cn != null ? cn.getClassName() : "<unknown>";
    }
  }

  private final Application app;
  private final String pkg;
  private final List<Entry> stack = new ArrayList<>();

  public ActivityStack(Application app, String pkg) {
    this.app = Objects.requireNonNull(app, "app");
    this.pkg = Objects.requireNonNull(pkg, "pkg");
  }

  /** Launches the initial root activity from an explicit intent and idles the main looper. */
  public void launch(Intent intent) {
    Objects.requireNonNull(intent, "intent");
    ComponentName comp = intent.getComponent();
    if (comp == null || comp.getClassName() == null || comp.getClassName().isEmpty()) {
      throw new IllegalArgumentException("Launch intent must specify a component: " + intent);
    }

    String name = normalizeClassName(comp.getClassName());
    Class<? extends Activity> cls;
    try {
      cls = Class.forName(name, true, ActivityStack.class.getClassLoader())
          .asSubclass(Activity.class);
    } catch (Exception e) {
      throw new RuntimeException("Failed to load launcher activity class: " + name, e);
    }

    System.out.println("[stack] launch " + name);
    ActivityController<? extends Activity> c = Robolectric.buildActivity(cls, intent);
    c.setup();
    try {
      c.windowFocusChanged(true);
    } catch (Throwable t) {
      logError("windowFocusChanged(true) " + name, t);
    }

    stack.add(new Entry(c, intent, intent, null, null, -1, State.RESUMED));
    ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
  }

  /** Returns the top activity on the stack, or null if the stack is empty. */
  public Activity top() {
    return stack.isEmpty() ? null : stack.get(stack.size() - 1).act();
  }

  /** Returns true if no activities remain on the stack. */
  public boolean isEmpty() {
    return stack.isEmpty();
  }

  /**
   * Drains pending activity starts from ShadowInstrumentation, finishes activities that have
   * requested finish or been destroyed, delivers results, and ensures the top activity is resumed.
   */
  public void processPending() {
    // ShadowInstrumentation's queue accessors are package-private; ShadowApplication
    // (a ShadowContextWrapper) exposes the same global queue publicly.
    org.robolectric.shadows.ShadowApplication si =
        (org.robolectric.shadows.ShadowApplication) Shadow.extract(app);

    for (int iter = 0; iter < MAX_PENDING_ITERATIONS; iter++) {
      boolean changed = false;

      ShadowActivity.IntentForResult ifr;
      while ((ifr = si.getNextStartedActivityForResult()) != null) {
        si.getNextStartedActivity();
        if (ifr.intent != null) {
          handleStart(ifr.intent, ifr.intent, ifr.requestCode);
          changed = true;
        }
      }

      for (int i = stack.size() - 1; i >= 0; i--) {
        if (i >= stack.size()) {
          continue;
        }
        Entry entry = stack.get(i);
        Activity act = entry.act();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
          finishEntry(entry);
          changed = true;
          if (i > stack.size()) {
            i = stack.size();
          }
        }
      }

      if (!changed) {
        break;
      }
    }

    if (!stack.isEmpty()) {
      Entry topEntry = stack.get(stack.size() - 1);
      if (topEntry.state != State.RESUMED) {
        bringToResumed(topEntry);
      }
    }
  }

  /**
   * Propagates a configuration change (such as a window resize) to visible activities immediately
   * and marks stopped activities dirty for deferred handling when they return to the foreground.
   */
  public void configurationChanged() {
    List<Entry> snapshot = new ArrayList<>(stack);
    for (Entry e : snapshot) {
      if (e.state == State.RESUMED || e.state == State.PAUSED) {
        e.configDirty = false;
        System.out.println("[stack] configurationChange " + e.className());
        try {
          e.c.configurationChange();
        } catch (Throwable t) {
          logError("configurationChange " + e.className(), t);
        }
      } else if (e.state == State.STOPPED) {
        e.configDirty = true;
      }
    }
  }

  /**
   * Injects resize-related configChanges flags into every registered activity of this package so
   * desktop window resizing triggers relayout rather than full activity recreation.
   */
  public void injectResizableConfigChanges() {
    try {
      PackageManager pm = app.getPackageManager();
      PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
      ShadowPackageManager spm = (ShadowPackageManager) Shadow.extract(pm);
      int mask =
          ActivityInfo.CONFIG_SCREEN_SIZE
              | ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
              | ActivityInfo.CONFIG_SCREEN_LAYOUT
              | ActivityInfo.CONFIG_ORIENTATION
              | CONFIG_WINDOW_CONFIGURATION;
      int count = 0;
      if (pi != null && pi.activities != null) {
        for (ActivityInfo ai : pi.activities) {
          if (ai == null) {
            continue;
          }
          ai.configChanges |= mask;
          spm.addOrUpdateActivity(ai);
          count++;
        }
      }
      System.out.println("[stack] injectResizableConfigChanges updated " + count + " activities");
    } catch (Throwable t) {
      logError("injectResizableConfigChanges", t);
    }
  }

  /** Forwards desktop host window focus changes to the top activity. */
  public void onHostFocus(boolean focused) {
    if (stack.isEmpty()) {
      return;
    }
    Entry topEntry = stack.get(stack.size() - 1);
    System.out.println("[stack] windowFocusChanged(" + focused + ") " + topEntry.className());
    try {
      topEntry.c.windowFocusChanged(focused);
    } catch (Throwable t) {
      logError("windowFocusChanged(" + focused + ") " + topEntry.className(), t);
    }
  }

  /**
   * Returns true if {@code root} belongs to a stopped or destroyed activity on this stack so the
   * compositor skips drawing occluded windows.
   */
  public boolean isHidden(View root) {
    if (root == null) {
      return false;
    }
    IBinder rootToken = root.getApplicationWindowToken();
    for (int i = 0, n = stack.size(); i < n; i++) {
      Entry e = stack.get(i);
      if (e.state != State.STOPPED && e.state != State.DESTROYED) {
        continue;
      }
      Activity act = e.act();
      if (act == null) {
        continue;
      }
      Window win = act.getWindow();
      if (win == null) {
        continue;
      }
      View decor = win.peekDecorView();
      if (decor == null) {
        continue;
      }
      if (root == decor) {
        return true;
      }
      if (rootToken != null && rootToken == decor.getApplicationWindowToken()) {
        return true;
      }
    }
    return false;
  }

  /** Pauses, stops, and destroys every remaining activity from top to bottom and clears the stack. */
  public void destroyAll() {
    for (int i = stack.size() - 1; i >= 0; i--) {
      Entry e = stack.get(i);
      teardownEntry(e);
    }
    stack.clear();
  }

  private void handleStart(Intent intent, Intent originalIntent, int requestCode) {
    Entry sourceEntry = stack.isEmpty() ? null : stack.get(stack.size() - 1);
    Activity source = sourceEntry != null ? sourceEntry.act() : null;

    if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
      Intent inner = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
      if (inner != null) {
        handleStart(inner, originalIntent, requestCode);
        return;
      }
    }

    PackageManager pm = app.getPackageManager();
    String targetName = resolveInternalTarget(pm, intent);
    if (targetName == null) {
      handleExternal(intent, originalIntent, requestCode, source);
      return;
    }

    ActivityInfo ai = null;
    try {
      ai = pm.getActivityInfo(new ComponentName(pkg, targetName), 0);
    } catch (Throwable ignored) {
      // Fall back to LAUNCH_MULTIPLE when activity metadata is unavailable.
    }

    int launchMode = ai != null ? ai.launchMode : ActivityInfo.LAUNCH_MULTIPLE;
    int flags = intent.getFlags();
    boolean clearTask =
        (flags & Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0
            && (flags & Intent.FLAG_ACTIVITY_NEW_TASK) != 0;
    boolean clearTop = (flags & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0;
    boolean singleTop = (flags & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0;
    boolean isSingleTaskOrInstance =
        launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
            || launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE;

    if (!clearTask) {
      int existingIdx = findTopmostIndex(targetName);
      if (existingIdx >= 0 && (clearTop || isSingleTaskOrInstance)) {
        for (int i = stack.size() - 1; i > existingIdx; i--) {
          Entry above = stack.get(i);
          System.out.println("[stack] clearTop destroy " + above.className());
          teardownEntry(above);
          stack.remove(i);
        }

        Entry existing = stack.get(existingIdx);
        if (singleTop || launchMode != ActivityInfo.LAUNCH_MULTIPLE || !clearTop) {
          if (existing.state != State.RESUMED) {
            bringToResumed(existing);
          }
          System.out.println("[stack] newIntent " + targetName);
          try {
            existing.c.newIntent(intent);
          } catch (Throwable t) {
            logError("newIntent " + targetName, t);
          }
          return;
        }

        System.out.println("[stack] clearTop recreate destroy " + existing.className());
        teardownEntry(existing);
        stack.remove(existingIdx);
      } else if (!stack.isEmpty()) {
        Entry topEntry = stack.get(stack.size() - 1);
        if (targetName.equals(topEntry.className())
            && (singleTop || launchMode == ActivityInfo.LAUNCH_SINGLE_TOP)) {
          if (topEntry.state != State.RESUMED) {
            bringToResumed(topEntry);
          }
          System.out.println("[stack] newIntent " + targetName);
          try {
            topEntry.c.newIntent(intent);
          } catch (Throwable t) {
            logError("newIntent " + targetName, t);
          }
          return;
        }
      }
    }

    List<Entry> entriesToClear = clearTask ? new ArrayList<>(stack) : null;
    Entry prev = stack.isEmpty() ? null : stack.get(stack.size() - 1);

    if (prev != null && prev.state == State.RESUMED) {
      if ((flags & Intent.FLAG_ACTIVITY_NO_USER_ACTION) == 0) {
        try {
          prev.c.userLeaving();
        } catch (Throwable t) {
          logError("userLeaving " + prev.className(), t);
        }
      }
      pauseEntry(prev);
    }

    if (intent.getComponent() == null) {
      intent.setComponent(new ComponentName(pkg, targetName));
    }

    Class<? extends Activity> cls;
    try {
      cls = Class.forName(targetName, true, ActivityStack.class.getClassLoader())
          .asSubclass(Activity.class);
    } catch (Throwable t) {
      logError("load activity " + targetName, t);
      if (requestCode >= 0) {
        deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
      }
      return;
    }

    System.out.println("[stack] start " + targetName);
    ActivityController<? extends Activity> controller;
    try {
      controller = Robolectric.buildActivity(cls, intent);
      controller.setup();
    } catch (Throwable t) {
      logError("setup activity " + targetName, t);
      if (requestCode >= 0) {
        deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
      }
      return;
    }

    try {
      controller.windowFocusChanged(true);
    } catch (Throwable t) {
      logError("windowFocusChanged(true) " + targetName, t);
    }

    boolean translucent = isTranslucent(controller.get());
    if (!translucent && prev != null && prev.state != State.STOPPED && prev.state != State.DESTROYED) {
      try {
        prev.c.saveInstanceState(new Bundle());
      } catch (Throwable t) {
        logError("saveInstanceState " + prev.className(), t);
      }
      stopEntry(prev);
    }

    Entry newEntry =
        new Entry(
            controller,
            intent,
            originalIntent,
            requestCode >= 0 ? source : null,
            requestCode >= 0 ? sourceEntry : null,
            requestCode,
            State.RESUMED);
    stack.add(newEntry);

    if (entriesToClear != null) {
      for (int i = entriesToClear.size() - 1; i >= 0; i--) {
        Entry old = entriesToClear.get(i);
        System.out.println("[stack] clearTask destroy " + old.className());
        teardownEntry(old);
        stack.remove(old);
      }
    }
  }

  private String resolveInternalTarget(PackageManager pm, Intent intent) {
    ComponentName comp = intent.getComponent();
    if (comp != null) {
      if (!pkg.equals(comp.getPackageName())) {
        return null;
      }
      String name = comp.getClassName();
      try {
        ActivityInfo ai = pm.getActivityInfo(comp, 0);
        if (ai != null && ai.targetActivity != null) {
          name = ai.targetActivity;
        }
      } catch (Throwable ignored) {
        // Not an activity-alias or not found in manifest; keep explicit component class name.
      }
      return normalizeClassName(name);
    }

    ResolveInfo ri = pm.resolveActivity(intent, 0);
    if (ri != null && ri.activityInfo != null && pkg.equals(ri.activityInfo.packageName)) {
      String name =
          ri.activityInfo.targetActivity != null
              ? ri.activityInfo.targetActivity
              : ri.activityInfo.name;
      return normalizeClassName(name);
    }
    return null;
  }

  private void finishEntry(Entry e) {
    boolean wasTop = !stack.isEmpty() && stack.get(stack.size() - 1) == e;
    System.out.println("[stack] finish " + e.className() + (wasTop ? " (top)" : ""));

    if (e.state == State.RESUMED) {
      pauseEntry(e);
    }

    if (wasTop && e.resultTo != null && e.requestCode >= 0) {
      Entry parent = findAliveParent(e);
      if (parent != null && e.act() != null) {
        try {
          ShadowActivity child = (ShadowActivity) Shadow.extract(e.act());
          int resultCode = child.getResultCode();
          Intent resultData = child.getResultIntent();
          System.out.println(
              "[stack] deliverResult to "
                  + parent.className()
                  + " req="
                  + e.requestCode
                  + " code="
                  + resultCode);
          ((ShadowActivity) Shadow.extract(parent.act()))
              .receiveResult(e.resultKeyIntent, resultCode, resultData);
        } catch (Throwable t) {
          logError("receiveResult to " + parent.className(), t);
        }
      }
    }

    if (e.state != State.STOPPED && e.state != State.DESTROYED) {
      stopEntry(e);
    }
    destroyEntry(e);
    stack.remove(e);
  }

  private void handleExternal(
      Intent intent, Intent originalIntent, int requestCode, Activity source) {
    String action = intent.getAction();
    Uri data = intent.getData();
    boolean resultDelivered = false;

    System.out.println("[stack] external action=" + action + " data=" + data);

    if (Intent.ACTION_VIEW.equals(action) && data != null) {
      String scheme = data.getScheme() != null ? data.getScheme().toLowerCase(Locale.ROOT) : "";
      switch (scheme) {
        case "http":
        case "https":
          openUrl(data.toString());
          break;
        case "market":
          String encodedQuery = data.getEncodedQuery();
          openUrl(
              "https://play.google.com/store/apps/details?"
                  + (encodedQuery != null ? encodedQuery : ""));
          break;
        case "mailto":
          openMail(data.toString());
          break;
        case "geo":
          String geoQuery = extractGeoQuery(data);
          openUrl(
              "https://www.google.com/maps/search/?api=1&query="
                  + URLEncoder.encode(geoQuery, StandardCharsets.UTF_8));
          break;
        case "tel":
        case "sms":
        case "smsto":
          toast("Phone features are not available on PC");
          break;
        default:
          toast("No PC app can open this");
          System.out.println("[stack] unhandled external intent: " + intent.toUri(0));
          break;
      }
    } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
      String text = extractShareText(intent, Intent.ACTION_SEND_MULTIPLE.equals(action));
      if (text != null && !text.isEmpty()) {
        CharSequence subjectCs = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
        String subject = subjectCs != null ? subjectCs.toString() : null;
        String payload =
            (subject != null && !subject.isEmpty()) ? (subject + "\n" + text) : text;
        try {
          Toolkit.getDefaultToolkit()
              .getSystemClipboard()
              .setContents(new StringSelection(payload), null);
          toast("Copied to clipboard");
        } catch (Throwable t) {
          logError("copy to clipboard", t);
          toast("No PC app can open this");
        }
      } else if (intent.hasExtra(Intent.EXTRA_STREAM)) {
        toast("Sharing files is not supported yet");
      } else {
        toast("No PC app can open this");
        System.out.println("[stack] unhandled external intent: " + intent.toUri(0));
      }
    } else if (Intent.ACTION_GET_CONTENT.equals(action)
        || Intent.ACTION_OPEN_DOCUMENT.equals(action)
        || Intent.ACTION_PICK.equals(action)) {
      if (requestCode >= 0) {
        File chosen = showFileDialog("Choose a file", FileDialog.LOAD, null);
        if (chosen != null && chosen.isFile()) {
          try {
            File pickedDir = new File(app.getCacheDir(), "shard-picked");
            if (!pickedDir.exists()) {
              pickedDir.mkdirs();
            }
            File copy = new File(pickedDir, chosen.getName());
            Files.copy(chosen.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Intent result = new Intent();
            result.setData(Uri.fromFile(copy));
            result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            deliverResult(source, originalIntent, Activity.RESULT_OK, result);
          } catch (Throwable t) {
            logError("copy picked file " + chosen, t);
            deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
          }
        } else {
          deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
        }
        resultDelivered = true;
      } else {
        toast("No PC app can open this");
        System.out.println("[stack] unhandled external intent: " + intent.toUri(0));
      }
    } else if (Intent.ACTION_CREATE_DOCUMENT.equals(action)) {
      String initialTitle = intent.getStringExtra(Intent.EXTRA_TITLE);
      File chosen = showFileDialog("Save file", FileDialog.SAVE, initialTitle);
      if (chosen != null) {
        try {
          File parent = chosen.getParentFile();
          if (parent != null && !parent.exists()) {
            parent.mkdirs();
          }
          if (!chosen.exists()) {
            chosen.createNewFile();
          }
          Intent result = new Intent();
          result.setData(Uri.fromFile(chosen));
          result.addFlags(
              Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
          if (requestCode >= 0) {
            deliverResult(source, originalIntent, Activity.RESULT_OK, result);
            resultDelivered = true;
          }
        } catch (Throwable t) {
          logError("create document " + chosen, t);
          if (requestCode >= 0) {
            deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
            resultDelivered = true;
          }
        }
      } else if (requestCode >= 0) {
        deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
        resultDelivered = true;
      }
    } else if (action != null && action.startsWith("android.settings.")) {
      toast("System settings are not available on PC");
    } else if (Intent.ACTION_DIAL.equals(action) || Intent.ACTION_CALL.equals(action)) {
      toast("Phone features are not available on PC");
    } else if (Intent.ACTION_SENDTO.equals(action) && data != null) {
      String scheme = data.getScheme() != null ? data.getScheme().toLowerCase(Locale.ROOT) : "";
      if ("mailto".equals(scheme)) {
        openMail(data.toString());
      } else if ("sms".equals(scheme) || "smsto".equals(scheme)) {
        toast("Phone features are not available on PC");
      } else {
        toast("No PC app can open this");
        System.out.println("[stack] unhandled external intent: " + intent.toUri(0));
      }
    } else {
      toast("No PC app can open this");
      System.out.println("[stack] unhandled external intent: " + intent.toUri(0));
    }

    if (requestCode >= 0 && !resultDelivered) {
      deliverResult(source, originalIntent, Activity.RESULT_CANCELED, null);
    }
  }

  private void bringToResumed(Entry e) {
    if (e.state == State.RESUMED) {
      return;
    }
    String name = e.className();
    if (e.configDirty) {
      e.configDirty = false;
      System.out.println("[stack] configurationChange (deferred) " + name);
      try {
        e.c.configurationChange();
      } catch (Throwable t) {
        logError("configurationChange " + name, t);
      }
    }
    if (e.state == State.STOPPED) {
      System.out.println("[stack] restart " + name);
      try {
        e.c.restart();
      } catch (Throwable t) {
        logError("restart " + name, t);
      }
      System.out.println("[stack] resume " + name);
      try {
        e.c.resume();
      } catch (Throwable t) {
        logError("resume " + name, t);
      }
    } else if (e.state == State.PAUSED) {
      System.out.println("[stack] resume " + name);
      try {
        e.c.resume();
      } catch (Throwable t) {
        logError("resume " + name, t);
      }
    }
    try {
      e.c.topActivityResumed(true);
    } catch (Throwable t) {
      logError("topActivityResumed(true) " + name, t);
    }
    try {
      e.c.windowFocusChanged(true);
    } catch (Throwable t) {
      logError("windowFocusChanged(true) " + name, t);
    }
    e.state = State.RESUMED;
  }

  private void pauseEntry(Entry e) {
    String name = e.className();
    try {
      e.c.topActivityResumed(false);
    } catch (Throwable t) {
      logError("topActivityResumed(false) " + name, t);
    }
    try {
      e.c.windowFocusChanged(false);
    } catch (Throwable t) {
      logError("windowFocusChanged(false) " + name, t);
    }
    System.out.println("[stack] pause " + name);
    try {
      e.c.pause();
    } catch (Throwable t) {
      logError("pause " + name, t);
    }
    e.state = State.PAUSED;
  }

  private void stopEntry(Entry e) {
    System.out.println("[stack] stop " + e.className());
    try {
      e.c.stop();
    } catch (Throwable t) {
      logError("stop " + e.className(), t);
    }
    e.state = State.STOPPED;
  }

  private void destroyEntry(Entry e) {
    if (e.state == State.DESTROYED) {
      return;
    }
    Activity act = e.act();
    if (act != null && !act.isDestroyed()) {
      System.out.println("[stack] destroy " + e.className());
      try {
        e.c.destroy();
      } catch (Throwable t) {
        logError("destroy " + e.className(), t);
      }
    }
    e.state = State.DESTROYED;
  }

  private void teardownEntry(Entry e) {
    if (e.state == State.RESUMED) {
      pauseEntry(e);
    }
    if (e.state != State.STOPPED && e.state != State.DESTROYED) {
      stopEntry(e);
    }
    destroyEntry(e);
  }

  private boolean isTranslucent(Activity activity) {
    if (activity == null) {
      return false;
    }
    try {
      Window window = activity.getWindow();
      if (window == null) {
        return false;
      }
      Method getWindowStyle = Window.class.getMethod("getWindowStyle");
      getWindowStyle.setAccessible(true);
      TypedArray ta = (TypedArray) getWindowStyle.invoke(window);
      if (ta == null) {
        return false;
      }
      Class<?> styleable =
          Class.forName(
              "com.android.internal.R$styleable", true, ActivityStack.class.getClassLoader());
      Field field = styleable.getField("Window_windowIsTranslucent");
      field.setAccessible(true);
      int index = field.getInt(null);
      return ta.getBoolean(index, false);
    } catch (Throwable t) {
      return false;
    }
  }

  private int findTopmostIndex(String className) {
    for (int i = stack.size() - 1; i >= 0; i--) {
      if (className.equals(stack.get(i).className())) {
        return i;
      }
    }
    return -1;
  }

  private Entry findAliveParent(Entry child) {
    for (int i = stack.size() - 1; i >= 0; i--) {
      Entry candidate = stack.get(i);
      if (candidate == child || candidate.state == State.DESTROYED) {
        continue;
      }
      Activity act = candidate.act();
      if (act != null && !act.isDestroyed() && act == child.resultTo) {
        return candidate;
      }
    }
    if (child.resultToEntry != null
        && child.resultToEntry != child
        && child.resultToEntry.state != State.DESTROYED
        && stack.contains(child.resultToEntry)) {
      Activity act = child.resultToEntry.act();
      if (act != null && !act.isDestroyed()) {
        return child.resultToEntry;
      }
    }
    return null;
  }

  private String normalizeClassName(String rawName) {
    if (rawName == null || rawName.isEmpty()) {
      return null;
    }
    if (rawName.startsWith(".")) {
      return pkg + rawName;
    }
    if (rawName.indexOf('.') < 0) {
      return pkg + "." + rawName;
    }
    return rawName;
  }

  private static String extractGeoQuery(Uri data) {
    String ssp = data.getSchemeSpecificPart();
    if (ssp == null) {
      return "";
    }
    int qIdx = ssp.indexOf('?');
    if (qIdx >= 0) {
      String queryPart = ssp.substring(qIdx + 1);
      for (String pair : queryPart.split("&")) {
        int eq = pair.indexOf('=');
        if (eq > 0 && "q".equals(pair.substring(0, eq))) {
          String rawVal = pair.substring(eq + 1);
          try {
            return URLDecoder.decode(rawVal, StandardCharsets.UTF_8);
          } catch (IllegalArgumentException ignored) {
            return rawVal;
          }
        }
      }
      return ssp.substring(0, qIdx);
    }
    return ssp;
  }

  private static String extractShareText(Intent intent, boolean multiple) {
    CharSequence single = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
    if (single != null) {
      return single.toString();
    }
    if (multiple) {
      ArrayList<CharSequence> list = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT);
      if (list != null && !list.isEmpty()) {
        StringBuilder sb = new StringBuilder();
        for (CharSequence cs : list) {
          if (cs == null) {
            continue;
          }
          if (sb.length() > 0) {
            sb.append('\n');
          }
          sb.append(cs);
        }
        return sb.toString();
      }
    }
    return null;
  }

  private File showFileDialog(String title, int mode, String initialFile) {
    File[] chosen = new File[1];
    Runnable showDialog =
        () -> {
          FileDialog fd = new FileDialog((Frame) null, title, mode);
          if (initialFile != null && !initialFile.isEmpty()) {
            fd.setFile(initialFile);
          }
          fd.setVisible(true);
          String dir = fd.getDirectory();
          String file = fd.getFile();
          fd.dispose();
          if (dir != null && file != null) {
            chosen[0] = new File(dir, file);
          }
        };
    try {
      if (EventQueue.isDispatchThread()) {
        showDialog.run();
      } else {
        EventQueue.invokeAndWait(showDialog);
      }
    } catch (Throwable t) {
      logError("FileDialog " + title, t);
    }
    return chosen[0];
  }

  private void openUrl(String url) {
    System.out.println("[stack] openUrl " + url);
    Thread t =
        new Thread(
            () -> {
              try {
                if (Desktop.isDesktopSupported()) {
                  Desktop.getDesktop().browse(new URI(url));
                }
              } catch (Throwable ex) {
                logError("openUrl " + url, ex);
              }
            },
            "shard-open-url");
    t.setDaemon(true);
    t.start();
  }

  private void openMail(String mailtoUri) {
    System.out.println("[stack] openMail " + mailtoUri);
    Thread t =
        new Thread(
            () -> {
              try {
                if (Desktop.isDesktopSupported()) {
                  Desktop.getDesktop().mail(new URI(mailtoUri));
                }
              } catch (Throwable ex) {
                logError("openMail " + mailtoUri, ex);
              }
            },
            "shard-open-mail");
    t.setDaemon(true);
    t.start();
  }

  private void toast(String msg) {
    System.out.println("[stack] toast: " + msg);
    try {
      Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
    } catch (Throwable t) {
      logError("toast " + msg, t);
    }
  }

  private void deliverResult(Activity source, Intent intent, int code, Intent data) {
    if (source == null) {
      return;
    }
    try {
      ((ShadowActivity) Shadow.extract(source)).receiveResult(intent, code, data);
    } catch (Throwable t) {
      logError("receiveResult on " + source.getClass().getName(), t);
    }
  }

  private static void logError(String context, Throwable t) {
    System.out.println("[stack] error in " + context + ": " + t);
  }
}
