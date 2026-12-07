package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class StrategyTest {
    private final Strategy s = new Strategy(Strategy.Params.defaults(), BotEngine.BAR_MS);

    @Test
    void indicatorsMatchHandComputedValues() {
        double[] e = Indicators.ema(new double[] {1, 2, 3, 4, 5}, 3);
        assertTrue(Double.isNaN(e[1]));
        assertEquals(2.0, e[2], 1e-12);
        assertEquals(3.0, e[3], 1e-12);
        assertEquals(4.0, e[4], 1e-12);
        double[] m = Indicators.sma(new double[] {1, 2, 3, 4}, 2);
        assertEquals(3.5, m[3], 1e-12);
    }

    @Test
    void warmupHoldsWithoutSetup() {
        Strategy.Decision d = s.onBarClose(BotFixtures.flat(50));
        assertEquals("WARMUP", d.reason());
        assertNull(d.setup());
    }

    @Test
    void rangingMarketProducesNoEntry() {
        Strategy.Decision d = s.onBarClose(BotFixtures.flat(300));
        assertEquals(Strategy.Regime.RANGING, d.regime());
        assertNull(d.setup());
    }

    @Test
    void uptrendPullbackAndResumptionArmsALong() {
        List<Bar> bars = BotFixtures.uptrendWithPullback();
        Strategy.Decision d = s.onBarClose(bars);
        assertEquals(Strategy.Regime.TRENDING_UP, d.regime(), d.reason());
        assertEquals("SETUP_LONG", d.reason());
        assertNotNull(d.setup());
        assertEquals(Side.LONG, d.setup().side());
        assertEquals(bars.get(bars.size() - 1).openMs() + 2 * BotEngine.BAR_MS, d.setup().validUntilMs());
    }

    @Test
    void mirroredDowntrendArmsAShort() {
        Strategy.Decision d = s.onBarClose(BotFixtures.mirror(BotFixtures.uptrendWithPullback()));
        assertEquals("SETUP_SHORT", d.reason());
        assertEquals(Side.SHORT, d.setup().side());
    }

    @Test
    void withoutTheResumptionBarTheSetupWaits() {
        List<Bar> bars = BotFixtures.uptrendWithPullback();
        Strategy.Decision d = s.onBarClose(bars.subList(0, bars.size() - 1));
        assertNull(d.setup());
    }

    @Test
    void activePaceBuysTheBottomOfARangeAndSelectiveDoesNot() {
        // faixa lateral; a penúltima vela fura a banda de baixo e a última volta para dentro em alta
        List<Bar> bars = new java.util.ArrayList<>(BotFixtures.flat(300));
        long t = bars.getLast().openMs();
        bars.add(new Bar(t + BotEngine.BAR_MS, 2000, 2000.5, 1985, 1988, 300));
        bars.add(new Bar(t + 2 * BotEngine.BAR_MS, 1988, 1996, 1987, 1995, 200));
        Strategy active = new Strategy(Strategy.Params.active(), BotEngine.BAR_MS);
        Strategy.Decision d = active.onBarClose(bars);
        assertEquals("SETUP_RANGE_LONG", d.reason(), d.regime().name());
        assertEquals(Side.LONG, d.setup().side());
        assertTrue(d.setup().range());
        assertEquals(1.0, d.setup().stopAtr(), 1e-12);
        assertEquals(1.5, d.setup().targetR(), 1e-12);
        Strategy.Decision sel = s.onBarClose(bars);
        assertNull(sel.setup(), "the selective pace never trades a range");
        // no meio da faixa o ATIVO espera a borda
        assertEquals("RANGE_WAITING_EDGE", active.onBarClose(BotFixtures.flat(300)).reason());
    }
}
