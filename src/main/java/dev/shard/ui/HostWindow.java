package dev.shard.ui;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.platform.win32.Shell32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.IllegalComponentStateException;
import java.awt.Image;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.InputMethodEvent;
import java.awt.event.InputMethodListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.WindowFocusListener;
import java.awt.font.TextHitInfo;
import java.awt.geom.AffineTransform;
import java.awt.im.InputMethodRequests;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.lang.reflect.InvocationTargetException;
import java.text.AttributedCharacterIterator;
import java.text.AttributedString;
import java.text.CharacterIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.WindowConstants;

/**
 * Platform-neutral Swing host window that displays Android frames rendered by the SHARD
 * compositor and translates AWT/Swing mouse, keyboard, IME, resize, focus, and close events
 * into {@link HostEvent} instances consumed by the Android main thread.
 *
 * <p>All public methods are designed to be called from outside the AWT Event Dispatch Thread
 * (specifically the Robolectric/Android main thread). Every Swing mutation is marshaled onto
 * the EDT.
 */
public final class HostWindow {

  private static final Color BACKGROUND_COLOR = new Color(0x202020);
  private static final int MIN_CONTENT_WIDTH = 240;
  private static final int MIN_CONTENT_HEIGHT = 320;
  private static final int RESIZE_DEBOUNCE_MS = 120;
  private static final int[] ICON_SIZES = {16, 24, 32, 48, 64, 256};

  private static final int DWMWA_USE_IMMERSIVE_DARK_MODE = 20;
  private static final int DWMWA_SYSTEMBACKDROP_TYPE = 38;
  private static final int DWMSBT_MAINWINDOW_MICA = 2;

  static {
    String pkg = System.getProperty("shard.pkg");
    if (pkg != null && !pkg.isEmpty()) {
      try {
        Shell32.INSTANCE.SetCurrentProcessExplicitAppUserModelID(
            new WString("Shard.App." + pkg));
      } catch (Throwable ignored) {
        // Non-Windows host or unavailable Shell32 API; continue without explicit AppUserModelID.
      }
    }
    try {
      UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
    } catch (Throwable ignored) {
      // Fall back to default Swing look and feel.
    }
  }

  /** Minimal JNA binding to Windows DWM for dark title bar and Mica backdrop styling. */
  interface Dwmapi extends StdCallLibrary {
    Dwmapi I = Native.load("dwmapi", Dwmapi.class);

    int DwmSetWindowAttribute(WinDef.HWND hwnd, int attr, IntByReference value, int size);
  }

  private final LinkedBlockingQueue<HostEvent> events = new LinkedBlockingQueue<>();

  /** Inject a synthetic host event (debug scripts, automation). Thread-safe. */
  public void inject(HostEvent e) {
    events.offer(e);
  }
  private final Object frameLock = new Object();

  private JFrame frame;
  private Surface surface;
  private Timer resizeTimer;

  // Double-buffered RGB pixel surfaces. front* is read by the EDT under frameLock;
  // back* is written exclusively by the producer thread between beginFrame and endFrame.
  private BufferedImage frontImage;
  private int[] frontPixels;
  private BufferedImage backImage;
  private int[] backPixels;

  private volatile int contentWidth;
  private volatile int contentHeight;

  // EDT-only state.
  private int lastEmittedWidth;
  private int lastEmittedHeight;
  private boolean primaryButtonDown;

  /**
   * Creates the host window on the EDT without making it visible yet. Call {@link #show()}
   * to display the window.
   *
   * @param title initial window title
   * @param contentWidth initial content area width in physical pixels
   * @param contentHeight initial content area height in physical pixels
   * @param iconOrNull optional window icon image (scaled to standard Windows icon sizes)
   */
  public HostWindow(String title, int contentWidth, int contentHeight, Image iconOrNull) {
    int initialWidth = Math.max(1, contentWidth);
    int initialHeight = Math.max(1, contentHeight);
    this.contentWidth = initialWidth;
    this.contentHeight = initialHeight;

    runOnEdtAndWait(() -> initOnEdt(title, initialWidth, initialHeight, iconOrNull));
  }

  private void initOnEdt(String title, int initialWidth, int initialHeight, Image iconOrNull) {
    lastEmittedWidth = initialWidth;
    lastEmittedHeight = initialHeight;

    frame = new JFrame(title != null ? title : "");
    frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
    frame.setBackground(BACKGROUND_COLOR);
    if (iconOrNull != null) {
      frame.setIconImages(buildIconVariants(iconOrNull));
    }

    surface = new Surface(initialWidth, initialHeight);
    frame.setContentPane(surface);

    resizeTimer = new Timer(RESIZE_DEBOUNCE_MS, e -> emitResizeIfChanged());
    resizeTimer.setRepeats(false);

    installSurfaceListeners();
    installWindowListeners();

    frame.pack();
    Insets insets = frame.getInsets();
    frame.setMinimumSize(
        new Dimension(
            MIN_CONTENT_WIDTH + insets.left + insets.right,
            MIN_CONTENT_HEIGHT + insets.top + insets.bottom));
    frame.setLocationRelativeTo(null);

    applyWindowsChrome();
  }

  private void installSurfaceListeners() {
    MouseAdapter mouseHandler =
        new MouseAdapter() {
          @Override
          public void mousePressed(MouseEvent e) {
            long now = System.currentTimeMillis();
            int button = e.getButton();
            if (button == MouseEvent.BUTTON1) {
              surface.requestFocusInWindow();
              primaryButtonDown = true;
              events.offer(
                  new HostEvent.Pointer(
                      HostEvent.Pointer.Action.DOWN, e.getX(), e.getY(), now));
            } else if (button == MouseEvent.BUTTON3 || button == 4) {
              events.offer(new HostEvent.Back(now));
            }
          }

          @Override
          public void mouseDragged(MouseEvent e) {
            if (primaryButtonDown
                || (e.getModifiersEx() & InputEvent.BUTTON1_DOWN_MASK) != 0) {
              events.offer(
                  new HostEvent.Pointer(
                      HostEvent.Pointer.Action.MOVE,
                      e.getX(),
                      e.getY(),
                      System.currentTimeMillis()));
            }
          }

          @Override
          public void mouseReleased(MouseEvent e) {
            if (e.getButton() == MouseEvent.BUTTON1) {
              primaryButtonDown = false;
              events.offer(
                  new HostEvent.Pointer(
                      HostEvent.Pointer.Action.UP,
                      e.getX(),
                      e.getY(),
                      System.currentTimeMillis()));
            }
          }

          @Override
          public void mouseMoved(MouseEvent e) {
            events.offer(
                new HostEvent.Hover(e.getX(), e.getY(), System.currentTimeMillis()));
          }

          @Override
          public void mouseWheelMoved(MouseWheelEvent e) {
            float rot = (float) e.getPreciseWheelRotation();
            boolean shift = e.isShiftDown();
            boolean ctrl = e.isControlDown();
            float dx = shift ? rot : 0f;
            float dy = shift ? 0f : rot;
            events.offer(
                new HostEvent.Scroll(
                    e.getX(), e.getY(), dx, dy, ctrl, System.currentTimeMillis()));
          }
        };

    surface.addMouseListener(mouseHandler);
    surface.addMouseMotionListener(mouseHandler);
    surface.addMouseWheelListener(mouseHandler);

    surface.addKeyListener(
        new KeyAdapter() {
          @Override
          public void keyPressed(KeyEvent e) {
            long now = System.currentTimeMillis();
            if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
              events.offer(new HostEvent.Back(now));
            } else {
              events.offer(
                  new HostEvent.Key(
                      true, e.getKeyCode(), e.getModifiersEx(), e.getKeyChar(), now));
            }
            e.consume();
          }

          @Override
          public void keyReleased(KeyEvent e) {
            if (e.getKeyCode() != KeyEvent.VK_ESCAPE) {
              events.offer(
                  new HostEvent.Key(
                      false,
                      e.getKeyCode(),
                      e.getModifiersEx(),
                      e.getKeyChar(),
                      System.currentTimeMillis()));
            }
            e.consume();
          }

          @Override
          public void keyTyped(KeyEvent e) {
            char c = e.getKeyChar();
            boolean ctrl = e.isControlDown();
            boolean alt = e.isAltDown();
            // Emit printable text only when Ctrl XOR Alt is not held (allows plain typing
            // as well as Windows AltGr, which reports both Ctrl and Alt down).
            if (c != KeyEvent.CHAR_UNDEFINED && c >= 0x20 && c != 0x7f && !(ctrl ^ alt)) {
              events.offer(
                  new HostEvent.Text(String.valueOf(c), System.currentTimeMillis()));
            }
            e.consume();
          }
        });

    surface.addInputMethodListener(
        new InputMethodListener() {
          @Override
          public void inputMethodTextChanged(InputMethodEvent e) {
            AttributedCharacterIterator text = e.getText();
            int committedCount = e.getCommittedCharacterCount();
            if (text != null && committedCount > 0) {
              StringBuilder sb = new StringBuilder(committedCount);
              char ch = text.first();
              for (int i = 0; i < committedCount && ch != CharacterIterator.DONE; i++) {
                sb.append(ch);
                ch = text.next();
              }
              if (sb.length() > 0) {
                events.offer(new HostEvent.Text(sb.toString(), System.currentTimeMillis()));
              }
            }
            e.consume();
          }

          @Override
          public void caretPositionChanged(InputMethodEvent e) {
            e.consume();
          }
        });

    surface.addComponentListener(
        new ComponentAdapter() {
          @Override
          public void componentResized(ComponentEvent e) {
            resizeTimer.restart();
          }
        });
  }

  private void installWindowListeners() {
    frame.addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosing(WindowEvent e) {
            events.offer(new HostEvent.Close());
          }
        });

    frame.addWindowFocusListener(
        new WindowFocusListener() {
          @Override
          public void windowGainedFocus(WindowEvent e) {
            events.offer(new HostEvent.Focus(true));
            surface.requestFocusInWindow();
          }

          @Override
          public void windowLostFocus(WindowEvent e) {
            events.offer(new HostEvent.Focus(false));
          }
        });
  }

  private void emitResizeIfChanged() {
    int w = surface.getWidth();
    int h = surface.getHeight();
    if (w > 0 && h > 0 && (w != lastEmittedWidth || h != lastEmittedHeight)) {
      lastEmittedWidth = w;
      lastEmittedHeight = h;
      contentWidth = w;
      contentHeight = h;
      events.offer(new HostEvent.Resize(w, h));
    }
  }

  private void applyWindowsChrome() {
    try {
      if (frame == null || !frame.isDisplayable()) {
        return;
      }
      Pointer ptr = Native.getComponentPointer(frame);
      if (ptr == null) {
        return;
      }
      WinDef.HWND hwnd = new WinDef.HWND(ptr);
      Dwmapi.I.DwmSetWindowAttribute(
          hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, new IntByReference(1), 4);
      Dwmapi.I.DwmSetWindowAttribute(
          hwnd, DWMWA_SYSTEMBACKDROP_TYPE, new IntByReference(DWMSBT_MAINWINDOW_MICA), 4);
    } catch (Throwable ignored) {
      // Non-Windows OS or older Windows version without these DWM attributes.
    }
  }

  /** Makes the host window visible and requests input focus on the rendering surface. */
  public void show() {
    runOnEdtAndWait(
        () -> {
          frame.setVisible(true);
          applyWindowsChrome();
          surface.requestFocusInWindow();
        });
  }

  /** Non-blocking poll for the next pending host event, or {@code null} if none is queued. */
  public HostEvent poll() {
    return events.poll();
  }

  /**
   * Waits up to {@code timeoutNanos} for the next host event, returning {@code null} if the
   * timeout elapses first.
   */
  public HostEvent poll(long timeoutNanos) throws InterruptedException {
    return events.poll(timeoutNanos, TimeUnit.NANOSECONDS);
  }

  /**
   * Acquires the back-buffer pixel array ({@link BufferedImage#TYPE_INT_RGB}, row stride equal
   * to {@code width}) for rendering the next frame. Reallocates the back buffer if its
   * dimensions differ from {@code width x height}.
   */
  public int[] beginFrame(int width, int height) {
    if (width <= 0 || height <= 0) {
      throw new IllegalArgumentException("Invalid frame dimensions: " + width + "x" + height);
    }
    if (backImage == null
        || backImage.getWidth() != width
        || backImage.getHeight() != height) {
      backImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
      backPixels = ((DataBufferInt) backImage.getRaster().getDataBuffer()).getData();
    }
    return backPixels;
  }

  /** Publishes the completed back buffer to the front buffer and schedules a surface repaint. */
  public void endFrame() {
    synchronized (frameLock) {
      BufferedImage tmpImg = frontImage;
      int[] tmpPixels = frontPixels;
      frontImage = backImage;
      frontPixels = backPixels;
      backImage = tmpImg;
      backPixels = tmpPixels;
    }
    surface.repaint();
  }

  /** Updates the window title asynchronously on the EDT. */
  public void setTitle(String title) {
    String safeTitle = title != null ? title : "";
    SwingUtilities.invokeLater(
        () -> {
          if (frame != null) {
            frame.setTitle(safeTitle);
          }
        });
  }

  /** Updates the window icon asynchronously on the EDT using standard scaled variants. */
  public void setIcon(Image icon) {
    List<Image> variants = icon != null ? buildIconVariants(icon) : List.of();
    SwingUtilities.invokeLater(
        () -> {
          if (frame != null) {
            frame.setIconImages(variants);
          }
        });
  }

  /** Disposes the window and stops internal timers asynchronously on the EDT. */
  public void close() {
    SwingUtilities.invokeLater(
        () -> {
          if (resizeTimer != null) {
            resizeTimer.stop();
          }
          if (frame != null) {
            frame.dispose();
          }
        });
  }

  /** Returns the current emitted content width in physical pixels. */
  public int contentWidth() {
    return contentWidth;
  }

  /** Returns the current emitted content height in physical pixels. */
  public int contentHeight() {
    return contentHeight;
  }

  private static List<Image> buildIconVariants(Image source) {
    List<Image> result = new ArrayList<>(ICON_SIZES.length);
    for (int size : ICON_SIZES) {
      BufferedImage scaled = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
      Graphics2D g = scaled.createGraphics();
      try {
        g.setRenderingHint(
            RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(source, 0, 0, size, size, null);
      } finally {
        g.dispose();
      }
      result.add(scaled);
    }
    return result;
  }

  private static void runOnEdtAndWait(Runnable task) {
    if (SwingUtilities.isEventDispatchThread()) {
      task.run();
      return;
    }
    try {
      SwingUtilities.invokeAndWait(task);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Interrupted while waiting for EDT", e);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new RuntimeException("EDT task failed", cause);
    }
  }

  /**
   * Custom non-double-buffered rendering surface that blits full composited frames 1:1 in
   * physical pixels and provides minimal IME positioning support.
   */
  private final class Surface extends JComponent {

    private final InputMethodRequests imeRequests = new SurfaceInputMethodRequests();

    Surface(int width, int height) {
      setOpaque(true);
      setBackground(BACKGROUND_COLOR);
      setFocusable(true);
      setFocusTraversalKeysEnabled(false);
      enableInputMethods(true);
      setDoubleBuffered(false);
      setPreferredSize(new Dimension(width, height));
      setMinimumSize(new Dimension(MIN_CONTENT_WIDTH, MIN_CONTENT_HEIGHT));
    }

    @Override
    public InputMethodRequests getInputMethodRequests() {
      return imeRequests;
    }

    @Override
    protected void paintComponent(Graphics g) {
      Graphics2D g2 = (Graphics2D) g.create();
      try {
        AffineTransform tx = g2.getTransform();
        double sx = tx.getScaleX();
        double sy = tx.getScaleY();
        int areaW = getWidth();
        int areaH = getHeight();

        // Enforce 1 image pixel = 1 physical pixel even if AWT applied a HiDPI scale.
        if ((sx != 1.0 && sx > 0.0) || (sy != 1.0 && sy > 0.0)) {
          g2.scale(1.0 / sx, 1.0 / sy);
          areaW = (int) Math.ceil(areaW * sx);
          areaH = (int) Math.ceil(areaH * sy);
        }

        synchronized (frameLock) {
          if (frontImage == null) {
            g2.setColor(BACKGROUND_COLOR);
            g2.fillRect(0, 0, areaW, areaH);
            return;
          }
          int imgW = frontImage.getWidth();
          int imgH = frontImage.getHeight();
          g2.drawImage(frontImage, 0, 0, null);
          if (areaW > imgW || areaH > imgH) {
            g2.setColor(BACKGROUND_COLOR);
            if (areaW > imgW) {
              g2.fillRect(imgW, 0, areaW - imgW, areaH);
            }
            if (areaH > imgH) {
              g2.fillRect(0, imgH, imgW, areaH - imgH);
            }
          }
        }
      } finally {
        g2.dispose();
      }
    }

    private final class SurfaceInputMethodRequests implements InputMethodRequests {
      @Override
      public Rectangle getTextLocation(TextHitInfo offset) {
        try {
          Point screenPos = getLocationOnScreen();
          int x = screenPos.x + 16;
          int y = screenPos.y + Math.max(0, getHeight() - 32);
          return new Rectangle(x, y, 0, 20);
        } catch (IllegalComponentStateException e) {
          return new Rectangle(0, 0, 0, 0);
        }
      }

      @Override
      public TextHitInfo getLocationOffset(int x, int y) {
        return null;
      }

      @Override
      public int getInsertPositionOffset() {
        return 0;
      }

      @Override
      public AttributedCharacterIterator getCommittedText(
          int beginIndex, int endIndex, AttributedCharacterIterator.Attribute[] attributes) {
        return new AttributedString("").getIterator();
      }

      @Override
      public int getCommittedTextLength() {
        return 0;
      }

      @Override
      public AttributedCharacterIterator cancelLatestCommittedText(
          AttributedCharacterIterator.Attribute[] attributes) {
        return null;
      }

      @Override
      public AttributedCharacterIterator getSelectedText(
          AttributedCharacterIterator.Attribute[] attributes) {
        return null;
      }
    }
  }
}
