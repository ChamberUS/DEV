package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class PaperBrokerTest {
    @Test
    void spotRoundTripChargesFeesBothWaysAndCannotShort() {
        PaperBroker b = new PaperBroker(250_000, 250_000);
        assertNull(b.open(1, Market.SPOT, Side.SHORT, 1, 2000, 2001, 2100, 1900, "x"));
        PaperBroker.Fill open = b.open(1, Market.SPOT, Side.LONG, 10, 2000, 2000, 1900, 2200, "x");
        assertNotNull(open);
        double px = 2000 * (1 + PaperBroker.SLIPPAGE_BPS / 10_000);
        assertEquals(250_000 - 10 * px * 1.001, b.account(Market.SPOT).cash, 1e-6);
        b.close(2, Market.SPOT, 2100, 2100, "TAKE_PROFIT");
        double out = 2100 * (1 - PaperBroker.SLIPPAGE_BPS / 10_000);
        assertEquals(250_000 - 10 * px * 1.001 + 10 * out * 0.999, b.account(Market.SPOT).cash, 1e-6);
        assertEquals(1, b.account(Market.SPOT).wins);
    }

    @Test
    void futuresShortProfitsWhenPriceFallsAndPaysFunding() {
        PaperBroker b = new PaperBroker(250_000, 250_000);
        b.open(1, Market.FUTURES, Side.SHORT, 10, 2000, 2000, 2100, 1800, "x");
        PaperBroker.Account a = b.account(Market.FUTURES);
        double entry = a.position.entry;
        assertEquals(250_000 - 10 * entry * 0.0005, a.equity(entry), 1e-6);
        b.applyFunding(2, 0.0001, 2000); // taxa positiva: vendido RECEBE
        assertEquals(10 * 2000 * 0.0001, a.funding, 1e-9);
        b.close(3, Market.FUTURES, 1900, 1900, "TAKE_PROFIT");
        double exit = 1900 * (1 + PaperBroker.SLIPPAGE_BPS / 10_000);
        assertEquals((entry - exit) * 10, a.realizedPnl, 1e-6);
        assertNull(a.position);
    }

    @Test
    void quantityIsRoundedToExchangeStepsAndBoundedByCash() {
        PaperBroker b = new PaperBroker(1_000, 1_000);
        assertNull(b.open(1, Market.FUTURES, Side.LONG, 10, 2000, 2000, 1900, 2200, "x"));
        PaperBroker.Fill f = b.open(1, Market.FUTURES, Side.LONG, 0.4567, 2000, 2000, 1900, 2200, "x");
        assertEquals(0.456, f.qty(), 1e-12);
    }

    @Test
    void riskSizingUsesTheStopDistance() {
        Risk r = Risk.defaults();
        // 0,5% de 250k = 1250 USD de risco; stop a 50 USD → 25 ETH, mas o teto de 90% (225k/2000 = 112,5) não limita
        assertEquals(25, r.quantity(250_000, 250_000, 2000, 50), 1e-9);
        assertEquals(250_000 * 0.9 / 2000, r.quantity(250_000, 250_000, 2000, 1), 1e-9);
    }
}
