package panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.BooleanSupplier;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import org.junit.jupiter.api.Test;
import panel.design.ByxTheme;
import panel.design.OverlayLayer;
import panel.motion.MotionPreference;
import panel.motion.MotionService;
import panel.nav.Navigator;
import panel.shell.ByxShell;
import panel.shell.LegacyHost;
import panel.shell.ShellRouter;
import panel.shell.UserMenu;
import panel.shell.assistant.AssistantController.State;
import panel.shell.assistant.AssistantService;
import panel.shell.avatar.MascotAvatar;

/** Rapid interaction against the real shell must not accumulate nodes, listeners, timers, panels or fliers (the reported freeze). */
class MascotStabilityTest {
    private static int count(Node n) {
        int c = 1;
        if (n instanceof Parent p) {
            for (Node k : p.getChildrenUnmodifiable()) {
                c += count(k);
            }
        }
        return c;
    }

    private static void await(BooleanSupplier cond, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (FxSupport.fx(() -> cond.getAsBoolean())) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("timed out");
    }

    @Test
    void oneHundredAndFiftyRapidClicksAndSixtyAssistantToggleBurstsLeaveNothingBehind() throws Exception {
        Object[] ctx = new Object[3];
        int[] before = new int[4];
        FxSupport.fx(() -> {
            MotionService motion = new MotionService();
            motion.preference.set(MotionPreference.FULL);
            ShellRouter router = new ShellRouter(new Navigator(), (t, k) -> ShellRouter.Decision.ALLOW, id -> { });
            ByxShell shell = new ByxShell(router, motion, new LegacyHost());
            Stage stage = new Stage();
            Scene scene = new Scene(shell, 1440, 900);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            stage.show();
            router.request("t-home");
            UserMenu menu = new UserMenu(shell.overlay(), shell.topBar().avatar(), router);
            menu.setIdentity(new UserMenu.Identity("qa-user", "qa@example.invalid", "Trader"));
            menu.setItems(List.of(UserMenu.Item.route("Profile", "profile", null, "t-profile")));
            shell.topBar().mascot().bindMenuOpen(menu.openProperty());
            shell.installAssistant(AssistantService.unavailable(), () -> { });
            shell.applyCss();
            shell.layout();
            ctx[0] = shell;
            ctx[1] = stage;
            ctx[2] = menu;
            if (menu.isOpen()) {
                menu.close();
            }
            before[0] = count(shell.topBar().mascot().art());
            before[1] = shell.topBar().mascot().sceneFilterCount();
            before[2] = shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size();
            before[3] = 0;
            return null;
        });
        ByxShell shell = (ByxShell) ctx[0];
        UserMenu menu = (UserMenu) ctx[2];
        try {
            for (int i = 0; i < 150; i++) { // a click every iteration, with no pause: the real click path (reaction + existing menu toggle)
                FxSupport.fx(() -> {
                    shell.topBar().avatar().fire();
                    MascotAvatar m = shell.topBar().mascot();
                    assertTrue(m.alertTextShown().length() <= 3);
                    return null;
                });
            }
            FxSupport.fx(() -> {
                if (menu.isOpen()) {
                    menu.close();
                }
                return null;
            });
            for (int i = 0; i < 60; i++) {
                FxSupport.fx(() -> {
                    var a = shell.assistant();
                    a.open(shell.topBar().mascot());
                    a.close();
                    a.open(shell.topBar().mascot());
                    a.close();
                    a.open(null);
                    return null;
                });
                Thread.sleep(5);
            }
            await(() -> shell.assistant().state() == State.OPEN || shell.assistant().state() == State.CLOSED, 4_000);
            FxSupport.fx(() -> {
                shell.assistant().close();
                return null;
            });
            await(() -> shell.assistant().state() == State.CLOSED, 4_000);
            Thread.sleep(2_600); // let every alert/animation end by itself
            FxSupport.fx(() -> {
                MascotAvatar m = shell.topBar().mascot();
                assertEquals(before[0], count(m.art()), "no nodes accumulated in the mascot");
                assertEquals(before[1], m.sceneFilterCount(), "no scene filters accumulated");
                assertEquals(before[2], shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size(), "popover layer back to its starting content");
                assertEquals("", m.alertTextShown(), "the alert ended on its own");
                assertEquals(1.0, m.art().getOpacity(), "mascot visible");
                assertEquals(0, shell.assistant().panel().getParent() == null ? 0 : 1, "no panel left in the layout");
                assertEquals(null, shell.assistant().flierCenterInScene());
                assertFalse(menu.isOpen());
                return null;
            });
        } finally {
            FxSupport.fx(() -> {
                shell.dispose();
                ((Stage) ctx[1]).close();
                return null;
            });
        }
    }
}
