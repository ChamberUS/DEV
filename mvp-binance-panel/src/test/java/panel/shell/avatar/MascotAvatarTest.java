package panel.shell.avatar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javafx.event.Event;
import javafx.scene.AccessibleRole;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.stage.Stage;
import org.junit.jupiter.api.Test;
import panel.FxBridge;
import panel.design.ByxTheme;
import panel.motion.MotionPreference;
import panel.motion.MotionService;

/** The avatar inside a real JavaFX scene: tracking, confinement, lifecycle, accessibility and operations. */
class MascotAvatarTest {
    private static final class Fixture {
        final MotionService motion = new MotionService();
        final AtomicLong clock = new AtomicLong(10_000);
        final Button button = new Button();
        final HBox root = new HBox(button);
        final Stage stage = new Stage();
        final Scene scene = new Scene(root, 600, 400);
        final MascotAvatar avatar;

        Fixture(MotionPreference pref, boolean timer) {
            motion.preference.set(pref);
            button.getStyleClass().add("byx-avatar");
            button.setMinSize(36, 36);
            button.setPrefSize(36, 36);
            button.setMaxSize(36, 36);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            avatar = new MascotAvatar(button, motion, clock::get, timer);
            stage.show();
            root.applyCss();
            root.layout();
            avatar.windowActiveForTest(true);
        }

        void moveTo(double x, double y) {
            Event.fireEvent(root, new MouseEvent(MouseEvent.MOUSE_MOVED, x, y, x, y, MouseButton.NONE, 0, false, false, false, false, false, false,
                    false, false, false, false, null));
        }

        void frames(long ms) {
            for (long t = 0; t <= ms; t += 16) {
                clock.addAndGet(16);
                avatar.frame(clock.get());
            }
        }

        void close() {
            avatar.dispose();
            stage.close();
        }
    }

    @Test
    void noAlertAtStartUpAndAClickShowsOneSingleTextThatNeverExceedsThreeMarks() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            f.frames(3_000); // a focused, visible window for three seconds: nothing may appear by itself
            String atStart = f.avatar.alertTextShown();
            int nodes0 = FxCount.count(f.avatar.art());
            f.button.fire();
            f.frames(100);
            String one = f.avatar.alertTextShown();
            f.frames(200);
            String two = f.avatar.alertTextShown();
            f.frames(200);
            String three = f.avatar.alertTextShown();
            f.frames(900);
            String held = f.avatar.alertTextShown();
            f.frames(1_100);
            String gone = f.avatar.alertTextShown();
            int nodes1 = FxCount.count(f.avatar.art());
            int worst = 0;
            for (int i = 0; i < 200; i++) { // a click storm: the same single node is restarted, never multiplied
                f.button.fire();
                f.frames(16);
                worst = Math.max(worst, f.avatar.alertTextShown().length());
            }
            f.frames(2_300);
            Object[] out = {atStart, one, two, three, held, gone, nodes0, nodes1, worst, FxCount.count(f.avatar.art()), f.avatar.alertTextShown()};
            f.close();
            return out;
        });
        assertEquals("", r[0], "nothing at start-up");
        assertEquals("!", r[1]);
        assertEquals("!!", r[2]);
        assertEquals("!!!", r[3]);
        assertEquals("!!!", r[4]);
        assertEquals("", r[5], "removed after 2 s");
        assertEquals((int) r[6], (int) r[7], "the alert is one pre-existing node: no node is created per click");
        assertTrue((int) r[8] <= 3, "never more than three marks: " + r[8]);
        assertEquals((int) r[6], (int) r[9], "no accumulation after a click storm");
        assertEquals("", r[10]);
    }

    @Test
    void eachVariantHasItsIdentityColourAndOnlyItsOwnAccessoryAndStateNeverRecolours() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            MotionService motion = new MotionService();
            motion.preference.set(MotionPreference.OFF); // identity must be fully visible without any animation
            Fixture nav = new Fixture(MotionPreference.OFF, false);
            MascotAvatar assistant = MascotAvatar.standalone(AvatarMotion.Variant.ASSISTANT, 44, motion);
            MascotAvatar bot = MascotAvatar.standalone(AvatarMotion.Variant.BOT, 160, motion);
            javafx.scene.layout.HBox row = new javafx.scene.layout.HBox(assistant.view(), bot.view());
            nav.root.getChildren().add(row);
            nav.root.applyCss();
            nav.root.layout();
            Object[] out = new Object[12];
            out[0] = nav.avatar.identityColor();
            out[1] = assistant.identityColor();
            out[2] = bot.identityColor();
            out[3] = FxCount.count(nav.avatar.art());
            out[4] = FxCount.count(assistant.art());
            out[5] = FxCount.count(bot.art());
            // the states never recolour the identity
            for (MascotAvatar.PresenceState st : MascotAvatar.PresenceState.values()) {
                bot.setPresence(st);
                if (!bot.identityColor().equals(MascotAvatar.IDENTITY.get(AvatarMotion.Variant.BOT))) {
                    out[6] = "recoloured by " + st;
                }
            }
            // accessories never change the art box (the centre the transitions use) nor the hit target
            out[7] = assistant.artBoundsInScene().getWidth();
            out[8] = bot.artBoundsInScene().getWidth();
            out[9] = assistant.art().isMouseTransparent();
            out[11] = new double[] {assistant.view().getBoundsInParent().getWidth(), bot.view().getBoundsInParent().getWidth()};
            assistant.dispose();
            bot.dispose();
            nav.close();
            return out;
        });
        assertEquals(javafx.scene.paint.Color.web("#384560"), r[0]);
        assertEquals(javafx.scene.paint.Color.web("#7C96FF"), r[1]);
        assertEquals(javafx.scene.paint.Color.web("#E9B44C"), r[2]);
        int navNodes = (int) r[3];
        assertEquals(navNodes + 3, (int) r[4], "assistant adds exactly the + badge (disc + 2 bars)");
        assertEquals(navNodes + 1, (int) r[5], "bot adds exactly one dot");
        assertEquals(null, r[6], "operational state never recolours the mascot: " + r[6]);
        assertEquals(44.0, (double) r[7], 0.01, "art box = size: accessories do not enlarge it");
        assertEquals(160.0, (double) r[8], 0.01);
        assertEquals(true, r[9]);
        double[] hosts = (double[]) r[11];
        assertEquals(44.0, hosts[0], 0.5, "the host (hit target) is not enlarged by the badge");
        assertEquals(160.0, hosts[1], 0.5);
    }

    @Test
    void theArtworkReplacesTheInitialsInTheSameButton() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            f.avatar.setUserName("GW User");
            Object[] out = {f.button.getText(), f.button.getGraphic() == f.avatar.art(), f.button.getAccessibleText(), f.button.getAccessibleRole(),
                    f.button.isFocusTraversable(), f.avatar.art().isMouseTransparent(), f.button.getWidth(), f.button.getHeight()};
            f.close();
            return out;
        });
        assertEquals("", r[0], "no initials");
        assertEquals(true, r[1]);
        assertEquals("Account menu, GW User", r[2]);
        assertEquals(AccessibleRole.MENU_BUTTON, r[3]);
        assertEquals(true, r[4], "reachable by keyboard");
        assertEquals(true, r[5], "the art never steals pointer events from the button");
        assertEquals(36.0, (double) r[6], 0.5);
        assertEquals(36.0, (double) r[7], 0.5);
    }

    @Test
    void eyesFollowTheSceneCursorWithinTheClampAndIgnoreOutsideEvents() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            f.moveTo(580, 380); // bottom-right of the scene, far from the avatar (top-left)
            f.frames(1_500);
            var right = f.avatar.pose();
            f.moveTo(-50, 100); // outside the scene: ignored, pointer cleared
            boolean has = f.avatar.engine().hasPointer();
            f.moveTo(580, 380);
            f.frames(500);
            Event.fireEvent(f.root, new MouseEvent(f.root, f.root, MouseEvent.MOUSE_EXITED_TARGET, 1, 1, 1, 1, MouseButton.NONE, 0, false, false, false,
                    false, false, false, false, false, false, false, null));
            boolean afterExit = f.avatar.engine().hasPointer();
            f.close();
            return new Object[] {right.eyeX(), right.eyeY(), has, afterExit};
        });
        double tx = MascotTokens.shared().clampX();
        double ty = MascotTokens.shared().clampY();
        assertTrue((double) r[0] > 0.6 * tx && (double) r[0] <= tx + 1e-6, "looks right: " + r[0]);
        assertTrue((double) r[1] > 0 && (double) r[1] <= ty + 1e-6, "looks down: " + r[1]);
        assertEquals(false, r[2], "an event outside the Scene is not tracked");
        assertEquals(false, r[3], "leaving the window returns the eyes to idle");
    }

    @Test
    void reducedAndOffNeverTrackAndAreStillFunctional() throws Exception {
        for (MotionPreference p : new MotionPreference[] {MotionPreference.REDUCED, MotionPreference.OFF}) {
            Object[] r = FxBridge.fx(() -> {
                Fixture f = new Fixture(p, false);
                f.moveTo(580, 380);
                f.frames(1_000);
                Object[] out = {f.avatar.pose().eyeX(), f.avatar.engine().hasPointer(), f.button.getGraphic() != null, f.button.isDisabled()};
                f.close();
                return out;
            });
            assertEquals(0.0, (double) r[0], 1e-9, p + " ignores the cursor");
            assertEquals(false, r[1]);
            assertEquals(true, r[2], "artwork still present");
            assertEquals(false, r[3], "still an enabled, focusable control");
        }
    }

    @Test
    void motionPreferenceChangesApplyLive() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            f.moveTo(580, 380);
            f.frames(800);
            double before = f.avatar.pose().eyeX();
            f.motion.preference.set(MotionPreference.OFF);
            f.frames(32);
            Object[] out = {before, f.avatar.pose().eyeX(), f.avatar.engine().mode()};
            f.close();
            return out;
        });
        assertTrue((double) r[0] > 1);
        assertEquals(0.0, (double) r[1], 1e-9);
        assertEquals(AvatarMotion.Mode.OFF, r[2]);
    }

    @Test
    void theClickReactionIsAdditionalToTheMenuActionAndNeverDelaysIt() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            AtomicInteger menu = new AtomicInteger();
            f.button.setOnAction(e -> menu.incrementAndGet()); // the existing UserMenu handler lives here
            f.button.fire();
            int opened = menu.get(); // synchronous: before any frame ran
            f.clock.addAndGet(100);
            f.avatar.frame(f.clock.get());
            boolean reacting = f.avatar.pose().reacting();
            f.frames(600);
            boolean done = !f.avatar.pose().reacting();
            Node parent = f.button.getParent();
            f.close();
            return new Object[] {opened, reacting, done, parent == f.root};
        });
        assertEquals(1, r[0], "menu action ran immediately, in the same event");
        assertEquals(true, r[1]);
        assertEquals(true, r[2]);
        assertEquals(true, r[3]);
    }

    @Test
    void headerNodeIsNeverReparentedAndKeepsItsBoundsWhileTheMenuIsOpenAndOnReaction() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            javafx.beans.property.SimpleBooleanProperty menuOpen = new javafx.beans.property.SimpleBooleanProperty();
            f.avatar.bindMenuOpen(menuOpen);
            var before = f.button.localToScene(f.button.getLayoutBounds());
            Node graphic = f.button.getGraphic();
            menuOpen.set(true);
            f.button.fire();
            f.frames(1_000);
            var during = f.button.localToScene(f.button.getLayoutBounds());
            boolean looks = f.avatar.pose().popScale() > 1.2; // popped out of the circle while the menu is open
            menuOpen.set(false);
            f.frames(1_000);
            var after = f.button.localToScene(f.button.getLayoutBounds());
            Object[] out = {before.equals(during), before.equals(after), f.button.getParent() == f.root, f.button.getGraphic() == graphic, looks};
            f.close();
            return out;
        });
        for (Object o : r) {
            assertEquals(true, o);
        }
    }

    /** The body is centred in its host before a click, popped with the menu open, and again after closing (no off-centre drift). */
    @Test
    void theBodyStaysGeometricallyCentredThroughPopAndClose() throws Exception {
        double[] d = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            javafx.beans.property.SimpleBooleanProperty menu = new javafx.beans.property.SimpleBooleanProperty();
            f.avatar.bindMenuOpen(menu);
            javafx.scene.shape.SVGPath body = (javafx.scene.shape.SVGPath) f.avatar.art().lookup(".byx-mascot-body");
            var host = f.button.localToScene(f.button.getLayoutBounds());
            double hx = host.getMinX() + host.getWidth() / 2;
            double hy = host.getMinY() + host.getHeight() / 2;
            f.frames(500);
            var b0 = body.localToScene(body.getBoundsInLocal());
            double d0 = Math.hypot(b0.getMinX() + b0.getWidth() / 2 - hx, b0.getMinY() + b0.getHeight() / 2 - hy);
            f.avatar.engine().react(f.clock.get());
            menu.set(true);
            f.frames(1_500);
            var b1 = body.localToScene(body.getBoundsInLocal());
            double d1 = Math.hypot(b1.getMinX() + b1.getWidth() / 2 - hx, b1.getMinY() + b1.getHeight() / 2 - hy);
            double grown = b1.getWidth() / b0.getWidth();
            menu.set(false);
            f.frames(2_500);
            var b2 = body.localToScene(body.getBoundsInLocal());
            double d2 = Math.hypot(b2.getMinX() + b2.getWidth() / 2 - hx, b2.getMinY() + b2.getHeight() / 2 - hy);
            f.close();
            return new double[] {d0, d1, d2, grown};
        });
        assertTrue(d[0] < 0.6, "centred at rest: " + d[0]);
        assertTrue(d[1] < 0.6, "still centred while popped: " + d[1]);
        assertTrue(d[2] < 0.6, "centred again after closing: " + d[2]);
        assertTrue(d[3] > 1.3, "and it really grew: " + d[3]);
    }

    @Test
    void operationsDriveTheLookAndTheAccessibleNameAndNothingElseDoes() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            f.avatar.setUserName("Ana");
            f.frames(2_000);
            var idle = f.avatar.presentation();
            var tok = f.avatar.operations().begin("benefits.refresh");
            f.frames(200);
            var early = f.avatar.presentation();
            f.frames(300);
            var loading = f.avatar.presentation();
            String label = f.button.getAccessibleText();
            double rings = f.avatar.pose().ringsMix();
            f.avatar.operations().end(tok, false, "BOOM");
            f.frames(100);
            var err = f.avatar.presentation();
            String errLabel = f.button.getAccessibleText();
            f.frames(4_300);
            var back = f.avatar.presentation();
            f.close();
            return new Object[] {idle, early, loading, label, rings, err, errLabel, back};
        });
        assertEquals(OperationRegistry.Presentation.NONE, r[0], "no fake loading");
        assertEquals(OperationRegistry.Presentation.NONE, r[1], "operations shorter than 300 ms stay silent");
        assertEquals(OperationRegistry.Presentation.LOADING, r[2]);
        assertEquals("Account menu, Ana, loading", r[3]);
        assertTrue((double) r[4] > 0.3, "rings are entering (320 ms ramp): " + r[4]);
        assertEquals(OperationRegistry.Presentation.ERROR, r[5]);
        assertEquals("Account menu, Ana, an operation did not finish", r[6]);
        assertEquals(OperationRegistry.Presentation.NONE, r[7]);
    }

    @Test
    void repeatedSceneAttachDetachAndDisposeNeverAccumulateListeners() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            int attached = f.avatar.sceneFilterCount();
            for (int i = 0; i < 50; i++) {
                f.root.getChildren().remove(f.button);
                int detached = f.avatar.sceneFilterCount();
                if (detached != 0) {
                    return new Object[] {"detached=" + detached};
                }
                f.root.getChildren().add(f.button);
                if (f.avatar.sceneFilterCount() != attached) {
                    return new Object[] {"reattached=" + f.avatar.sceneFilterCount()};
                }
            }
            f.close();
            return new Object[] {attached, f.avatar.sceneFilterCount(), f.avatar.disposed(), f.button.getGraphic(), f.avatar.timerRunning()};
        });
        assertEquals(3, r[0]);
        assertEquals(0, r[1], "dispose removed every scene filter");
        assertEquals(true, r[2]);
        assertNull(r[3], "graphic detached");
        assertEquals(false, r[4]);
    }

    @Test
    void disposeInvalidatesPendingOperationsAndIsIdempotent() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, false);
            var tok = f.avatar.operations().begin("auth.logout");
            f.avatar.dispose();
            f.avatar.dispose();
            f.avatar.operations().end(tok, false, "LATE");
            int pending = f.avatar.registry().pending();
            f.frames(100); // frames after dispose are inert
            f.stage.close();
            return new Object[] {pending, f.avatar.registry().presentation()};
        });
        assertEquals(0, r[0]);
        assertEquals(OperationRegistry.Presentation.NONE, r[1]);
    }

    @Test
    void theSingleTimerRunsOnlyWhileActiveAndSomethingNeedsFrames() throws Exception {
        Object[] r = FxBridge.fx(() -> {
            Fixture f = new Fixture(MotionPreference.FULL, true);
            boolean fullActive = f.avatar.timerRunning();
            f.avatar.windowActiveForTest(false); // unfocused or minimised
            boolean inactive = f.avatar.timerRunning();
            f.avatar.windowActiveForTest(true);
            boolean resumed = f.avatar.timerRunning();
            f.motion.preference.set(MotionPreference.OFF);
            f.avatar.windowActiveForTest(true);
            f.clock.addAndGet(10_000);
            f.avatar.frame(f.clock.get());
            f.avatar.windowActiveForTest(true);
            // OFF with nothing pending: nothing needs frames any more
            boolean offIdle = f.avatar.timerRunning();
            var tok = f.avatar.operations().begin("x");
            boolean withOp = f.avatar.timerRunning();
            f.avatar.operations().end(tok, true, null);
            f.close();
            return new Object[] {fullActive, inactive, resumed, offIdle, withOp, f.avatar.timerRunning()};
        });
        assertEquals(true, r[0], "FULL + active window runs");
        assertEquals(false, r[1], "no timer while the window is unfocused/minimised");
        assertEquals(true, r[2], "resumes");
        assertEquals(true, r[4], "a real pending operation wakes the timer even in OFF (for its delay/hold)");
        assertEquals(false, r[5], "disposed: stopped");
    }
}
