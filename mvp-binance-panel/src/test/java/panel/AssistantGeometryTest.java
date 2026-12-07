package panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import javafx.animation.AnimationTimer;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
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
import panel.shell.assistant.AssistantController.State;
import panel.shell.assistant.AssistantService;
import panel.shell.avatar.AvatarMotion;
import panel.shell.avatar.MascotAvatar;

/** Geometry of the mascot's trip into and out of the assistant: exact landing, no overshoot, no accumulation, valid after resizes and vanished origins. */
class AssistantGeometryTest {
    private static final class Fixture {
        final MotionService motion = new MotionService();
        final ShellRouter router;
        final ByxShell shell;
        final Stage stage = new Stage();
        final StackPane botHost = new StackPane();
        final MascotAvatar botLike = MascotAvatar.standalone(AvatarMotion.Variant.BOT, 160, motion);

        Fixture(MotionPreference p, double w, double h) {
            motion.preference.set(p);
            router = new ShellRouter(new Navigator(), (t, k) -> ShellRouter.Decision.ALLOW, id -> { });
            shell = new ByxShell(router, motion, new LegacyHost());
            Scene scene = new Scene(shell, w, h);
            ByxTheme.apply(scene);
            stage.setScene(scene);
            stage.show();
            router.request("t-home");
            shell.installAssistant(AssistantService.unavailable(), () -> { });
            botHost.getChildren().add(botLike.view());
            botHost.setMaxSize(160, 160);
            botHost.relocate(180, 300); // somewhere in the page area, far from the header
            shell.overlay().layer(OverlayLayer.TOASTS).getChildren().add(botHost);
            shell.applyCss();
            shell.layout();
        }

        Point2D headerRest() {
            return center(shell.assistant().headerMascot().artBoundsInScene());
        }

        void close() {
            botLike.dispose();
            shell.dispose();
            stage.close();
        }
    }

    private static Point2D center(Bounds b) {
        return new Point2D(b.getMinX() + b.getWidth() / 2, b.getMinY() + b.getHeight() / 2);
    }

    private static void await(BooleanSupplier cond, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (FxSupport.fx(() -> cond.getAsBoolean())) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("timed out");
    }

    /** Collects the flier's centre on every pulse until stopped. */
    private static final class Sampler extends AnimationTimer {
        final List<Point2D> samples = new ArrayList<>();
        final Fixture f;

        Sampler(Fixture f) {
            this.f = f;
        }

        @Override
        public void handle(long now) {
            Point2D c = f.shell.assistant().flierCenterInScene();
            if (c != null) {
                samples.add(c);
            }
        }
    }

    /** Asserts the samples stay on segment A->B, advance monotonically and never leave it. */
    private static void assertOnSegment(List<Point2D> samples, Point2D a, Point2D b, String what) {
        assertTrue(samples.size() >= 5, what + ": enough samples were taken: " + samples.size());
        Point2D ab = b.subtract(a);
        double len2 = ab.dotProduct(ab);
        double prev = -1e-3;
        for (Point2D s : samples) {
            double t = s.subtract(a).dotProduct(ab) / len2;
            Point2D onLine = a.add(ab.multiply(t));
            assertTrue(s.distance(onLine) <= 1.5, what + ": off the A->B line by " + s.distance(onLine) + " at " + s);
            assertTrue(t >= -0.005 && t <= 1.005, what + ": outside the origin..destination interval, t=" + t);
            assertTrue(t >= prev - 0.003, what + ": moved backwards, " + prev + " -> " + t);
            prev = t;
        }
    }

    private void tripFrom(Fixture f, boolean fromBot, String label) throws Exception {
        MascotAvatar origin = fromBot ? f.botLike : f.shell.topBar().mascot();
        Sampler[] s = new Sampler[1];
        Point2D[] a = new Point2D[1];
        FxSupport.fx(() -> {
            a[0] = center(origin.artBoundsInScene());
            s[0] = new Sampler(f);
            s[0].start();
            f.shell.assistant().open(origin);
            return null;
        });
        await(() -> f.shell.assistant().state() == State.OPEN, 3_000);
        Point2D[] b = new Point2D[1];
        FxSupport.fx(() -> {
            s[0].stop();
            b[0] = f.headerRest();
            assertOnSegment(s[0].samples, a[0], b[0], label + " open");
            assertTrue(b[0].getX() > 0 && b[0].getX() < f.stage.getScene().getWidth() && b[0].getY() > 0 && b[0].getY() < f.stage.getScene().getHeight(),
                    label + ": resting place inside the window " + b[0]);
            assertEquals(0, f.shell.assistant().panel().getTranslateX(), 1e-9, "panel at rest");
            assertEquals(null, f.shell.assistant().flierCenterInScene(), "no flier after landing");
            assertEquals(1.0, f.shell.assistant().headerMascot().art().getOpacity(), "header mascot shown");
            s[0] = new Sampler(f);
            s[0].start();
            f.shell.assistant().close();
            return null;
        });
        await(() -> f.shell.assistant().state() == State.CLOSED, 3_000);
        FxSupport.fx(() -> {
            s[0].stop();
            Point2D end = center(origin.artBoundsInScene());
            assertEquals(a[0].getX(), end.getX(), 0.6, label + ": back where it started (x)");
            assertEquals(a[0].getY(), end.getY(), 0.6, label + ": back where it started (y)");
            assertOnSegment(s[0].samples, b[0], end, label + " close");
            assertEquals(1.0, origin.art().getOpacity(), label + ": origin visible again");
            assertEquals(0, f.shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size());
            return null;
        });
    }

    @Test
    void tenTripsFromTheHeaderLandExactlyWithoutOvershootOrDrift() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL, 1440, 900);
            return null;
        });
        try {
            for (int i = 0; i < 10; i++) {
                tripFrom(f[0], false, "header#" + i);
            }
        } finally {
            FxSupport.fx(() -> {
                f[0].close();
                return null;
            });
        }
    }

    @Test
    void tenTripsFromTheBotPageMascotLandExactlyWithoutOvershootOrDrift() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL, 1440, 900);
            return null;
        });
        try {
            for (int i = 0; i < 10; i++) {
                tripFrom(f[0], true, "bot#" + i);
            }
        } finally {
            FxSupport.fx(() -> {
                f[0].close();
                return null;
            });
        }
    }

    @Test
    void theDestinationIsRecomputedForEveryWindowSize() throws Exception {
        double[][] sizes = {{1280, 800}, {1440, 900}, {1536, 960}, {1920, 1080}, {1100, 700}};
        for (double[] sz : sizes) {
            Fixture[] f = new Fixture[1];
            FxSupport.fx(() -> {
                f[0] = new Fixture(MotionPreference.FULL, sz[0], sz[1]);
                return null;
            });
            try {
                tripFrom(f[0], false, sz[0] + "x" + sz[1] + " header");
                tripFrom(f[0], true, sz[0] + "x" + sz[1] + " bot");
            } finally {
                FxSupport.fx(() -> {
                    f[0].close();
                    return null;
                });
            }
        }
    }

    @Test
    void resizingTheWindowMidFlightStillEndsInsideTheRestingBox() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL, 1536, 960);
            f[0].shell.assistant().open(f[0].botLike);
            return null;
        });
        Thread.sleep(150);
        FxSupport.fx(() -> {
            f[0].stage.setWidth(1100); // restore/resize while the mascot is in the air
            f[0].stage.setHeight(700);
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.OPEN, 3_000);
        FxSupport.fx(() -> {
            f[0].shell.applyCss();
            f[0].shell.layout();
            Point2D rest = f[0].headerRest();
            Bounds art = f[0].shell.assistant().headerMascot().artBoundsInScene();
            Scene sc = f[0].stage.getScene();
            assertTrue(art.getMinX() >= 0 && art.getMaxX() <= sc.getWidth() && art.getMinY() >= 0 && art.getMaxY() <= sc.getHeight(),
                    "the mascot rests inside the window: " + art + " in " + sc.getWidth() + "x" + sc.getHeight());
            assertTrue(rest.getX() > 0);
            assertEquals(null, f[0].shell.assistant().flierCenterInScene());
            f[0].shell.assistant().close();
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.CLOSED, 3_000);
        FxSupport.fx(() -> {
            f[0].close();
            return null;
        });
    }

    @Test
    void anOriginThatDisappearsWhileClosingEndsInAValidStateWithTheMascotVisible() throws Exception {
        Fixture[] f = new Fixture[1];
        FxSupport.fx(() -> {
            f[0] = new Fixture(MotionPreference.FULL, 1440, 900);
            f[0].shell.assistant().open(f[0].botLike);
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.OPEN, 3_000);
        FxSupport.fx(() -> {
            f[0].shell.assistant().close();
            return null;
        });
        Thread.sleep(120);
        FxSupport.fx(() -> {
            f[0].shell.overlay().layer(OverlayLayer.TOASTS).getChildren().remove(f[0].botHost); // the page was left: the destination no longer exists
            return null;
        });
        await(() -> f[0].shell.assistant().state() == State.CLOSED, 3_000);
        FxSupport.fx(() -> {
            assertEquals(null, f[0].shell.assistant().flierCenterInScene());
            assertEquals(0, f[0].shell.overlay().layer(OverlayLayer.POPOVER).getChildren().size());
            assertEquals(1.0, f[0].shell.topBar().mascot().art().getOpacity(), "the header mascot is visible");
            f[0].close();
            return null;
        });
    }

    @Test
    void reducedAndOffOpenAndCloseWithoutAnyFlightAndLeaveEverythingUsable() throws Exception {
        for (MotionPreference mp : new MotionPreference[] {MotionPreference.REDUCED, MotionPreference.OFF}) {
            Fixture[] f = new Fixture[1];
            FxSupport.fx(() -> {
                f[0] = new Fixture(mp, 1440, 900);
                return null;
            });
            try {
                for (int i = 0; i < 5; i++) {
                    FxSupport.fx(() -> {
                        f[0].shell.assistant().open(f[0].botLike);
                        assertEquals(null, f[0].shell.assistant().flierCenterInScene(), mp + ": no flight");
                        return null;
                    });
                    await(() -> f[0].shell.assistant().state() == State.OPEN, 2_000);
                    FxSupport.fx(() -> {
                        assertEquals(1.0, f[0].shell.assistant().panel().getOpacity(), mp.name());
                        assertEquals(0, f[0].shell.assistant().panel().getTranslateX(), 1e-9);
                        f[0].shell.assistant().close();
                        return null;
                    });
                    await(() -> f[0].shell.assistant().state() == State.CLOSED, 2_000);
                    FxSupport.fx(() -> {
                        assertEquals(1.0, f[0].botLike.art().getOpacity(), mp + ": origin visible again");
                        return null;
                    });
                }
            } finally {
                FxSupport.fx(() -> {
                    f[0].close();
                    return null;
                });
            }
        }
    }
}
