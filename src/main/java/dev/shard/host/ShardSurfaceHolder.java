package dev.shard.host;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/** Double-buffered, bitmap-backed SurfaceHolder for {@link ShardSurfaceView}. */
public final class ShardSurfaceHolder implements SurfaceHolder {
  private final SurfaceView view;
  private final List<Callback> callbacks = new CopyOnWriteArrayList<>();
  private final ReentrantLock drawLock = new ReentrantLock();
  private final Object frontLock = new Object();
  private final Paint copyPaint = new Paint();
  private final Paint scalePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Surface surface;
  private final View.OnLayoutChangeListener layoutListener =
      (v, l, t, r, b, ol, ot, or, ob) -> sync();

  private volatile boolean created;
  private int fixedW, fixedH;
  private int format = PixelFormat.RGB_565;
  private Bitmap back, front;
  private Canvas frontCanvas;
  private int bufW, bufH;

  ShardSurfaceHolder(SurfaceView view) {
    this.view = view;
    copyPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
    this.surface = new Surface();
    ShardSurface.register(surface, this);
  }

  boolean isCreated() {
    return created;
  }

  // ---- lifecycle, driven on the main thread ----

  void attach() {
    view.removeOnLayoutChangeListener(layoutListener);
    view.addOnLayoutChangeListener(layoutListener);
    view.post(this::sync);
  }

  void detach() {
    view.removeOnLayoutChangeListener(layoutListener);
    if (!created) return;
    created = false;
    for (Callback cb : callbacks) {
      try {
        cb.surfaceDestroyed(this);
      } catch (RuntimeException e) {
        System.out.println("[shard] surfaceDestroyed threw: " + e);
      }
    }
  }

  private void sync() {
    if (!view.isAttachedToWindow()) return;
    int w = fixedW > 0 ? fixedW : view.getWidth();
    int h = fixedH > 0 ? fixedH : view.getHeight();
    if (w <= 0 || h <= 0) return;
    boolean first = !created;
    boolean resized = w != bufW || h != bufH;
    if (!first && !resized) return;
    allocate(w, h);
    created = true;
    if (first) {
      for (Callback cb : callbacks) cb.surfaceCreated(this);
    }
    for (Callback cb : callbacks) cb.surfaceChanged(this, format, w, h);
    for (Callback cb : callbacks) {
      if (cb instanceof Callback2 cb2) cb2.surfaceRedrawNeeded(this);
    }
    view.invalidate();
  }

  private void allocate(int w, int h) {
    drawLock.lock();
    try {
      synchronized (frontLock) {
        Bitmap nb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Bitmap nf = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        boolean opaque = format != PixelFormat.TRANSLUCENT && format != PixelFormat.TRANSPARENT;
        if (opaque) {
          nb.eraseColor(Color.BLACK);
          nf.eraseColor(Color.BLACK);
        }
        back = nb;
        front = nf;
        frontCanvas = new Canvas(nf);
        bufW = w;
        bufH = h;
      }
    } finally {
      drawLock.unlock();
    }
  }

  /** Paints the latest posted frame into the SurfaceView's bounds (called from its draw pass). */
  void paint(Canvas canvas) {
    synchronized (frontLock) {
      if (front == null || !created) return;
      int vw = view.getWidth(), vh = view.getHeight();
      if (vw <= 0 || vh <= 0) return;
      if (vw == bufW && vh == bufH) {
        canvas.drawBitmap(front, 0, 0, null);
      } else {
        canvas.drawBitmap(front, null, new Rect(0, 0, vw, vh), scalePaint);
      }
    }
  }

  // ---- SurfaceHolder ----

  @Override
  public void addCallback(Callback callback) {
    if (!callbacks.contains(callback)) callbacks.add(callback);
  }

  @Override
  public void removeCallback(Callback callback) {
    callbacks.remove(callback);
  }

  @Override
  public boolean isCreating() {
    return false;
  }

  @Override
  public void setType(int type) {}

  @Override
  public void setFixedSize(int width, int height) {
    fixedW = width;
    fixedH = height;
    view.post(this::sync);
  }

  @Override
  public void setSizeFromLayout() {
    fixedW = fixedH = 0;
    view.post(this::sync);
  }

  @Override
  public void setFormat(int format) {
    this.format = format == PixelFormat.OPAQUE ? PixelFormat.RGB_565 : format;
  }

  @Override
  public void setKeepScreenOn(boolean screenOn) {}

  @Override
  public Canvas lockCanvas() {
    return lockCanvas(null);
  }

  @Override
  public Canvas lockCanvas(Rect dirty) {
    if (!created) return null;
    drawLock.lock();
    if (back == null) {
      drawLock.unlock();
      return null;
    }
    if (dirty != null) dirty.set(0, 0, bufW, bufH);
    return new Canvas(back);
  }

  @Override
  public Canvas lockHardwareCanvas() {
    return lockCanvas(null);
  }

  @Override
  public void unlockCanvasAndPost(Canvas canvas) {
    if (!drawLock.isHeldByCurrentThread()) {
      throw new IllegalStateException("Surface was not locked by this thread");
    }
    try {
      synchronized (frontLock) {
        if (frontCanvas != null && back != null) frontCanvas.drawBitmap(back, 0, 0, copyPaint);
      }
    } finally {
      drawLock.unlock();
    }
    view.postInvalidate();
  }

  @Override
  public Rect getSurfaceFrame() {
    return new Rect(0, 0, bufW, bufH);
  }

  @Override
  public Surface getSurface() {
    return surface;
  }
}
