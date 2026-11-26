package dev.shard.host;

import android.graphics.Canvas;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSurfaceView;

/**
 * SurfaceView with a real, drawable surface. Robolectric's stock shadow hands out a holder whose
 * lockCanvas() returns null, so games, level meters, camera previews etc. render nothing.
 *
 * <p>SHARD backs every SurfaceView with a {@link ShardSurfaceHolder} (two ARGB bitmaps). The app
 * draws into the back buffer from any thread; unlockCanvasAndPost publishes it to the front buffer
 * and invalidates the view. The view's own draw pass paints the front buffer into its slot, so the
 * surface composes in hierarchy order (TextureView semantics), and overlays drawn after it stay on top.
 *
 * <p>Registered via the {@code shadows=} line of the per-app robolectric.properties.
 */
@Implements(className = "android.view.SurfaceView", isInAndroidSdk = false)
public class ShardSurfaceView extends ShadowSurfaceView {
  private ShardSurfaceHolder holder;

  private ShardSurfaceHolder holder() {
    if (holder == null) holder = new ShardSurfaceHolder((SurfaceView) realView);
    return holder;
  }

  @Implementation
  @Override
  protected SurfaceHolder getHolder() {
    return holder();
  }

  @Implementation
  @Override
  protected void onAttachedToWindow() {
    holder().attach();
  }

  @Implementation
  protected void onDetachedFromWindow() {
    holder().detach();
  }

  /** Used when the SurfaceView draws itself (willNotDraw == false). */
  @Implementation
  protected void draw(Canvas canvas) {
    holder().paint(canvas);
  }

  /** Used when the parent skips draw() (SurfaceView defaults to willNotDraw == true). */
  @Implementation
  protected void dispatchDraw(Canvas canvas) {
    holder().paint(canvas);
  }

  @Implementation
  protected void onWindowVisibilityChanged(int visibility) {}

  @Implementation
  protected void setZOrderOnTop(boolean onTop) {}

  @Implementation
  protected void setZOrderMediaOverlay(boolean isMediaOverlay) {}
}
