package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import byx.service.market.MarketView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BotEngineTest {
    @TempDir
    Path dir;

    private final ObjectMapper json = new ObjectMapper();
    private final List<Bar> history = BotFixtures.uptrendWithPullback();
    private final double lastClose = history.get(history.size() - 1).close();
    private long now = history.get(history.size() - 1).openMs() + BotEngine.BAR_MS + 60_000;
    private MarketView view = MarketView.idle(0);
    private double spotBid = Double.NaN;
    private final List<URI> requested = new ArrayList<>();
    private final AtomicInteger leases = new AtomicInteger();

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
        requested.add(uri);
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
            // vela em formação: o motor deve ignorar
            sb.append(String.format(java.util.Locale.ROOT, ",[%d,\"1\",\"1\",\"1\",\"1\",\"1\",%d]]", now - 60_000, now + BotEngine.BAR_MS));
        } else if (uri.equals(Allowlist.SPOT_BOOK_TICKER)) {
            sb.append(String.format(java.util.Locale.ROOT, "{\"symbol\":\"ETHUSDT\",\"bidPrice\":\"%f\",\"bidQty\":\"1\",\"askPrice\":\"%f\",\"askQty\":\"1\"}", spotBid, spotBid + 0.01));
        }
        return new HttpGet.Response(200, sb.toString().getBytes(StandardCharsets.UTF_8), 1, -1);
    };

    private BotEngine engine() {
        return new BotEngine(() -> view, new BotEngine.FeedLease() {
            public void acquire() {
                leases.incrementAndGet();
            }

            public void release() {
                leases.decrementAndGet();
            }
        }, http, dir.resolve("bot/demo-state.json"), clock, false);
    }

    private double funding = 0.0001;

    private void book(double bid, double bidQty, double ask, double askQty) {
        view = new MarketView(MarketView.Feed.LIVE, "ok", MarketView.BookState.LIVE, now, now, bid, bid, bid, funding, null, List.of(new double[] {bid, bidQty}),
                List.of(new double[] {ask, askQty}), List.of(), List.of(), 1, 1, 1, 1, 1, 0, 0, 0, 0);
    }

    private JsonNode status(BotEngine e) {
        return e.status(json.createObjectNode());
    }

    private JsonNode account(JsonNode st, String market) {
        for (JsonNode a : st.path("accounts")) {
            if (a.path("market").asText().equals(market)) {
                return a;
            }
        }
        throw new AssertionError(market);
    }

    @Test
    void demoStartsWithHalfAMillionSplitBetweenSpotAndFutures() {
        JsonNode st = status(engine());
        assertEquals(500_000, st.path("total").path("startBalance").asDouble(), 1e-9);
        assertEquals(250_000, account(st, "SPOT").path("cash").asDouble(), 1e-9);
        assertEquals(250_000, account(st, "FUTURES").path("cash").asDouble(), 1e-9);
        assertEquals("DEMO", st.path("mode").asText());
        assertFalse(st.path("running").asBoolean());
    }

    @Test
    void setupEntersOnlyWhenOrderFlowAgreesThenStopLossClosesBothMarkets() {
        BotEngine e = engine();
        e.start();
        assertEquals(1, leases.get());
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick(); // histórico carregado → SETUP_LONG pendente; ainda sem fluxo medido
        JsonNode st = status(e);
        assertEquals("SETUP_LONG", st.path("signal").path("reason").asText());
        assertEquals("LONG", st.path("signal").path("pending").path("side").asText());
        assertTrue(requested.contains(Allowlist.REST_KLINES_15M));

        now += 250;
        book(lastClose, 2, lastClose + 0.01, 9); // pressão VENDEDORA: não entra
        e.tick();
        assertEquals("ORDER_FLOW_AGAINST", status(e).path("signal").path("entryGate").asText());
        assertTrue(account(status(e), "FUTURES").path("position").isMissingNode());

        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1); // bid sobe com volume: fluxo comprador
        e.tick();
        st = status(e);
        JsonNode fut = account(st, "FUTURES").path("position");
        JsonNode spot = account(st, "SPOT").path("position");
        assertEquals("LONG", fut.path("side").asText());
        assertEquals("LONG", spot.path("side").asText());
        double stop = fut.path("stop").asDouble();
        assertTrue(stop < lastClose);
        // risco ≈ 0,5% da carteira de 250k
        double riskUsd = (fut.path("entry").asDouble() - stop) * fut.path("qty").asDouble();
        assertEquals(1_250, riskUsd, 5);

        now += 1_000;
        spotBid = stop - 5;
        e.pollSpot();
        book(stop - 5, 3, stop - 4.99, 3);
        e.tick();
        st = status(e);
        assertTrue(account(st, "FUTURES").path("position").isMissingNode());
        assertTrue(account(st, "SPOT").path("position").isMissingNode());
        assertEquals("STOP_LOSS", st.path("fills").get(0).path("reason").asText());
        assertTrue(account(st, "FUTURES").path("cooldownUntilMs").asLong() > now);
        assertTrue(st.path("total").path("pnl").asDouble() < 0);
    }

    @Test
    void journalTellsWhatTheBotThoughtAndDidNewestFirst() {
        BotEngine e = engine();
        e.start();
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        now += 250;
        book(lastClose, 2, lastClose + 0.01, 9);
        e.tick();
        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1);
        e.tick();
        JsonNode ev = status(e).path("events");
        List<String> seen = new ArrayList<>();
        for (JsonNode x : ev) {
            seen.add(x.path("kind").asText() + ":" + x.path("code").asText());
        }
        assertTrue(seen.contains("STATE:STARTED"), seen.toString());
        assertTrue(seen.contains("SETUP:SETUP_LONG"), seen.toString());
        assertTrue(seen.contains("WAIT:ORDER_FLOW_AGAINST"), seen.toString());
        assertTrue(seen.contains("OPEN:PULLBACK_LONG") || seen.stream().anyMatch(x -> x.startsWith("OPEN:")), seen.toString());
        assertTrue(ev.get(0).path("timeMs").asLong() >= ev.get(ev.size() - 1).path("timeMs").asLong(), "newest first");
        int before = ev.size();
        now += 250;
        e.tick(); // nada mudou: nenhum evento novo
        assertEquals(before, status(e).path("events").size());
        e.stop();
        assertEquals("STATE:STOPPED", status(e).path("events").get(0).path("kind").asText() + ":" + status(e).path("events").get(0).path("code").asText());
    }

    @Test
    void stateSurvivesARestartAndResumesTheDemo() {
        BotEngine e = engine();
        e.start();
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1);
        e.tick();
        e.close(); // serviço parando com o DEMO ligado
        assertEquals(0, leases.get());

        BotEngine again = engine();
        JsonNode st = status(again);
        assertTrue(st.path("running").asBoolean(), "remembers it was on");
        assertEquals("LONG", account(st, "FUTURES").path("position").path("side").asText());
        again.resumeIfRunning();
        assertEquals(1, leases.get());
        again.stop();
        again.reset();
        st = status(again);
        assertEquals(500_000, st.path("total").path("equity").asDouble(), 1e-6);
        assertEquals(0, st.path("fills").size());
    }

    @Test
    void oneMinuteCandlesCloseFifteenMinuteBarsAndAGapReloadsHistory() {
        BotEngine e = engine();
        e.start();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        int before = status(e).path("barsLoaded").asInt();
        long next = history.get(history.size() - 1).openMs() + BotEngine.BAR_MS;
        List<MarketView.Candle> minutes = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            minutes.add(new MarketView.Candle(next + i * 60_000L, lastClose, lastClose + 1, lastClose - 1, lastClose, 10));
        }
        e.absorb(minutes, now);
        assertEquals(before + 1, status(e).path("barsLoaded").asInt());
        // pula um intervalo inteiro: o motor pede o histórico oficial de novo
        List<MarketView.Candle> gap = List.of(new MarketView.Candle(next + 3 * BotEngine.BAR_MS, 1, 1, 1, 1, 1));
        int calls = requested.size();
        e.absorb(gap, now);
        e.tick();
        assertTrue(requested.size() > calls);
        assertNotNull(status(e).path("signal").path("regime").asText());
    }

    @Test
    void extremeFundingHypeKeepsTheBotOutEvenWithAgreeingFlow() {
        funding = 0.0015; // comprados lotados: hype extremo
        BotEngine e = engine();
        e.start();
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1);
        e.tick();
        JsonNode st = status(e);
        assertEquals("EXTREME", st.path("hype").path("level").asText());
        assertEquals("HYPE_EXTREME", st.path("signal").path("entryGate").asText());
        assertTrue(account(st, "FUTURES").path("position").isMissingNode());
        assertTrue(account(st, "SPOT").path("position").isMissingNode());
        assertEquals("LONG", st.path("signal").path("pending").path("side").asText(), "setup waits, it is not consumed");
    }

    @Test
    void demoSettingsChooseTheAmountPerTradeAndThePaceAndSurviveARestart() {
        BotEngine e = engine();
        assertEquals("ACTIVE", status(e).path("pace").asText(), "the demo starts active");
        e.setTradeUsd(10_000);
        e.setPace("SELECTIVE");
        e.start();
        spotBid = lastClose;
        e.pollSpot();
        book(lastClose, 5, lastClose + 0.01, 5);
        e.tick();
        now += 250;
        book(lastClose + 0.01, 9, lastClose + 0.02, 1);
        e.tick();
        JsonNode fut = account(status(e), "FUTURES").path("position");
        assertEquals("LONG", fut.path("side").asText());
        // o valor escolhido decide o tamanho (o guarda de hype pode reduzir, nunca aumentar)
        double notional = fut.path("qty").asDouble() * fut.path("entry").asDouble();
        assertTrue(notional <= 10_000.01 && notional >= 4_999, "notional " + notional);
        e.close();
        BotEngine again = engine();
        JsonNode st = status(again);
        assertEquals(10_000, st.path("tradeUsd").asDouble(), 1e-9);
        assertEquals("SELECTIVE", st.path("pace").asText());
        again.setTradeUsd(0);
        assertEquals(0, status(again).path("tradeUsd").asDouble(), 1e-9);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> again.setPace("TURBO"));
    }

    @Test
    void demoVenueChoosesTheArbitrumDexOnlyWhenOfferedAndSurvivesRestartAndReset() {
        BotEngine e = engine();
        assertEquals("BINANCE", status(e).path("venue").asText(), "default stays the Binance simulation");
        assertFalse(status(e).path("dexAvailable").asBoolean());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> e.setVenue("ARBITRUM_DEX"), "no DEX offered");
        byx.service.dex.ArbitrumQuoter q = new byx.service.dex.ArbitrumQuoter((uri, body) -> {
            throw new byx.service.ledger.EvmRpc.RpcException("OFFLINE");
        });
        e.offerDex(q);
        e.setVenue("ARBITRUM_DEX");
        JsonNode st = status(e);
        assertEquals("ARBITRUM_DEX", st.path("venue").asText());
        assertEquals("ARBITRUM", st.path("dex").path("network").asText());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> e.setVenue("MOON"));
        e.close();
        BotEngine again = engine();
        assertEquals("ARBITRUM_DEX", again.venue(), "the choice is saved");
        assertTrue(status(again).path("dex").isMissingNode(), "not active until the DEX is offered again");
        again.offerDex(q);
        assertEquals("ARBITRUM", status(again).path("dex").path("network").asText());
        again.reset();
        assertEquals("ARBITRUM", status(again).path("dex").path("network").asText(), "a reset keeps the venue");
        again.setVenue("BINANCE");
        assertTrue(status(again).path("dex").isMissingNode());
    }
}
