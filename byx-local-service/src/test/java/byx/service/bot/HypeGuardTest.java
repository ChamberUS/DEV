package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HypeGuardTest {
    private static final double ATR = 10;

    private static List<HypeGuard.Minute> calm(int n) {
        List<HypeGuard.Minute> m = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            m.add(new HypeGuard.Minute(i * 60_000L, 2000, 2001, 1999, 2000 + (i % 2), 100));
        }
        return m;
    }

    private final Bar normalBar = new Bar(0, 2000, 2008, 1995, 2003, 1000);

    @Test
    void calmMarketKeepsFullSize() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        HypeGuard.Assessment a = g.assess(0, calm(70), ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.CALM, a.level(), a.reasons().toString());
        assertEquals(1.0, a.sizeFactor(g.config()));
        assertNull(g.blocks(a, Market.FUTURES, Side.LONG));
    }

    @Test
    void volumeSpikeIsElevatedAndHalvesSize() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        List<HypeGuard.Minute> m = calm(70);
        m.set(68, new HypeGuard.Minute(68 * 60_000L, 2000, 2001, 1999, 2000, 500)); // último minuto fechado com 5× o volume
        HypeGuard.Assessment a = g.assess(0, m, ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.ELEVATED, a.level());
        assertTrue(a.reasons().contains("VOLUME_SPIKE"));
        assertEquals(0.5, a.sizeFactor(g.config()));
    }

    @Test
    void euphoricPumpBlocksBuyingTheTopButNotFading() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        List<HypeGuard.Minute> m = calm(70);
        m.set(69, new HypeGuard.Minute(69 * 60_000L, 2000, 2015, 2000, 2014, 100)); // +14 em 5 min = 1,4 ATR
        HypeGuard.Assessment a = g.assess(0, m, ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.ELEVATED, a.level());
        assertEquals("HYPE_CHASE_BLOCKED", g.blocks(a, Market.SPOT, Side.LONG));
        assertNull(g.blocks(a, Market.FUTURES, Side.SHORT));
    }

    @Test
    void extremeHypeBlocksEverythingUntilTheMarketCalmsDown() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        List<HypeGuard.Minute> m = calm(70);
        m.set(69, new HypeGuard.Minute(69 * 60_000L, 2000, 1975, 1970, 1972, 100)); // −28 em 5 min = 2,8 ATR: pânico
        HypeGuard.Assessment a = g.assess(1_000, m, ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.EXTREME, a.level());
        assertEquals("HYPE_EXTREME", g.blocks(a, Market.FUTURES, Side.SHORT));
        assertEquals(0.0, a.sizeFactor(g.config()));
        HypeGuard.Assessment later = g.assess(1_000 + 10 * 60_000L, calm(70), ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.EXTREME, later.level());
        assertTrue(later.reasons().contains("COOLING_DOWN"));
        HypeGuard.Assessment calmAgain = g.assess(1_000 + 31 * 60_000L, calm(70), ATR, normalBar, 0.0001, 0.07);
        assertEquals(HypeGuard.Level.CALM, calmAgain.level());
    }

    @Test
    void crowdedFundingBlocksOnlyTheCrowdedFuturesSide() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        HypeGuard.Assessment a = g.assess(0, calm(70), ATR, normalBar, 0.0006, 0.07);
        assertEquals(HypeGuard.Level.ELEVATED, a.level());
        assertEquals("HYPE_CROWDED_SIDE", g.blocks(a, Market.FUTURES, Side.LONG));
        assertNull(g.blocks(a, Market.FUTURES, Side.SHORT));
        assertNull(g.blocks(a, Market.SPOT, Side.LONG));
    }

    @Test
    void wideCandleRangeIsDetected() {
        HypeGuard g = new HypeGuard(HypeGuard.Config.defaults());
        HypeGuard.Assessment a = g.assess(0, calm(70), ATR, new Bar(0, 2000, 2045, 1999, 2040, 9000), 0.0001, 0.07);
        assertEquals(HypeGuard.Level.EXTREME, a.level());
        assertTrue(a.reasons().contains("CANDLE_RANGE_EXTREME"));
    }
}
