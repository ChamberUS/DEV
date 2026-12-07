package panel.shell.assistant;

import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.animation.Timeline;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Point2D;
import javafx.geometry.Pos;
import javafx.scene.layout.Pane;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;
import panel.design.ByxOverlayHost;
import panel.design.OverlayLayer;
import panel.motion.MotionService;
import panel.shell.avatar.AvatarMotion;
import panel.shell.avatar.MascotAvatar;

/**
 * Owns THE single assistant panel of a session and the mascot's trip into it and back (B-assistant). Any entry (the account menu's Help, the
 * Bot page's mascot) calls {@link #open(MascotAvatar)}; a second call while open or opening does nothing, and rapid open/close requests are
 * collapsed into the last desired state once the running transition ends, so there is never a second panel, a half-moved mascot or an
 * invisible one.
 *
 * <p>The trip: the origin mascot's artwork is hidden and ONE reusable ASSISTANT-variant copy flies from the origin to the chat header slot while
 * the panel slides in; then the copy is parked and the panel's own header mascot (same art) is shown. Closing runs it backwards. FULL: ~420 ms;
 * REDUCED: a 100 ms fade, no flight; OFF: instant.
 *
 * <p>Geometry: a single eased progress {@code p} (0..1, EASE_BOTH, monotone: it can never leave [0,1], so the mascot can never overshoot) drives
 * everything. Each pulse the flier's centre is {@code lerp(A, B, p)} where A and B are the LIVE scene-space centres of the real boxes (the origin's
 * art box and the chat header's art box with the panel's own slide removed), converted once into the overlay layer's coordinates. Nothing is
 * accumulated: the flier is placed with layout only, no leftover translate, so a resize/maximise mid-flight is simply the next sample, and the
 * last sample (p = 1) IS the resting position. If an endpoint disappears mid-flight the transition ends at the valid final state at once.
 * Nothing here moves any other component: the panel is an overlay anchored to the right of the content area.
 */
public final class AssistantController {
    public enum State { CLOSED, OPENING, OPEN, CLOSING }

    private static final double FLIER = 44;

    private final ByxOverlayHost overlay;
    private final StackPane layer;
    private final MotionService motion;
    private final AssistantPanel panel;
    private final MascotAvatar headerMascot;
    private final MascotAvatar fallbackOrigin;
    private State state = State.CLOSED;
    private boolean desiredOpen;
    private MascotAvatar origin;
    private MascotAvatar flier; // one reusable copy, parked (out of the scene) between flights
    private Timeline running;
    private final DoubleProperty progress = new SimpleDoubleProperty();
    private Runnable onProgress;
    private boolean disposed;

    /**
     * @param layer          overlay container inside the content area (right-anchored); the controller adds/removes the panel in it
     * @param fallbackOrigin where the mascot returns if the opening origin no longer exists (the header avatar)
     */
    public AssistantController(ByxOverlayHost overlay, StackPane layer, MotionService motion, AssistantService service, Runnable openHelpCenter,
            MascotAvatar fallbackOrigin) {
        this.overlay = overlay;
        this.layer = layer;
        this.motion = motion;
        this.fallbackOrigin = fallbackOrigin;
        this.panel = new AssistantPanel(service, this::close, () -> {
            close();
            openHelpCenter.run();
        });
        this.headerMascot = MascotAvatar.standalone(AvatarMotion.Variant.ASSISTANT, FLIER, motion);
        headerMascot.setAccessibleName(panel.getAccessibleText());
        panel.mascotSlot().getChildren().add(headerMascot.view());
        StackPane.setAlignment(panel, Pos.TOP_RIGHT);
        StackPane.setMargin(panel, new Insets(10, 12, 12, 12));
        layer.widthProperty().addListener((o, a, w) -> panel.setMaxWidth(Math.max(280, Math.min(440, w.doubleValue() - 24))));
    }

    public State state() {
        return state;
    }

    /** The mascot resting in the chat header (diagnostics/tests: its box is where every trip must end). */
    public MascotAvatar headerMascot() {
        return headerMascot;
    }

    public AssistantPanel panel() {
        return panel;
    }

    public boolean isOpen() {
        return state == State.OPEN || state == State.OPENING;
    }

    /** Opens the one panel from {@code from} (null = the header avatar). Ignored while open/opening; remembered while closing. */
    public void open(MascotAvatar from) {
        if (disposed) {
            return;
        }
        desiredOpen = true;
        if (state == State.CLOSED) {
            beginOpen(from == null ? fallbackOrigin : from);
        }
    }

    public void close() {
        if (disposed) {
            return;
        }
        desiredOpen = false;
        if (state == State.OPEN) {
            beginClose();
        }
    }

    // ------------------------------------------------------------------ transitions

    private void beginOpen(MascotAvatar from) {
        state = State.OPENING;
        origin = usable(from) ? from : fallbackOrigin;
        panel.refreshTexts();
        panel.setOpacity(0);
        panel.setTranslateX(0);
        layer.getChildren().add(panel);
        layer.applyCss();
        layer.layout();
        origin.setArtVisible(false);
        headerMascot.setArtVisible(false);
        Duration d = motion.scale(Duration.millis(420));
        if (motion.full() && !d.equals(Duration.ZERO)) {
            MascotAvatar o = origin;
            Timeline t = flight(() -> centerOf(o), this::slotRest, o.size() / FLIER, 1, d, true, MascotAvatar.IDENTITY.get(o.variant()),
                    MascotAvatar.IDENTITY.get(AvatarMotion.Variant.ASSISTANT));
            run(t, this::finishOpen);
        } else if (!d.equals(Duration.ZERO)) {
            Timeline t = new Timeline(new KeyFrame(Duration.ZERO, new KeyValue(panel.opacityProperty(), 0)),
                    new KeyFrame(d, new KeyValue(panel.opacityProperty(), 1)));
            run(t, this::finishOpen);
        } else {
            panel.setOpacity(1);
            finishOpen();
        }
    }

    private void finishOpen() {
        parkFlier();
        panel.setOpacity(1);
        panel.setTranslateX(0);
        headerMascot.setArtVisible(true);
        state = State.OPEN;
        panel.requestFocus();
        reconcile();
    }

    private void beginClose() {
        state = State.CLOSING;
        MascotAvatar to = usable(origin) ? origin : fallbackOrigin;
        Duration d = motion.scale(Duration.millis(380));
        headerMascot.setArtVisible(false);
        if (motion.full() && !d.equals(Duration.ZERO) && usable(to)) {
            Timeline t = flight(this::slotRest, () -> centerOf(to), 1, to.size() / FLIER, d, false,
                    MascotAvatar.IDENTITY.get(AvatarMotion.Variant.ASSISTANT), MascotAvatar.IDENTITY.get(to.variant()));
            run(t, () -> finishClose(to));
        } else if (!d.equals(Duration.ZERO) && !motion.full()) {
            Timeline t = new Timeline(new KeyFrame(Duration.ZERO, new KeyValue(panel.opacityProperty(), 1)),
                    new KeyFrame(d, new KeyValue(panel.opacityProperty(), 0)));
            run(t, () -> finishClose(to));
        } else {
            finishClose(to);
        }
    }

    private void finishClose(MascotAvatar to) {
        parkFlier();
        layer.getChildren().remove(panel);
        panel.setOpacity(1);
        panel.setTranslateX(0);
        to.setArtVisible(true);
        if (origin != null) {
            origin.setArtVisible(true); // the opening origin may be a page that is not shown any more: never leave its mascot invisible
        }
        state = State.CLOSED;
        if (to.host().getScene() != null && to.host().isFocusTraversable()) {
            to.host().requestFocus();
        }
        origin = null;
        reconcile();
    }

    /** If open/close was requested during a transition, apply the last desired state now. */
    private void reconcile() {
        if (disposed) {
            return;
        }
        if (desiredOpen && state == State.CLOSED) {
            beginOpen(fallbackOrigin);
        } else if (!desiredOpen && state == State.OPEN) {
            beginClose();
        }
    }

    private boolean usable(MascotAvatar a) {
        return a != null && !a.disposed() && a.host().getScene() != null && a.host().isVisible();
    }

    private static Point2D center(Bounds b) {
        return new Point2D(b.getMinX() + b.getWidth() / 2, b.getMinY() + b.getHeight() / 2);
    }

    /** Live centre of a mascot's art box, or null when it no longer exists in a scene (the destination vanished). */
    private Point2D centerOf(MascotAvatar a) {
        return alive(a) ? center(a.artBoundsInScene()) : null;
    }

    /** The chat header slot as it will rest (the panel's own slide is a translate of the panel: remove it so A/B do not chase a moving target). */
    private Point2D slotRest() {
        Point2D c = centerOf(headerMascot);
        return c == null ? null : c.subtract(panel.getTranslateX(), 0);
    }

    private boolean alive(MascotAvatar a) {
        return a != null && !a.disposed() && a.host().getScene() != null;
    }

    /**
     * One timeline, one progress value. {@code a}/{@code b} give the live scene-space centres (re-read every pulse); the flier is laid out at
     * {@code lerp(a, b, p)} in overlay coordinates, clamped inside the overlay so it can never be lost outside the viewport.
     */
    private Timeline flight(java.util.function.Supplier<Point2D> a, java.util.function.Supplier<Point2D> b, double fromScale, double toScale, Duration d,
            boolean opening, javafx.scene.paint.Color colorFrom, javafx.scene.paint.Color colorTo) {
        ensureFlier();
        StackPane view = (StackPane) flier.view();
        Pane host = overlay.layer(OverlayLayer.POPOVER);
        view.setTranslateX(0);
        view.setTranslateY(0);
        host.getChildren().add(view);
        view.resize(FLIER, FLIER); // sized and laid out BEFORE the first frame: an un-laid-out (0x0) node would draw its art half a box off its centre
        view.applyCss();
        view.layout();
        double panelFrom = opening ? 56 : 0;
        double panelTo = opening ? 0 : 56;
        progress.set(0);
        onProgress = () -> {
            double p = Math.max(0, Math.min(1, progress.get()));
            Point2D pa = a.get();
            Point2D pb = b.get();
            if (pa == null || pb == null) { // an endpoint vanished mid-flight: stop here and take the valid final state, never a half-way mascot
                if (running != null) {
                    abortFlight();
                }
                return;
            }
            Point2D c = overlay.sceneToLocal(pa.add(pb.subtract(pa).multiply(p)));
            double w = overlay.getWidth();
            double h = overlay.getHeight();
            double cx = w > 0 ? Math.max(FLIER / 2, Math.min(w - FLIER / 2, c.getX())) : c.getX();
            double cy = h > 0 ? Math.max(FLIER / 2, Math.min(h - FLIER / 2, c.getY())) : c.getY();
            view.relocate(cx - FLIER / 2, cy - FLIER / 2);
            double sc = fromScale + (toScale - fromScale) * p;
            view.setScaleX(sc);
            view.setScaleY(sc);
            flier.setIdentityBlend(colorFrom.interpolate(colorTo, p), opening ? p : 1 - p); // role colour eases from the origin's to the destination's; "+" fades with it
            panel.setTranslateX(panelFrom + (panelTo - panelFrom) * p);
            panel.setOpacity(opening ? p : 1 - p);
        };
        progress.removeListener(progressL);
        progress.addListener(progressL);
        onProgress.run();
        return new Timeline(new KeyFrame(Duration.ZERO, new KeyValue(progress, 0)),
                new KeyFrame(d, new KeyValue(progress, 1, Interpolator.EASE_BOTH)));
    }

    private final javafx.beans.InvalidationListener progressL = o -> {
        if (onProgress != null) {
            onProgress.run();
        }
    };

    /** Where the flier is right now, in scene coordinates (null while parked). Diagnostics/tests. */
    public Point2D flierCenterInScene() {
        if (flier == null || flier.view().getParent() == null) {
            return null;
        }
        return center(flier.artBoundsInScene());
    }

    /** Pre-builds what the first open would otherwise create on the click: the panel's CSS/layout and the reusable flier. */
    public void prepare() {
        if (disposed || state != State.CLOSED || layer.getScene() == null) {
            return;
        }
        ensureFlier();
        panel.setVisible(false);
        layer.getChildren().add(panel);
        layer.applyCss();
        layer.layout();
        layer.getChildren().remove(panel);
        panel.setVisible(true);
    }

    private void ensureFlier() {
        if (flier == null) {
            flier = MascotAvatar.standalone(AvatarMotion.Variant.ASSISTANT, FLIER, motion);
            flier.view().setMouseTransparent(true);
            flier.view().setFocusTraversable(false);
        }
    }

    /** Out of the scene (so its timer and filters are inactive) but kept for the next flight. */
    private void parkFlier() {
        onProgress = null;
        if (flier != null) {
            overlay.layer(OverlayLayer.POPOVER).getChildren().remove(flier.view());
            flier.resetIdentity();
        }
    }

    private Runnable doneAction;

    /** Ends the running transition immediately in its final state (the same code path as a normal finish). */
    private void abortFlight() {
        Runnable d = doneAction;
        stopRunning();
        if (d != null) {
            d.run();
        }
    }

    private void run(Timeline t, Runnable done) {
        stopRunning();
        running = t;
        doneAction = done;
        t.setOnFinished(e -> {
            running = null;
            done.run();
        });
        t.play();
    }

    private void stopRunning() {
        if (running != null) {
            running.setOnFinished(null);
            running.stop();
            running = null;
            doneAction = null;
        }
    }

    private void removeFlier() {
        parkFlier();
        if (flier != null) {
            flier.dispose();
            flier = null;
        }
    }

    /** Session end: nothing keeps running, nothing stays in the scene, no mascot is left hidden. */
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        stopRunning();
        removeFlier();
        layer.getChildren().remove(panel);
        if (origin != null) {
            origin.setArtVisible(true);
        }
        fallbackOrigin.setArtVisible(true);
        headerMascot.dispose();
    }
}
