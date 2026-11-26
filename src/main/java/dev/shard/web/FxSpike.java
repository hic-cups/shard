package dev.shard.web;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.Scene;
import javafx.scene.image.WritableImage;
import javafx.scene.web.WebView;

/** Feasibility spike (-Dshard.debug.fxspike=out.png): offscreen JavaFX WebKit inside the sandbox. */
public final class FxSpike {
  public static void run(String out) throws Exception {
    System.out.println("[fxspike] loader=" + FxSpike.class.getClassLoader());
    CountDownLatch started = new CountDownLatch(1);
    Platform.setImplicitExit(false);
    Platform.startup(started::countDown);
    System.out.println("[fxspike] started=" + started.await(20, TimeUnit.SECONDS));
    CountDownLatch done = new CountDownLatch(1);
    Platform.runLater(() -> {
      System.out.println("[fxspike] on fx thread");
      WebView wv = new WebView();
      wv.setPrefSize(400, 300);
      javafx.stage.Stage stage = new javafx.stage.Stage(javafx.stage.StageStyle.UTILITY);
      stage.setScene(new Scene(wv, 400, 300));
      stage.setX(-32000);
      stage.setY(-32000);
      stage.setOpacity(0.0);
      stage.show();
      wv.getEngine().getLoadWorker().stateProperty().addListener((o, a, st) -> {
        System.out.println("[fxspike] state=" + st + " ex=" + wv.getEngine().getLoadWorker().getException());
        if (st == Worker.State.SUCCEEDED) {
          Object r = wv.getEngine().executeScript("navigator.userAgent + ' | ' + (1+2)");
          System.out.println("[fxspike] js=" + r);
          javafx.animation.PauseTransition pt = new javafx.animation.PauseTransition(javafx.util.Duration.millis(400));
          pt.setOnFinished(ev -> {
            WritableImage img = wv.snapshot(null, null);
            System.out.println("[fxspike] snapshot " + img.getWidth() + "x" + img.getHeight()
                + " px(10,10)=" + Integer.toHexString(img.getPixelReader().getArgb(10, 10)));
            try {
              int w = (int) img.getWidth(), h = (int) img.getHeight();
              java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
              for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) bi.setRGB(x, y, img.getPixelReader().getArgb(x, y));
              javax.imageio.ImageIO.write(bi, "png", new java.io.File(out));
            } catch (Throwable t) {
              System.out.println("[fxspike] write failed " + t);
            }
            done.countDown();
          });
          pt.play();
        }
      });
      wv.getEngine().loadContent("<html><body style='background:#3367d6;color:white;font:24px sans-serif'>"
          + "<h1>WebKit in SHARD</h1><p id=p></p><script>document.getElementById('p').textContent="
          + "'ES: '+[1,2,3].map(x=>x*2).join(',')+' '+(typeof Promise)</script></body></html>");
    });
    System.out.println("[fxspike] done=" + done.await(30, TimeUnit.SECONDS));
  }
}
