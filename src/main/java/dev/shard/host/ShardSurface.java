package dev.shard.host;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.Surface;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeSurface;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import static org.robolectric.util.reflector.Reflector.reflector;

/**
 * Routes Surface.lockCanvas/unlockCanvasAndPost of surfaces handed out by a
 * {@link ShardSurfaceHolder} (holder.getSurface()) to that holder's buffers. Other surfaces keep
 * Robolectric's behaviour.
 */
@Implements(
    className = "android.view.Surface",
    minSdk = 0,
    isInAndroidSdk = false,
    callNativeMethodsByDefault = true)
public class ShardSurface extends ShadowNativeSurface {
  private static final Map<Surface, ShardSurfaceHolder> HOLDERS =
      Collections.synchronizedMap(new WeakHashMap<>());

  @RealObject private Surface self;

  static void register(Surface s, ShardSurfaceHolder h) {
    HOLDERS.put(s, h);
  }

  private ShardSurfaceHolder holder() {
    return self == null ? null : HOLDERS.get(self);
  }

  @Implementation
  protected boolean isValid() {
    ShardSurfaceHolder h = holder();
    return h != null ? h.isCreated() : real().isValid();
  }

  @Implementation
  protected Canvas lockCanvas(Rect inOutDirty) {
    ShardSurfaceHolder h = holder();
    return h != null ? h.lockCanvas(inOutDirty) : real().lockCanvas(inOutDirty);
  }

  @Implementation
  protected Canvas lockHardwareCanvas() {
    ShardSurfaceHolder h = holder();
    return h != null ? h.lockCanvas(null) : real().lockHardwareCanvas();
  }

  @Implementation
  protected void unlockCanvasAndPost(Canvas canvas) {
    ShardSurfaceHolder h = holder();
    if (h != null) h.unlockCanvasAndPost(canvas);
    else real().unlockCanvasAndPost(canvas);
  }

  private SurfaceReflector real() {
    return reflector(SurfaceReflector.class, self);
  }

  @ForType(Surface.class)
  interface SurfaceReflector {
    @Direct
    boolean isValid();

    @Direct
    Canvas lockCanvas(Rect inOutDirty);

    @Direct
    Canvas lockHardwareCanvas();

    @Direct
    void unlockCanvasAndPost(Canvas canvas);
  }
}
