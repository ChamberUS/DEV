package panel.shell.avatar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import panel.shell.avatar.AvatarMotion.Mode;
import panel.shell.avatar.AvatarMotion.Pose;
import panel.shell.avatar.OperationRegistry.Presentation;

/** FULL / REDUCED / OFF behaviour of the avatar's motion engine, deterministic (seeded) and clock-free. */
class AvatarMotionTest {
    private final MascotTokens tk = MascotTokens.shared();

    private AvatarMotion engine(Mode m) {
        AvatarMotion e = new AvatarMotion(tk);
        e.setMode(m);
        e.tick(0, Presentation.NONE);
        return e;
    }

    private static Pose run(AvatarMotion e, long from, long to, Presentation p) {
        Pose last = e.pose();
        for (long t = from; t <= to; t += 16) {
            last = e.tick(t, p);
        }
        return last;
    }

    @Test
    void gazeFollowsThePointerButNeverLeavesTheClamp() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 1);
        Pose p = run(e, 16, 2_000, Presentation.NONE);
        assertEquals(tk.clampX(), p.eyeX(), 0.05);
        assertEquals(tk.clampY(), p.eyeY(), 0.05);
        e.setPointer(-5, -9); // even an out-of-range vector is clamped by construction of the caller; engine keeps the product bounded
        e.setPointer(-1, -1);
        p = run(e, 2_016, 4_000, Presentation.NONE);
        assertTrue(p.eyeX() >= -tk.clampX() - 0.05 && p.eyeY() >= -tk.clampY() - 0.05);
        assertEquals(tk.bodyLean() * p.eyeX(), p.leanX(), 1e-9, "body leans 12% of the eye displacement");
    }

    @Test
    void smoothingFollowsTheTimeConstant() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 0);
        e.tick(1, Presentation.NONE);
        Pose p = null;
        for (long t = 2; t <= 80; t += 2) {
            p = e.tick(t, Presentation.NONE);
        }
        double expected = tk.clampX() * (1 - Math.exp(-1.0)); // one tau
        assertEquals(expected, p.eyeX(), 0.6);
    }

    @Test
    void loadingTracksAtSixtyPercentAmplitudeAndErrorGoesNeutral() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 1);
        Pose p = run(e, 16, 2_000, Presentation.LOADING);
        assertEquals(tk.clampX() * tk.loadingAmplitude(), p.eyeX(), 0.05);
        p = run(e, 2_016, 4_000, Presentation.ERROR);
        assertEquals(0, p.eyeX(), 0.05, "error look suppresses tracking");
        assertEquals(1, p.errorMix(), 1e-9);
    }

    @Test
    void errorLookSuppressesBlinkingAndRingsConvergeToTheirTargets() {
        AvatarMotion e = engine(Mode.FULL);
        double minScale = 1;
        for (long t = 16; t <= 20_000; t += 16) {
            minScale = Math.min(minScale, e.tick(t, Presentation.ERROR).eyeScaleY());
        }
        // squinted eyes are flat by design (error look) but there is no blink animation on top: steady value
        Pose p = e.tick(20_016, Presentation.ERROR);
        assertEquals(p.eyeScaleY(), e.tick(20_032, Presentation.ERROR).eyeScaleY(), 1e-9);
        AvatarMotion l = engine(Mode.FULL);
        p = run(l, 16, 600, Presentation.LOADING);
        assertEquals(1, p.ringsMix(), 1e-9, "rings enter in 320 ms");
        p = run(l, 616, 1_200, Presentation.NONE);
        assertEquals(0, p.ringsMix(), 1e-9);
    }

    @Test
    void ringsOrbitOncePerConfiguredPeriod() {
        AvatarMotion e = engine(Mode.FULL);
        Pose p = e.tick(600, Presentation.LOADING);
        assertEquals(180, p.ringAngle(), 1e-6);
        p = e.tick(1_200, Presentation.LOADING);
        assertEquals(0, p.ringAngle(), 1e-6);
    }

    @Test
    void clickPopsTheMascotOutOfItsCircleWithABounceThenHoldsStillWhileTheMenuIsOpen() {
        AvatarMotion e = engine(Mode.FULL);
        e.clearPointer();
        long t0 = 10_000;
        e.tick(t0 - 16, Presentation.NONE);
        e.react(t0);
        e.setMenuOpen(true); // the existing menu opens in the same event
        double max = 1;
        double shakeEarly = 0;
        for (long t = t0; t <= t0 + 400; t += 8) {
            Pose p = e.tick(t, Presentation.NONE);
            max = Math.max(max, p.popScale());
            if (t < t0 + 120) {
                shakeEarly = Math.max(shakeEarly, Math.abs(p.shakeX()));
            }
        }
        double rest = 1 + AvatarMotion.POP_GROWTH;
        assertTrue(max > rest + 0.03, "springs past its resting size (bounce): " + max);
        assertTrue(shakeEarly > 1.5, "trembles right after the click: " + shakeEarly);
        Pose still = null;
        for (long t = t0 + 408; t <= t0 + 2_500; t += 8) {
            still = e.tick(t, Presentation.NONE);
        }
        assertEquals(rest, still.popScale(), 0.02, "stays expanded while the menu is open");
        assertEquals(0, still.shakeX(), 1e-9, "and is perfectly still: the tremor is over");
        assertEquals(0, still.shakeRot(), 1e-9);
        e.setMenuOpen(false);
        for (long t = t0 + 2_508; t <= t0 + 4_000; t += 8) {
            still = e.tick(t, Presentation.NONE);
        }
        assertEquals(1, still.popScale(), 0.01, "shrinks back when the menu closes");
    }

    @Test
    void theAlertIsNeverStartedWithoutAnExplicitActivation() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 1);
        e.setHover(true);
        e.setMenuOpen(true); // opened from the keyboard / by another entry point: not a click on the mascot
        for (long t = 0; t <= 20_000; t += 8) {
            Pose p = e.tick(t, Presentation.NONE);
            assertEquals(0, p.alertCount(), "nothing at start-up, on hover, pointer or menu: t=" + t);
        }
    }

    @Test
    void aClickShowsOneThenTwoThenThreeMarksHoldsAndIsGoneAtTwoSeconds() {
        AvatarMotion e = engine(Mode.FULL);
        long t0 = 20_000;
        e.tick(t0 - 16, Presentation.NONE);
        e.react(t0);
        int max = 0;
        long lastVisible = -1;
        for (long t = t0; t <= t0 + 2_600; t += 4) {
            Pose p = e.tick(t, Presentation.NONE);
            long rel = t - t0;
            max = Math.max(max, p.alertCount());
            assertTrue(p.alertCount() <= 3, "never more than three: " + p.alertCount());
            if (p.alertCount() > 0 && p.alertAlpha() > 0.01) {
                lastVisible = rel;
            }
            if (rel < 200) {
                assertEquals(1, p.alertCount(), "0-200 ms: ! at " + rel);
            } else if (rel < 400) {
                assertEquals(2, p.alertCount(), "200-400 ms: !! at " + rel);
            } else if (rel < 2_000) {
                assertEquals(3, p.alertCount(), "400 ms-2 s: !!! at " + rel);
            } else {
                assertEquals(0, p.alertCount(), "removed after 2 s at " + rel);
            }
            if (rel >= 600 && rel <= 1_500) {
                assertEquals(1.0, p.alertAlpha(), 1e-9, "held fully visible at " + rel);
            }
            if (rel >= 1_700 && rel < 2_000) {
                assertTrue(p.alertAlpha() < 1 && p.alertAlpha() > 0, "fading at " + rel);
            }
        }
        assertEquals(3, max);
        assertTrue(lastVisible <= 2_000, "gone by 2 s: " + lastVisible);
        assertFalse(e.animating() && e.tick(t0 + 3_000, Presentation.NONE).alertCount() > 0);
    }

    @Test
    void repeatedClicksRestartTheSingleSequenceAndNeverExceedThree() {
        AvatarMotion e = engine(Mode.FULL);
        long t = 5_000;
        e.tick(t - 16, Presentation.NONE);
        for (int i = 0; i < 400; i++) { // a click every 15 ms for six seconds: the alert is perpetually restarting, never stacking
            e.react(t);
            Pose p = e.tick(t, Presentation.NONE);
            assertEquals(1, p.alertCount(), "each click restarts from one mark");
            t += 15;
        }
        long start = t;
        int max = 0;
        for (; t < start + 3_000; t += 8) { // and after the last click it still ends on schedule
            Pose p = e.tick(t, Presentation.NONE);
            max = Math.max(max, p.alertCount());
            if (t - start >= 2_100) {
                assertEquals(0, p.alertCount());
            }
        }
        assertEquals(3, max);
    }

    @Test
    void eyesKeepFollowingThePointerWhileTheMenuIsOpenAndAfterClicks() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 0);
        e.setMenuOpen(true);
        e.react(1_000);
        Pose p = run(e, 16, 3_000, Presentation.NONE);
        assertEquals(tk.clampX(), p.eyeX(), 0.1, "still tracking with the menu open");
        e.setPointer(-1, 0);
        p = run(e, 3_016, 5_000, Presentation.NONE);
        assertEquals(-tk.clampX(), p.eyeX(), 0.1);
        e.setMenuOpen(false);
        e.clearPointer();
        p = run(e, 5_016, 9_000, Presentation.NONE);
        assertTrue(Math.abs(p.eyeX()) < 1.6, "returns to neutral when the cursor leaves");
    }

    @Test
    void botAndAssistantVariantsNeverPopOrShowTheAlertAndBotBlinksRarely() {
        for (AvatarMotion.Variant v : new AvatarMotion.Variant[] {AvatarMotion.Variant.BOT, AvatarMotion.Variant.ASSISTANT}) {
            AvatarMotion e = new AvatarMotion(tk, v);
            e.tick(0, Presentation.NONE);
            e.react(20);
            e.setMenuOpen(true);
            for (long t = 16; t < 3_000; t += 16) {
                Pose p = e.tick(t, Presentation.NONE);
                assertEquals(1, p.popScale(), 1e-9, v.name());
                assertEquals(0, p.alertCount(), v.name() + " never shows the alert");
            }
        }
        AvatarMotion bot = new AvatarMotion(tk, AvatarMotion.Variant.BOT);
        List<Long> blinks = blinkTimes(bot);
        for (int i = 1; i < blinks.size(); i++) {
            long gap = blinks.get(i) - blinks.get(i - 1);
            assertTrue(gap >= 6_000 && gap <= 10_400, "bot blink gap " + gap);
        }
        assertTrue(blinks.size() >= 3);
    }

    @Test
    void botBreathesSlowlyAndAttentionIsAShortGlanceAndPulse() {
        AvatarMotion e = new AvatarMotion(tk, AvatarMotion.Variant.BOT);
        e.tick(0, Presentation.NONE);
        double min = 2;
        double max = 0;
        for (long t = 16; t < 12_000; t += 16) {
            double s = e.tick(t, Presentation.NONE).bodyScaleX();
            min = Math.min(min, s);
            max = Math.max(max, s);
        }
        assertTrue(max - min > 0.015 && max - min < 0.03, "subtle breathing: " + (max - min));
        e.attention(20_000);
        double peak = 0;
        for (long t = 20_000; t < 20_900; t += 16) {
            peak = Math.max(peak, e.tick(t, Presentation.NONE).attention());
        }
        assertTrue(peak > 0.9);
        assertEquals(0, e.tick(21_200, Presentation.NONE).attention(), 1e-9);
    }

    @Test
    void reducedAndOffNeverPopShakeOrShowTheAlert() {
        for (Mode m : new Mode[] {Mode.REDUCED, Mode.OFF}) {
            AvatarMotion e = engine(m);
            e.react(5_000);
            e.setMenuOpen(true);
            for (long t = 5_000; t <= 6_500; t += 16) {
                Pose p = e.tick(t, Presentation.NONE);
                assertEquals(1, p.popScale(), 1e-9, m.name());
                assertEquals(0, p.shakeX(), 1e-9);
                assertEquals(0, p.alertCount());
            }
        }
    }

    @Test
    void blinkScheduleIsSeededReproducibleAndWithinTheDesignedWindow() {
        List<Long> a = blinkTimes(new AvatarMotion(tk));
        List<Long> b = blinkTimes(new AvatarMotion(tk));
        assertEquals(a, b, "seed 7 makes the sequence reproducible");
        assertTrue(a.size() >= 5);
        for (int i = 1; i < a.size(); i++) {
            long gap = a.get(i) - a.get(i - 1);
            assertTrue(gap >= tk.blinkMinMs() && gap <= tk.blinkMaxMs() + 2 * 110 + 40, "gap " + gap);
        }
    }

    private List<Long> blinkTimes(AvatarMotion e) {
        List<Long> out = new ArrayList<>();
        boolean closing = false;
        for (long t = 0; t <= 40_000; t += 8) {
            double s = e.tick(t, Presentation.NONE).eyeScaleY();
            if (s < 0.5 && !closing) {
                out.add(t);
                closing = true;
            } else if (s > 0.9) {
                closing = false;
            }
        }
        return out;
    }

    @Test
    void reducedModeHasNoTrackingDriftBlinkOrRingMotion() {
        AvatarMotion e = engine(Mode.REDUCED);
        e.setPointer(1, 1);
        e.setMenuOpen(true);
        Pose p = run(e, 16, 30_000, Presentation.NONE);
        assertEquals(0, p.eyeX(), 1e-6);
        assertEquals(0, p.eyeY(), 1e-6);
        assertFalse(e.continuous(), "no continuous animation in REDUCED");
        // no blink over 30 s
        for (long t = 30_016; t < 60_000; t += 50) {
            assertTrue(e.tick(t, Presentation.NONE).eyeScaleY() > 0.95);
        }
        e.react(61_000);
        assertTrue(e.tick(61_050, Presentation.NONE).reacting(), "100 ms press");
        Pose after = e.tick(61_101, Presentation.NONE);
        assertFalse(after.reacting());
        Pose rings = run(e, 62_000, 62_600, Presentation.LOADING);
        assertEquals(0, rings.ringAngle(), 1e-9, "static, partial rings");
        assertTrue(rings.ringAlpha() > 0.3 && rings.ringAlpha() < 1.0);
    }

    @Test
    void offModeIsInstantaneousAndIgnoresReactions() {
        AvatarMotion e = engine(Mode.OFF);
        e.react(1_000);
        assertFalse(e.tick(1_010, Presentation.NONE).reacting());
        Pose p = e.tick(1_020, Presentation.LOADING);
        assertEquals(1, p.ringsMix(), 1e-9, "state changes are immediate");
        p = e.tick(1_030, Presentation.ERROR);
        assertEquals(1, p.errorMix(), 1e-9);
        assertEquals(0, p.eyeX(), 1e-9);
        assertFalse(e.continuous());
    }

    @Test
    void aLongPauseNeverCausesAJump() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 0);
        e.tick(16, Presentation.NONE);
        Pose p = e.tick(60_000, Presentation.NONE); // window was inactive for a minute
        assertTrue(Math.abs(p.eyeX()) < tk.clampX() * 0.65, "advances by at most one capped step, not a teleport");
    }

    @Test
    void switchingToOffReturnsTheEyesToNeutralImmediately() {
        AvatarMotion e = engine(Mode.FULL);
        e.setPointer(1, 1);
        run(e, 16, 1_000, Presentation.NONE);
        e.setMode(Mode.OFF);
        Pose p = e.tick(1_016, Presentation.NONE);
        assertEquals(0, p.eyeX(), 1e-9);
        assertEquals(0, p.eyeY(), 1e-9);
        assertFalse(e.hasPointer());
    }
}
