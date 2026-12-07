package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class MicroTest {
    private static List<double[]> lvl(double p, double q) {
        return List.of(new double[] {p, q});
    }

    @Test
    void risingBidPressureIsPositiveOfiAndAllowsLongButNotShort() {
        Micro m = new Micro(Micro.Config.defaults());
        m.onBook(0, lvl(2000.00, 5), lvl(2000.01, 5));
        m.onBook(100, lvl(2000.00, 9), lvl(2000.01, 5)); // mais compra no bid
        m.onBook(200, lvl(2000.01, 4), lvl(2000.02, 2)); // bid sobe
        Micro.Snapshot s = m.snapshot(250, 200, List.of());
        assertTrue(s.ofi() > 0);
        assertTrue(s.micropriceEdgeBps() > 0);
        assertNull(m.gate(Side.LONG, s));
        assertEquals("ORDER_FLOW_AGAINST", m.gate(Side.SHORT, s));
    }

    @Test
    void staleOrWideBookBlocksEntries() {
        Micro m = new Micro(Micro.Config.defaults());
        m.onBook(0, lvl(2000, 5), lvl(2000.01, 1));
        m.onBook(100, lvl(2000, 9), lvl(2000.01, 1));
        assertEquals("MARKET_DATA_STALE", m.gate(Side.LONG, m.snapshot(10_000, 100, List.of())));
        Micro w = new Micro(Micro.Config.defaults());
        w.onBook(0, lvl(2000, 5), lvl(2002, 1));
        w.onBook(100, lvl(2000, 9), lvl(2002, 1));
        assertEquals("SPREAD_TOO_WIDE", w.gate(Side.LONG, w.snapshot(100, 100, List.of())));
    }
}
