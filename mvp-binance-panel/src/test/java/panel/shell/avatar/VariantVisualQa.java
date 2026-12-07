package panel.shell.avatar;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.SnapshotParameters;
import javafx.scene.control.Button;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.HBox;
import javafx.scene.transform.Transform;
import javafx.stage.Stage;
import panel.design.ByxTheme;
import panel.motion.MotionPreference;
import panel.motion.MotionService;

/** Renders the three REAL variants (NAVIGATION header size, ASSISTANT 44, BOT 160) to PNGs. Manual, not surefire. Usage: ... VariantVisualQa OUTDIR [theme] */
public final class VariantVisualQa {
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        Files.createDirectories(out);
        CountDownLatch done = new CountDownLatch(1);
        Platform.startup(() -> {
            try {
                MotionService motion = new MotionService();
                motion.preference.set(MotionPreference.OFF);
                Button nav = new Button();
                nav.getStyleClass().add("byx-avatar");
                nav.setMinSize(36, 36);
                nav.setPrefSize(36, 36);
                nav.setMaxSize(36, 36);
                MascotAvatar n = new MascotAvatar(nav, motion, System::nanoTime, false);
                MascotAvatar a = MascotAvatar.standalone(AvatarMotion.Variant.ASSISTANT, 44, motion);
                MascotAvatar b = MascotAvatar.standalone(AvatarMotion.Variant.BOT, 160, motion);
                HBox row = new HBox(48, nav, a.view(), b.view());
                row.setStyle("-fx-padding: 40; -fx-alignment: center-left; -fx-background-color: #0B0E16;");
                Scene scene = new Scene(row);
                ByxTheme.apply(scene);
                Stage st = new Stage();
                st.setScene(scene);
                st.show();
                row.applyCss();
                row.layout();
                snap(row, out.resolve("variants-1x-row.png"), 1);
                snap(row, out.resolve("variants-6x-row.png"), 6);
                snap(nav, out.resolve("navigation-12x.png"), 12);
                snap(a.view(), out.resolve("assistant-8x.png"), 8);
                snap(b.view(), out.resolve("bot-4x.png"), 4);
                st.close();
                System.out.println("VARIANT_VISUAL_QA_OK " + out);
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                done.countDown();
            }
        });
        done.await();
        Platform.exit();
    }

    private static void snap(javafx.scene.Node n, Path file, double zoom) throws Exception {
        SnapshotParameters sp = new SnapshotParameters();
        sp.setTransform(Transform.scale(zoom, zoom));
        sp.setFill(javafx.scene.paint.Color.web("#0B0E16"));
        javafx.geometry.Bounds b = n.getBoundsInLocal();
        WritableImage img = new WritableImage((int) Math.ceil((b.getWidth() + 28) * zoom), (int) Math.ceil((b.getHeight() + 28) * zoom));
        sp.setViewport(new javafx.geometry.Rectangle2D(b.getMinX() - 14, b.getMinY() - 14, b.getWidth() + 28, b.getHeight() + 28));
        n.snapshot(sp, img);
        java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage((int) img.getWidth(), (int) img.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var pr = img.getPixelReader();
        for (int y = 0; y < bi.getHeight(); y++) {
            for (int x = 0; x < bi.getWidth(); x++) {
                bi.setRGB(x, y, pr.getArgb(x, y));
            }
        }
        javax.imageio.ImageIO.write(bi, "png", file.toFile());
    }
}
