package dev.shard.ui;

/**
 * Events produced by {@link HostWindow} on the AWT thread and consumed by the Android
 * main thread (dev.shard.host.AppRuntime) through a thread-safe queue.
 *
 * All coordinates are in physical window-content pixels, which map 1:1 onto Android
 * pixels (SHARD runs with sun.java2d.uiScale=1 and picks the Android density itself).
 */
public sealed interface HostEvent {

  /** Pointer (mouse used as a finger). action: DOWN, MOVE (only while pressed), UP, CANCEL. */
  record Pointer(Action action, float x, float y, long whenMillis) implements HostEvent {
    public enum Action { DOWN, MOVE, UP, CANCEL }
  }

  /** Mouse moved with no button pressed (for hover). */
  record Hover(float x, float y, long whenMillis) implements HostEvent {}

  /**
   * Mouse wheel / touchpad scroll. Positive dy = content should scroll down (wheel rotated
   * towards the user), in "notches" (may be fractional for precision touchpads).
   * ctrl = Ctrl was held (pinch-zoom request).
   */
  record Scroll(float x, float y, float dx, float dy, boolean ctrl, long whenMillis)
      implements HostEvent {}

  /**
   * Physical key press/release. awtKeyCode = java.awt.event.KeyEvent.VK_*. modifiers =
   * java.awt.event.InputEvent extended modifiers (SHIFT_DOWN_MASK, CTRL_DOWN_MASK,
   * ALT_DOWN_MASK, META_DOWN_MASK). keyChar = the character for this key or
   * java.awt.event.KeyEvent.CHAR_UNDEFINED.
   */
  record Key(boolean down, int awtKeyCode, int modifiers, char keyChar, long whenMillis)
      implements HostEvent {}

  /**
   * Committed text (from AWT keyTyped or Windows IME composition commit). Never contains
   * control characters (backspace/enter/tab/escape are delivered only as {@link Key}).
   * Emitted only when Ctrl/Alt are NOT held (so Ctrl+C is a Key, not Text).
   */
  record Text(String text, long whenMillis) implements HostEvent {}

  /** Android "Back" request (Esc key, right mouse button, mouse button 4, title-bar Back). */
  record Back(long whenMillis) implements HostEvent {}

  /** Content area resized to width x height physical pixels (debounced by the window). */
  record Resize(int width, int height) implements HostEvent {}

  /** Window gained (true) or lost (false) OS focus. */
  record Focus(boolean focused) implements HostEvent {}

  /** User asked to close the window. */
  record Close() implements HostEvent {}
}
