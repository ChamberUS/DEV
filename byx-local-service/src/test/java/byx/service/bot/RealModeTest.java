package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import byx.service.market.MarketView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Modo REAL com uma corretora FALSA: o motor só arma conectado, protege toda compra com stop na corretora e nunca vende duas vezes. */
class RealModeTest {
    @TempDir
    Path dir;

    private final ObjectMapper json = new ObjectMapper();
    private final List<Bar> history = BotFixtures.uptrendWithPullback();
    private final double lastClose = history.get(history.size() - 1).close();
    private long now = history.get(history.size() - 1).openMs() + BotEngine.BAR_MS + 60_000;
    private MarketView view = MarketView.idle(0);
    private double spotBid = Double.NaN;

    final class FakeVenue implements Venue {
        final List<String> calls = new ArrayList<>();
        boolean stopFilled;
        boolean failProtect;

        public Exec open(Market m, Side side, double qty, double bid, double ask) {
            calls.add("BUY " + m);
            return new Exec(qty * 0.999, ask, 0);
        }

        public Exec close(Market m, PaperBroker.Position p, double bid, double ask) {
            calls.add("SELL cancel=" + p.stopOrderId);
            return new Exec(p.qty, bid, 0);
        }

        public boolean real() {
            return true;
        }

        public void protect(PaperBroker.Position p) throws VenueException {
            if (failProtect) {
                throw new VenueException("BINANCE_-2010");
            }
            calls.add("STOP " + Math.round(p.stop));
            p.stopOrderId = 42;
        }

        public Exec stopFill(PaperBroker.Position p) {
            return stopFilled ? new Exec(p.qty, p.stop - 1, 0) : null;
        }
    }

    private final Clock clock = new Clock() {
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(java.time.ZoneId z) {
            return this;
        }

        public Instant instant() {
            return Instant.ofEpochMilli(now);
        }
    };

    private final HttpGet http = uri -> {
        StringBuilder sb = new StringBuilder();
        if (uri.equals(Allowlist.REST_KLINES_15M)) {
            sb.append('[');
            for (Bar b : history) {
                if (sb.length() > 1) {
                    sb.append(',');
                }
                sb.append(String.format(java.util.Locale.ROOT, "[%d,\"%f\",\"%f\",\"%f\",\"%f\",\"%f\",%d]", b.openMs(), b.open(), b.high(), b.low(), b.close(), b.volume(),
                        b.openMs() + BotEngine.BAR_MS - 1));
            }
            sb.append(']');
        } else {
            sb.append(String.format(java.util.Locale.ROOT, "{\"bidPrice\":\"%f\",\"askPrice\":\"%f\"}", spotBid, spotBid + 0.01));
        }
        return new HttpGet.Response(200, sb.toString().getBytes(StandardCharsets.UTF_8), 1, -1);
    };

    private BotEngine engine() {
        return new BotEngine(BotEngine.Mode.REAL, () -> view, new BotEngine.FeedLease() {
            public void acquire() {
            }

            public void release() {
            }
        }, http, dir.resolve("bot/real-state.json"), clock, false);
    }

    private void book(double bid, double bidQty, double ask, double askQty) {
        view = new MarketView(MarketView.Feed.LIVE, "ok", MarketView.BookState.LIVE, now, now, bid, bid, bid, 0.0001, null, List.of(new double[] {bid, bidQty}),
                List.of(new double[] {ask, askQty}), List.of(), List.of(), 1, 1, 1, 1, 1, 0, 0, 0, 0);
    }

    private JsonNode spot(BotEngine e) {
        JsonNode st = e.status(json.createObjectNode());
        assertEquals(1, st.path("accounts").size(), "REAL shows only the Spot wallet");
        return st.path("accounts").get(0);
    }

    private void enterLong(BotEngine e) {
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1);
        e.tick();
    }

    @Test
    void cannotStartOrArmWithoutAConnectedAccount() {
        BotEngine e = engine();
        assertThrows(IllegalStateException.class, () -> e.arm(100));
        assertThrows(IllegalStateException.class, e::start);
        assertFalse(e.running());
    }

    @Test
    void everyBuyGetsAnExchangeStopAndTheBudgetCapsTheSize() {
        BotEngine e = engine();
        FakeVenue v = new FakeVenue();
        e.attachVenue(v);
        e.arm(1_000);
        enterLong(e);
        assertEquals("BUY SPOT", v.calls.get(0));
        assertTrue(v.calls.get(1).startsWith("STOP "), v.calls.toString());
        JsonNode a = spot(e);
        assertEquals(1_000, a.path("startBalance").asDouble(), 1e-9);
        JsonNode p = a.path("position");
        double risk = (p.path("entry").asDouble() - p.path("stop").asDouble()) * p.path("qty").asDouble();
        assertTrue(risk <= 5.01, "0.5% of the 1,000 budget, got " + risk);
    }

    @Test
    void anExchangeStopFillIsBookedWithoutSellingAgain() {
        BotEngine e = engine();
        FakeVenue v = new FakeVenue();
        e.attachVenue(v);
        e.arm(1_000);
        enterLong(e);
        v.stopFilled = true;
        now += BotEngine.STOP_CHECK_MS + 1;
        e.tick();
        assertTrue(spot(e).path("position").isMissingNode());
        assertFalse(v.calls.stream().anyMatch(c -> c.startsWith("SELL")), v.calls.toString());
        assertEquals("STOP_LOSS", e.status(json.createObjectNode()).path("fills").get(0).path("reason").asText());
    }

    @Test
    void aPositionThatCannotBeProtectedIsClosedImmediately() {
        BotEngine e = engine();
        FakeVenue v = new FakeVenue();
        v.failProtect = true;
        e.attachVenue(v);
        e.arm(1_000);
        enterLong(e);
        assertTrue(spot(e).path("position").isMissingNode());
        assertEquals("PROTECTION_FAILED", e.status(json.createObjectNode()).path("fills").get(0).path("reason").asText());
    }

    @Test
    void killSwitchStopsAndSellsCancellingTheExchangeStop() {
        BotEngine e = engine();
        FakeVenue v = new FakeVenue();
        e.attachVenue(v);
        e.arm(1_000);
        enterLong(e);
        assertEquals(1, e.kill());
        assertFalse(e.running());
        assertEquals("SELL cancel=42", v.calls.get(v.calls.size() - 1));
        assertTrue(spot(e).path("position").isMissingNode());
        assertThrows(IllegalStateException.class, e::reset, "no demo reset on the real account");
    }

    @Test
    void dangerousKeysAreRefused() {
        ObjectMapper m = new ObjectMapper();
        assertEquals("WITHDRAWALS_ENABLED", RealAccount.dangerous(m.createObjectNode().put("enableWithdrawals", true).put("enableSpotAndMarginTrading", true)));
        assertEquals("TRANSFERS_ENABLED", RealAccount.dangerous(m.createObjectNode().put("enableWithdrawals", false).put("permitsUniversalTransfer", true)
                .put("enableSpotAndMarginTrading", true)));
        assertEquals("SPOT_TRADING_DISABLED", RealAccount.dangerous(m.createObjectNode().put("enableWithdrawals", false)));
        assertEquals(null, RealAccount.dangerous(m.createObjectNode().put("enableWithdrawals", false).put("enableSpotAndMarginTrading", true).put("enableFutures", true)));
    }

    @Test
    void realMoneyIsAlwaysSelectiveAndHasNoDemoAmountPerTrade() {
        BotEngine e = engine();
        assertEquals("SELECTIVE", e.pace());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> e.setPace("ACTIVE"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> e.setTradeUsd(1_000));
        assertEquals("SELECTIVE", e.pace());
    }
}
