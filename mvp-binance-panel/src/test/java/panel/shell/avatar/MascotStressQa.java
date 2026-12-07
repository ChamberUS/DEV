package panel.shell.avatar;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import panel.design.ByxTheme;
import panel.motion.MotionPreference;
import panel.motion.MotionService;
import panel.nav.Navigator;
import panel.shell.ByxShell;
import panel.shell.LegacyHost;
import panel.shell.ShellRouter;
import panel.shell.UserMenu;

/**
 * Manual stress harness (not surefire): rapid mascot clicks against the REAL shell, measuring pulse pacing, CPU, scene-graph size, active
 * timers/filters. Usage: java -cp ... panel.shell.avatar.MascotStressQa [clicks] [gapMs]
 */
public final class MascotStressQa {
    static int count(Node n) {
        int c = 1;
        if (n instanceof Parent p) {
            for (Node k : p.getChildrenUnmodifiable()) {
                c += count(k);
            }
        }
        return c;
    }

    public static void main(String[] args) throws Exception {
        int clicks = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        long gap = args.length > 1 ? Long.parseLong(args[1]) : 30;
        boolean assistant = Boolean.getBoolean("byx.qa.assistant");
        CountDownLatch done = new CountDownLatch(1);
        Platform.startup(() -> {
            MotionService motion = new MotionService();
            motion.preference.set(MotionPreference.valueOf(System.getProperty("byx.qa.motion", "FULL")));
            ShellRouter router = new ShellRouter(new Navigator(), (t, k) -> ShellRouter.Decision.ALLOW, id -> { });
            ByxShell shell = new ByxShell(router, motion, new LegacyHost());
            Stage stage = new Stage();
            Scene scene = new Scene(shell, 1440, 900);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            stage.show();
            router.request("t-home");
            if (assistant) {
                shell.installAssistant(panel.shell.assistant.AssistantService.unavailable(), () -> { });
            }
            UserMenu menu = new UserMenu(shell.overlay(), shell.topBar().avatar(), router);
            menu.setIdentity(new UserMenu.Identity("qa-user", "qa@example.invalid", "Trader"));
            menu.setItems(List.of(UserMenu.Item.route("Profile", "profile", null, "t-profile")));
            MascotAvatar m = shell.topBar().mascot();
            m.bindMenuOpen(menu.openProperty());
            shell.topBar().setUser("qa-user");
            m.windowActiveForTest(!Boolean.getBoolean("byx.qa.inactive"));
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            List<Double> deltas = new ArrayList<>();
            long[] st = {0, 0, 0, 0}; // lastNow, cpu0, t0, clicksDone
            var tm = ManagementFactory.getThreadMXBean();
            java.util.Map<Long, Long> cpu0 = new java.util.HashMap<>();
            int nodes0 = count(shell);
            int art0 = count(m.art());
            System.out.printf("START nodes=%d art=%d filters=%d timer=%b%n", nodes0, art0, m.sceneFilterCount(), m.timerRunning());
            AnimationTimer probe = new AnimationTimer() {
                @Override
                public void handle(long now) {
                    if (st[0] != 0) {
                        deltas.add((now - st[0]) / 1e6);
                    }
                    st[0] = now;
                }
            };
            probe.start();
            st[1] = os.getProcessCpuTime();
            st[2] = System.nanoTime();
            javafx.animation.Timeline driver = new javafx.animation.Timeline();
            driver.getKeyFrames().add(new javafx.animation.KeyFrame(javafx.util.Duration.millis(gap), e -> {
                if (st[3] == 0) { // the first tick ends the warm-up: CPU/pacing are measured from here
                    st[1] = os.getProcessCpuTime();
                    st[2] = System.nanoTime();
                    deltas.clear();
                    for (long id : tm.getAllThreadIds()) {
                        cpu0.put(id, tm.getThreadCpuTime(id));
                    }
                }
                long t0 = System.nanoTime();
                if (assistant) {
                    var a = shell.assistant();
                    if (st[3] % 2 == 0) {
                        a.open(shell.topBar().mascot());
                    } else {
                        a.close();
                    }
                } else {
                    shell.topBar().avatar().fire(); // the real click path: ACTION -> mascot reaction + the existing menu toggle
                }
                double cost = (System.nanoTime() - t0) / 1e6;
                if (cost > 40) {
                    System.out.printf("SLOW click #%d took %.1f ms%n", st[3], cost);
                }
                st[3]++;
                if (st[3] >= clicks) {
                    driver.stop();
                    // let everything settle, then report
                    javafx.animation.PauseTransition settle = new javafx.animation.PauseTransition(javafx.util.Duration.millis(2500));
                    settle.setOnFinished(x -> {
                        probe.stop();
                        double wall = (System.nanoTime() - st[2]) / 1e9;
                        double cpu = (os.getProcessCpuTime() - st[1]) / 1e9 / wall * 100;
                        List<Double> d = new ArrayList<>(deltas);
                        d.sort(Double::compare);
                        double p50 = d.get(d.size() / 2);
                        double p95 = d.get((int) (d.size() * 0.95));
                        long slow = d.stream().filter(v -> v > 40).count();
                        System.out.printf("PACING clicks=%d pulses=%d p50=%.1f p95=%.1f max=%.1f slow(>40ms)=%d cpu=%.0f%%%n", clicks, d.size(), p50, p95,
                                d.get(d.size() - 1), slow, cpu);
                        List<String> top = new ArrayList<>();
                        for (long id : tm.getAllThreadIds()) {
                            long dlt = tm.getThreadCpuTime(id) - cpu0.getOrDefault(id, 0L);
                            if (dlt > 100_000_000L) {
                                top.add(String.format("%s=%.0f%%", tm.getThreadInfo(id).getThreadName(), dlt / 1e9 / wall * 100));
                            }
                        }
                        System.out.println("THREADS " + top);
                        System.out.printf("ENGINE smooth=%b animating=%b ptr=%b%n", m.engine().smooth(), m.engine().animating(), m.engine().hasPointer());
                        System.out.printf("END nodes=%d art=%d filters=%d timer=%b menuOpen=%b%n", count(shell), count(m.art()), m.sceneFilterCount(),
                                m.timerRunning(), menu.isOpen());
                        if (assistant) {
                            System.out.printf("ASSISTANT state=%s popoverChildren=%d%n", shell.assistant().state(),
                                    shell.overlay().layer(panel.design.OverlayLayer.POPOVER).getChildren().size());
                        }
                        shell.dispose();
                        stage.close();
                        done.countDown();
                    });
                    settle.play();
                }
            }));
            driver.setCycleCount(javafx.animation.Animation.INDEFINITE);
            driver.play();
        });
        done.await();
        Platform.exit();
    }
}
