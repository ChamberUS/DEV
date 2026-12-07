package panel.shell.avatar;

import java.util.Random;

/**
 * Deterministic motion engine of the avatar (layers L0–L3 of {@code BYX_MASCOT_MOTION.md}). Pure: no JavaFX, no timers, no clock — the caller
 * passes {@code nowMs} to {@link #tick}. The same inputs always produce the same {@link Pose} (the blink PRNG is seeded with the design's seed 7),
 * which is what makes the FULL/REDUCED/OFF behaviour testable without a window.
 *
 * <p>Precedence: L3 click reaction &gt; L2 operation (rings or error look) &gt; L1 gaze &gt; L0 idle.
 * FULL = tracking, idle drift, blinking, 490 ms reaction, animated rings. REDUCED = no tracking/drift/blink, 100 ms press only, static rings.
 * OFF = nothing animates; state changes are instantaneous.
 */
public final class AvatarMotion {
    public enum Mode { FULL, REDUCED, OFF }

    /**
     * One frame of the avatar. Eye offsets are in design units (box of 100); scales are multipliers; the *Mix values are 0..1 blends.
     * {@code ringAlpha} is the opacity of the rings (partial in REDUCED/OFF, where they are static).
     */
    public record Pose(double eyeX, double eyeY, double leanX, double leanY, double eyeScaleX, double eyeScaleY, double bodyScaleX, double bodyScaleY,
            double errorMix, double ringsMix, double ringAlpha, double ringAngle, double ringTilt, boolean reacting,
            double popScale, double shakeX, double shakeRot,
            int alertCount, double alertAlpha, double attention) {
        public static final Pose NEUTRAL = new Pose(0, 0, 0, 0, 1, 1, 1, 1, 0, 0, 0, 0, 0, false, 1, 0, 0, 0, 0, 0);
    }

    /** Same identity, three presentations: the header mascot, the assistant's chat header and the larger calm one of the Bot page. */
    public enum Variant { NAVIGATION, ASSISTANT, BOT }

    /**
     * The "!!!" alert (NAVIGATION only, FULL only, ONLY as the answer to an explicit activation of the profile mascot): "!" at 0 ms, "!!" at
     * 200 ms, "!!!" at 400 ms, held until 1600 ms, faded out until 2000 ms, nothing after that. One state, one start time: activating again while
     * it runs restarts the same sequence (never a second one), and the count can never exceed {@link #ALERT_MAX}.
     */
    public static final long ALERT_STEP_MS = 200;
    public static final long ALERT_FADE_FROM_MS = 1600;
    public static final long ALERT_END_MS = 2000;
    public static final int ALERT_MAX = 3;

    private static final double BLINK_CLOSED = 0.08;
    private static final long BLINK_HALF_MS = 110;
    /** MOTION §6: in REDUCED the click reaction is a body press of 100 ms and nothing else. */
    static final long REDUCED_PRESS_MS = 100;
    private final MascotTokens tk;
    private final Random rng;
    private Mode mode = Mode.FULL;

    private double gx;
    private double gy;
    private long lastMs = Long.MIN_VALUE;
    private double ptrX = Double.NaN;
    private double ptrY = Double.NaN;
    private boolean menuOpen;
    private boolean hover;
    private boolean pressed;
    private long reactStart = -1;
    private long blinkAt;
    private long blinkStart = -1;
    /** Click/menu "pop" (L3): the mascot grows out of its circle on a spring, trembles for a moment, then stays still while the menu is open. */
    static final double POP_GROWTH = 0.38;
    static final long SHAKE_MS = 420;
    private double popX;
    private double popV;
    private boolean prevMenuOpen;
    private long shakeStart = -1;
    private final Variant variant;
    private long alertStart = -1;
    private long attentionStart = -1;
    private double gazeErr;
    private double popGoal;
    private double hoverMix;
    private double pressMix;
    private double ringsMix;
    private double errorMix;
    private boolean l2Loading;
    private boolean l2Error;
    private Pose pose = Pose.NEUTRAL;

    public AvatarMotion(MascotTokens tokens) {
        this(tokens, Variant.NAVIGATION);
    }

    public AvatarMotion(MascotTokens tokens, Variant variant) {
        this.variant = variant;
        this.tk = tokens;
        this.rng = new Random(tokens.blinkSeed());
        this.blinkAt = -1; // scheduled relative to the first tick (the clock's origin is the caller's business)
    }

    private long nextBlinkGap() {
        long min = variant == Variant.BOT ? 6000 : tk.blinkMinMs(); // the Bot page is calmer: a blink every 6-10 s
        long max = variant == Variant.BOT ? 10000 : tk.blinkMaxMs();
        return min + (long) (rng.nextDouble() * (max - min));
    }

    public Variant variant() {
        return variant;
    }

    /** BOT: a brief glance + contour pulse for a real, relevant event. The caller rate-limits. */
    public void attention(long nowMs) {
        if (variant == Variant.BOT && mode == Mode.FULL) {
            attentionStart = nowMs;
        }
    }

    // ------------------------------------------------------------------ inputs

    public void setMode(Mode m) {
        if (m == mode) {
            return;
        }
        mode = m;
        if (m != Mode.FULL) {
            ptrX = Double.NaN;
            ptrY = Double.NaN;
            blinkStart = -1;
        }
        if (m == Mode.OFF) {
            reactStart = -1;
        }
    }

    public Mode mode() {
        return mode;
    }

    /** Pointer inside the window as a vector in the unit disc (0,0 = over the avatar). Ignored outside FULL. */
    public void setPointer(double nx, double ny) {
        ptrX = nx;
        ptrY = ny;
    }

    public void clearPointer() {
        ptrX = Double.NaN;
        ptrY = Double.NaN;
    }

    public boolean hasPointer() {
        return !Double.isNaN(ptrX);
    }

    public void setMenuOpen(boolean open) {
        menuOpen = open;
    }

    public void setHover(boolean on) {
        hover = on;
    }

    public void setPressed(boolean on) {
        pressed = on;
    }

    /** L3: the click reaction. Never delays anything; OFF ignores it. */
    public void react(long nowMs) {
        if (mode != Mode.OFF) {
            reactStart = nowMs;
            if (mode == Mode.FULL) {
                shakeStart = nowMs;
                if (variant == Variant.NAVIGATION) {
                    alertStart = nowMs; // the one alert: a repeated activation restarts it instead of adding another
                }
            }
        }
    }

    public Pose pose() {
        return pose;
    }

    // ------------------------------------------------------------------ step

    private long dur(long full, long reduced) {
        return switch (mode) {
            case FULL -> full;
            case REDUCED -> reduced;
            case OFF -> 0;
        };
    }

    private static double approach(double cur, double target, double dtMs, long durationMs) {
        if (durationMs <= 0) {
            return target;
        }
        double step = dtMs / durationMs;
        return cur < target ? Math.min(target, cur + step) : Math.max(target, cur - step);
    }

    static final double POP_K = 300;
    static final double POP_C = 15;

    /** Advances to {@code nowMs} with the current operation presentation and returns the frame. */
    public Pose tick(long nowMs, OperationRegistry.Presentation op) {
        double dt = lastMs == Long.MIN_VALUE ? 0 : Math.max(0, Math.min(50, nowMs - lastMs)); // a long pause (inactive window) never makes a jump
        if (blinkAt < 0) {
            blinkAt = nowMs + nextBlinkGap();
        }
        lastMs = nowMs;
        l2Loading = op == OperationRegistry.Presentation.LOADING;
        l2Error = op == OperationRegistry.Presentation.ERROR;
        boolean full = mode == Mode.FULL;

        // ---- L1 gaze target (design units)
        double tx = 0;
        double ty = 0;
        if (full && !l2Error) {
            // the pointer keeps being followed whatever the menu/chat is doing (the eyes only look; the body never chases the cursor)
            if (!Double.isNaN(ptrX)) {
                double amp = (l2Loading ? tk.loadingAmplitude() : 1) * (variant == Variant.BOT ? 0.55 : variant == Variant.ASSISTANT ? 0.8 : 1);
                tx = ptrX * tk.clampX() * amp;
                ty = ptrY * tk.clampY() * amp;
            } else { // L0 idle drift: slow, tiny, deterministic
                tx = Math.sin(nowMs / 3100.0) * 1.1;
                ty = Math.sin(nowMs / 4300.0 + 1.0) * 0.7;
            }
        }
        double attn = 0;
        if (attentionStart >= 0) {
            long t = nowMs - attentionStart;
            if (t >= 700) {
                attentionStart = -1;
            } else {
                attn = Math.sin(Math.PI * t / 700.0);
                tx += 3.2 * attn; // a short glance to the side
            }
        }
        if (mode == Mode.OFF) {
            gx = tx;
            gy = ty;
        } else {
            double a = 1 - Math.exp(-dt / (full ? tk.gazeTauMs() : tk.reducedGazeBack()));
            gx += (tx - gx) * a;
            gy += (ty - gy) * a;
        }
        gazeErr = Math.hypot(tx - gx, ty - gy);

        // ---- L0 blink (FULL, not in the error look)
        double blink = 1;
        if (full && !l2Error) {
            if (blinkStart < 0 && nowMs >= blinkAt) {
                blinkStart = nowMs;
            }
            if (blinkStart >= 0) {
                long t = nowMs - blinkStart;
                long half = variant == Variant.BOT ? 70 : BLINK_HALF_MS;
                if (t < half) {
                    blink = 1 - (1 - BLINK_CLOSED) * (t / (double) half);
                } else if (t < 2 * half) {
                    blink = BLINK_CLOSED + (1 - BLINK_CLOSED) * ((t - half) / (double) half);
                } else {
                    blinkStart = -1;
                    blinkAt = nowMs + nextBlinkGap();
                }
            }
        } else {
            blinkStart = -1;
            if (nowMs >= blinkAt) {
                blinkAt = nowMs + nextBlinkGap();
            }
        }

        // ---- hover / press mixes
        hoverMix = approach(hoverMix, hover ? 1 : 0, dt, dur(tk.hover(), tk.reducedHover()));
        pressMix = approach(pressMix, pressed ? 1 : 0, dt, dur(tk.press(), tk.reducedPress()));

        // ---- L3 reaction. FULL: pop (spring growth out of the circle) + tremor + "!!" marks. REDUCED: a 100 ms body press only.
        double reactX = 1;
        double reactY = 1;
        boolean reacting = false;
        boolean reactActive = false;
        if (reactStart >= 0) {
            long t = nowMs - reactStart;
            if (full) {
                if (t >= tk.reactTotalMs()) {
                    reactStart = -1;
                } else {
                    reactActive = true;
                    reacting = true;
                }
            } else if (t >= REDUCED_PRESS_MS) {
                reactStart = -1;
            } else {
                reacting = true;
                reactY = 1 - 0.06;
            }
        }
        if (full && menuOpen && !prevMenuOpen && shakeStart < 0) {
            shakeStart = nowMs; // opened from the keyboard: same tremor as a click
        }
        prevMenuOpen = menuOpen;
        boolean popTarget = full && variant == Variant.NAVIGATION && !l2Loading && !l2Error && (menuOpen || reactActive); // an operation in progress keeps the rings/error look at normal size
        popGoal = popTarget ? 1 : 0;
        if (full) {
            double rest = dt / 1000.0;
            while (rest > 1e-9) { // sub-stepped semi-implicit spring: stable and bouncy (overshoot ~20%)
                double h = Math.min(rest, 0.008);
                popV += (POP_K * ((popTarget ? 1 : 0) - popX) - POP_C * popV) * h;
                popX += popV * h;
                rest -= h;
            }
        } else {
            popX = 0;
            popV = 0;
        }
        double shakeX = 0;
        double shakeRot = 0;
        if (shakeStart >= 0) {
            long t = nowMs - shakeStart;
            if (!full || t >= SHAKE_MS) {
                shakeStart = -1;
            } else {
                double env = Math.pow(1 - t / (double) SHAKE_MS, 2);
                shakeX = Math.sin(2 * Math.PI * t / 55.0) * 4.5 * env;
                shakeRot = Math.sin(2 * Math.PI * t / 70.0) * 6.0 * env;
            }
        }
        // alert "!!!": started only by react(); a single state, so it can neither stack nor outlive ALERT_END_MS
        int alertCount = 0;
        double alertAlpha = 0;
        if (alertStart >= 0) {
            long t = nowMs - alertStart;
            if (!full || t < 0 || t >= ALERT_END_MS) {
                alertStart = -1;
            } else {
                alertCount = (int) Math.min(ALERT_MAX, t / ALERT_STEP_MS + 1);
                alertAlpha = t < ALERT_FADE_FROM_MS ? 1 : 1 - (t - ALERT_FADE_FROM_MS) / (double) (ALERT_END_MS - ALERT_FADE_FROM_MS);
            }
        }
        double breath = full && variant == Variant.BOT ? Math.sin(2 * Math.PI * nowMs / 5500.0) * 0.012 : 0;

        // ---- L2 operation blends
        double ringTarget = l2Loading ? 1 : 0;
        ringsMix = approach(ringsMix, ringTarget, dt, dur(tk.enter(), tk.reducedEnter()));
        double errTarget = l2Error ? 1 : 0;
        errorMix = approach(errorMix, errTarget, dt, l2Error ? dur(tk.enter() / 2, tk.reducedEnter()) : dur(tk.gazeBack(), tk.reducedGazeBack()));

        double angle = 0;
        double tilt = 0;
        double ringAlpha = ringsMix;
        if (full) {
            angle = 360.0 * ((nowMs % tk.orbitMsPerRev()) / (double) tk.orbitMsPerRev());
            double ph = (nowMs % (2 * tk.tiltMs())) / (double) tk.tiltMs(); // 0..2 triangle: alternating tilt every tiltMs
            tilt = ph < 1 ? ph : 2 - ph;
        } else {
            ringAlpha = ringsMix * 0.6; // static, partial ring
        }

        double widen = 1 + 0.06 * hoverMix;
        double eyeScaleY = Math.max(0.05, blink * widen) * (1 - 0.82 * errorMix); // error look squints the eyes flat
        double lean = tk.bodyLean();
        pose = new Pose(gx, gy, gx * lean, gy * lean, widen, eyeScaleY, reactX * (1 + 0.02 * pressMix) * (1 + breath), reactY * (1 - 0.06 * pressMix) * (1 + breath),
                errorMix, ringsMix, ringAlpha, angle, tilt, reacting,
                1 + POP_GROWTH * popX, shakeX, shakeRot,
                alertCount, alertAlpha, attn);
        return pose;
    }

    /** True while something still changes with time other than the FULL idle drift (so REDUCED/OFF/idle can stop their timer). */
    public boolean animating() {
        if (reactStart >= 0 || blinkStart >= 0 || l2Loading || l2Error) {
            return true;
        }
        if (Math.abs(ringsMix - (l2Loading ? 1 : 0)) > 1e-6 || Math.abs(errorMix - (l2Error ? 1 : 0)) > 1e-6) {
            return true;
        }
        if (full()) {
            if (Math.abs(popX - popGoal) > 1e-3 || Math.abs(popV) > 1e-3 || alertStart >= 0 || attentionStart >= 0 || shakeStart >= 0) {
                return true;
            }
        }
        if (Math.abs(hoverMix - (hover ? 1 : 0)) > 1e-6 || Math.abs(pressMix - (pressed ? 1 : 0)) > 1e-6) {
            return true;
        }
        return mode == Mode.FULL && (Math.abs(gx) > 1e-3 || Math.abs(gy) > 1e-3 || hasPointer() || menuOpen);
    }

    /**
     * True while the picture changes quickly enough to need every display frame (pointer, blink, pop, alert, operations, gaze catching up). When
     * only the slow idle drift remains it is false and the caller may render at a low rate: the drift moves a fraction of a pixel per second.
     */
    public boolean smooth() {
        if (reactStart >= 0 || blinkStart >= 0 || l2Loading || l2Error || shakeStart >= 0 || alertStart >= 0 || attentionStart >= 0) {
            return true;
        }
        if (Math.abs(ringsMix - (l2Loading ? 1 : 0)) > 1e-6 || Math.abs(errorMix - (l2Error ? 1 : 0)) > 1e-6) {
            return true;
        }
        if (Math.abs(hoverMix - (hover ? 1 : 0)) > 1e-6 || Math.abs(pressMix - (pressed ? 1 : 0)) > 1e-6) {
            return true;
        }
        if (Math.abs(popX - popGoal) > 1e-3 || Math.abs(popV) > 1e-3 || hasPointer()) {
            return true;
        }
        return mode == Mode.FULL && gazeErr > 0.2;
    }

    /** FULL never settles (idle drift and blinking); REDUCED/OFF settle when {@link #animating()} is false. */
    public boolean continuous() {
        return mode == Mode.FULL;
    }

    private boolean full() {
        return mode == Mode.FULL;
    }

    public double gazeX() {
        return gx;
    }

    public double gazeY() {
        return gy;
    }
}
