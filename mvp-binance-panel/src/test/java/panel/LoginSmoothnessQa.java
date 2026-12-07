package panel;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.stage.Stage;
import panel.authview.AuthLayout;
import panel.design.ByxTheme;
import panel.motion.MotionPreference;
import panel.motion.MotionService;

/** Measures frame pacing and CPU of the animated login background (manual, not surefire). Usage: ... panel.LoginSmoothnessQa [seconds] */
public final class LoginSmoothnessQa {
    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 6;
        CountDownLatch done = new CountDownLatch(1);
        Platform.startup(() -> {
            MotionService motion = new MotionService();
            motion.preference.set(MotionPreference.valueOf(System.getProperty("byx.qa.motion", "FULL")));
            AuthLayout layout = new AuthLayout(motion, null, () -> { });
            layout.show("Sign in", List.of(new Label("Sign in")));
            Stage stage = new Stage();
            Scene scene = new Scene(layout, 1440, 900);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            stage.show();
            layout.brand().setFocusOverride(Boolean.TRUE);
            List<Double> deltas = new ArrayList<>();
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            long[] state = {0, 0, 0};
            Platform.runLater(() -> { });
            new AnimationTimer() {
                @Override
                public void handle(long now) {
                    if (state[0] == 0) {
                        state[0] = now;
                        state[2] = os.getProcessCpuTime();
                        state[1] = System.nanoTime();
                        return;
                    }
                    if (now - state[0] > 1_000_000_000L * 1) { // skip the first second (warm-up)
                    }
                    deltas.add((now - state[0]) / 1e6);
                    state[0] = now;
                    if (System.nanoTime() - state[1] > seconds * 1_000_000_000L) {
                        stop();
                        double cpu = (os.getProcessCpuTime() - state[2]) / 1e9 / ((System.nanoTime() - state[1]) / 1e9) * 100;
                        List<Double> d = new ArrayList<>(deltas.subList(Math.min(30, deltas.size() / 4), deltas.size()));
                        d.sort(Double::compare);
                        double p50 = d.get(d.size() / 2);
                        double p95 = d.get((int) (d.size() * 0.95));
                        long slow = d.stream().filter(x -> x > 25).count();
                        System.out.printf("PACING frames=%d pulse p50=%.1fms p95=%.1fms max=%.1fms slow(>25ms)=%d (%.1f%%) cpu=%.0f%% brandFrames=%d%n",
                                d.size(), p50, p95, d.get(d.size() - 1), slow, 100.0 * slow / d.size(), cpu, layout.brand().frames());
                        layout.dispose();
                        stage.close();
                        done.countDown();
                    }
                }
            }.start();
        });
        done.await();
        Platform.exit();
    }
}
