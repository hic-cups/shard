package dev.shard.host;

import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;

/** Plain Swing crash report (outer JVM side, no android.* types). */
final class CrashDialog {
  private CrashDialog() {}

  static void show(String label, String trace, String logPath) {
    if (GraphicsEnvironment.isHeadless() || Boolean.getBoolean("shard.headless")) return;
    String head = label + " stopped.\n" + (logPath != null ? "Full log: " + logPath + "\n" : "");
    JTextArea ta = new JTextArea(head + "\n" + trace);
    ta.setEditable(false);
    ta.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    JScrollPane sp = new JScrollPane(ta);
    sp.setPreferredSize(new Dimension(820, 420));
    JOptionPane.showMessageDialog(null, sp, "SHARD - " + label + " crashed", JOptionPane.ERROR_MESSAGE);
  }
}
