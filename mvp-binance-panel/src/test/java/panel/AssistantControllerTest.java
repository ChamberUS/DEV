package panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.BooleanSupplier;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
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
import panel.shell.assistant.AssistantController;
import panel.shell.assistant.AssistantController.State;
import panel.shell.assistant.AssistantPanel;
import panel.shell.assistant.AssistantService;

/** The single assistant panel: honest "in preparation" state, one instance, Esc, rapid toggles, mascot never left hidden. */
class AssistantControllerTest {
    private static final class Fixture {
        final MotionService motion = new MotionService();
        final ShellRouter router;
        final ByxShell shell;
        final Stage stage = new Stage();
        final java.util.List<String> routes = new java.util.ArrayList<>();

        Fixture(MotionPreference p) {
            motion.preference.set(p);
            router = new ShellRouter(new Navigator(), (t, k) -> ShellRouter.Decision.ALLOW, routes::add);
            shell = new ByxShell(router, motion, new LegacyHost());
            Scene scene = new Scene(shell, 1440, 900);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            stage.show();
            router.request("t-home");
            shell.installAssistant(AssistantService.unavailable(), () -> routes.add("HELP-CENTER"));
            shell.applyCss();
            shell.layout();
        }

        long panels() {
            return countPanels(shell);
        }

        void close() {
            shell.dispose();
            stage.close();
        }
    }

    private static long countPanels(Node n) {
        long c = n instanceof AssistantPanel ? 1 : 0;
        if (n instanceof Parent p) {
            for (Node k : p.getChildrenUnmodifiable()) {
                c += countPanels(k);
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
    void opensWithTheMascotTravellingInAndBackAndNeverLeavesItHidden() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL);
            f[0].shell.assistant().open(f[0].shell.topBar().mascot());
            assertEquals(State.OPENING, f[0].shell.assistant().state());
            assertEquals(0, f[0].shell.topBar().mascot().art().getOpacity(), "the origin art leaves the header while the mascot travels");
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.OPEN, 3_000);
        FxSupport.fx(() -> {
            assertEquals(1, f[0].panels());
            assertTrue(f[0].shell.assistant().panel().getOpacity() > 0.99);
            assertEquals(0, f[0].shell.topBar().mascot().art().getOpacity(), "it now lives in the chat header");
            assertTrue(f[0].shell.assistant().panel().mascotSlot().getChildren().size() == 1);
            assertTrue(f[0].shell.getChildren().size() > 0);
            // no flier left in the popover layer
            assertEquals(0, f[0].shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size());
            f[0].shell.assistant().close();
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.CLOSED, 3_000);
        FxSupport.fx(() -> {
            assertEquals(0, f[0].panels());
            assertEquals(1, f[0].shell.topBar().mascot().art().getOpacity(), "back in the header, visible");
            assertEquals(0, f[0].shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size());
            f[0].close();
            return null;
        });
    }

    @Test
    void thereIsNeverMoreThanOnePanelAndRapidTogglesEndInTheLastRequestedState() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL);
            var a = f[0].shell.assistant();
            var m = f[0].shell.topBar().mascot();
            for (int i = 0; i < 6; i++) {
                a.open(m);
                assertTrue(f[0].panels() <= 1);
                a.close();
                a.open(m);
            }
            assertTrue(f[0].panels() <= 1);
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.OPEN, 4_000);
        FxSupport.fx(() -> {
            assertEquals(1, f[0].panels(), "last request was open: exactly one panel");
            f[0].shell.assistant().close();
            f[0].shell.assistant().open(f[0].shell.topBar().mascot());
            f[0].shell.assistant().close(); // last request: closed
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.CLOSED, 4_000);
        FxSupport.fx(() -> {
            assertEquals(0, f[0].panels());
            assertEquals(1, f[0].shell.topBar().mascot().art().getOpacity());
            f[0].close();
            return null;
        });
    }

    @Test
    void escapeClosesAndTheInputIsDisabledSoNothingCanBeSentOrEchoed() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.OFF);
            f[0].shell.assistant().open(null);
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.OPEN, 2_000);
        FxSupport.fx(() -> {
            AssistantPanel p = f[0].shell.assistant().panel();
            assertTrue(p.input().isDisable() && p.sendButton().isDisable(), "no backend: cannot type or send");
            assertFalse(p.canSend());
            p.input().setText("hello");
            p.sendButton().fire();
            p.input().fireEvent(new javafx.event.ActionEvent());
            Node intro = p.lookup("#assistant-intro");
            assertEquals(1, p.lookupAll(".byx-assistant-bubble").size(), "no echoed or simulated message was added");
            assertTrue(((javafx.scene.control.Label) p.lookup("#assistant-status")).getText().equals("IN PREPARATION"));
            assertTrue(((javafx.scene.control.Label) p.lookup("#assistant-notice")).getText().contains("isn’t connected to an AI service"));
            assertTrue(((javafx.scene.control.Label) intro).getText().startsWith("Hi! I’m the BYX assistant."));
            Event.fireEvent(p, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false));
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.CLOSED, 2_000);
        FxSupport.fx(() -> {
            assertEquals(0, f[0].panels());
            f[0].close();
            return null;
        });
    }

    @Test
    void reducedAndOffOpenWithoutAFlightAndHelpCenterStaysReachable() throws Exception {
        for (MotionPreference m : new MotionPreference[] {MotionPreference.REDUCED, MotionPreference.OFF}) {
            Fixture[] f = new Fixture[1];
            FxSupport.fx(() -> {
                f[0] = new Fixture(m);
                f[0].shell.assistant().open(null);
                assertEquals(0, f[0].shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size(), m + ": no flying copy");
                return null;
            });
            await(() -> f[0].shell.assistant().state() == State.OPEN, 2_000);
            FxSupport.fx(() -> {
                ((javafx.scene.control.Button) f[0].shell.assistant().panel().lookup("#assistant-help-center")).fire();
                return null;
            });
            await(() -> f[0].shell.assistant().state() == State.CLOSED, 2_000);
            FxSupport.fx(() -> {
                assertTrue(f[0].routes.contains("HELP-CENTER"), "the help center opens from inside the panel");
                assertEquals(1, f[0].shell.topBar().mascot().art().getOpacity());
                f[0].close();
                return null;
            });
        }
    }

    @Test
    void disposingMidTransitionLeavesNothingBehindAndTheMascotVisible() throws Exception {
        Object[] r = FxSupport.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL);
            var m = f.shell.topBar().mascot();
            f.shell.assistant().open(m);
            f.shell.dispose();
            Object[] out = {f.panels(), m.art().getOpacity(), f.shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size()};
            f.stage.close();
            return out;
        });
        assertEquals(0L, r[0]);
        assertEquals(1.0, (double) r[1], 1e-9);
        assertEquals(0, r[2]);
    }
}
