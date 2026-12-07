package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.dex.ArbitrumQuoter;
import byx.service.ledger.EvmRpc;
import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** DEMO multimoedas: entra só comprado, pela cotação da DEX, respeita teto por operação, sai no stop e guarda o estado. Nada é enviado. */
class MultiDemoTest {
    final ObjectMapper json = new ObjectMapper();
    final Map<String, Double> prices = new HashMap<>();
    final Map<String, List<Bar>> bars = new HashMap<>();
    final List<URI> requested = new ArrayList<>();
    final List<Boolean> quoted = new ArrayList<>();
    boolean pricesDown;
    long now;

    @TempDir
    Path dir;

    final HttpGet http = uri -> {
        requested.add(uri);
        assertTrue(Allowlist.production().permits(uri), "only allowlisted routes: " + uri);
        ArrayNode a = json.createArrayNode();
        if (uri.equals(Allowlist.MULTI_PRICES)) {
            if (pricesDown) {
                return new HttpGet.Response(503, new byte[0], -1, -1);
            }
            a.addObject().put("symbol", "ETHUSDT").put("price", "1400");
            prices.forEach((k, v) -> a.addObject().put("symbol", k).put("price", String.valueOf(v)));
        } else {
            String sym = uri.getQuery().replaceAll(".*symbol=([A-Z]+).*", "$1");
            for (Bar b : bars.getOrDefault(sym, List.of())) {
                ArrayNode k = a.addArray();
                k.add(b.openMs()).add(String.valueOf(b.open())).add(String.valueOf(b.high())).add(String.valueOf(b.low())).add(String.valueOf(b.close()))
                        .add(String.valueOf(b.volume())).add(b.openMs() + BotEngine.BAR_MS - 1);
            }
        }
        return new HttpGet.Response(200, json.writeValueAsBytes(a), -1, -1);
    };

    /** Pool falsa: 0,3% de taxa sobre o preço da Binance; gás 100k × 0,01 gwei. */
    final MultiDemo.Quotes quotes = (c, buy, in) -> {
        quoted.add(buy);
        double px = prices.get(c.binance());
        BigInteger out = buy ? new BigDecimal(in).movePointLeft(6).multiply(BigDecimal.valueOf(0.997 / px)).movePointRight(c.decimals()).toBigInteger()
                : new BigDecimal(in).movePointLeft(c.decimals()).multiply(BigDecimal.valueOf(px * 0.997)).movePointRight(6).toBigInteger();
        return new ArbitrumQuoter.Quote(out, 100_000, BigInteger.valueOf(10_000_000));
    };

    MultiDemo demo() {
        return new MultiDemo(http, quotes, dir.resolve("multi.json"), () -> now, false);
    }

    void setUpTrend(String binance, List<Bar> b) {
        bars.put(binance, b);
        Bar last = b.get(b.size() - 1);
        prices.put(binance, last.close());
        now = last.openMs() + BotEngine.BAR_MS + 6_000;
    }

    ObjectNode status(MultiDemo d) {
        return d.status(json.createObjectNode());
    }

    JsonNode coin(ObjectNode s, String symbol) {
        for (JsonNode c : s.path("coins")) {
            if (c.path("symbol").asText().equals(symbol)) {
                return c;
            }
        }
        throw new AssertionError(symbol);
    }

    @Test
    void aLongSetupBuysAtTheDexQuoteWithinTheCapAndAStopSellsIt() {
        setUpTrend("ARBUSDT", BotFixtures.uptrendWithPullback());
        MultiDemo d = demo();
        assertTrue(d.running(), "starts by itself the first time");
        d.tick();
        ObjectNode s = status(d);
        JsonNode pos = coin(s, "ARB").path("position");
        assertFalse(pos.isMissingNode(), s.toString());
        assertTrue(pos.path("entryUsd").asDouble() <= MultiDemo.MAX_TRADE_USD, "at most US$ 5,000 per trade");
        assertTrue(pos.path("entryPx").asDouble() > prices.get("ARBUSDT"), "the DEX price includes the pool fee");
        assertEquals(List.of(true), quoted);
        JsonNode buy = s.path("fills").get(0);
        assertEquals("BUY", buy.path("action").asText());
        assertTrue(buy.path("gasUsd").asDouble() > 0);
        // o preço cai abaixo do stop: vende pela cotação da DEX no próximo ciclo
        prices.put("ARBUSDT", pos.path("stop").asDouble() * 0.99);
        now += 30_000;
        d.tick();
        s = status(d);
        assertTrue(coin(s, "ARB").path("position").isMissingNode());
        JsonNode sell = s.path("fills").get(0);
        assertEquals("SELL", sell.path("action").asText());
        assertEquals("STOP", sell.path("reason").asText());
        assertTrue(sell.path("pnl").asDouble() < 0);
        assertEquals(MultiDemo.START + sell.path("pnl").asDouble(), s.path("cash").asDouble(), 0.05, "cash = start + result (fees and gas included)");
        assertEquals(1, coin(s, "ARB").path("trades").asInt());
    }

    @Test
    void aShortSignalIsNeverTakenOnSpot() {
        setUpTrend("LINKUSDT", BotFixtures.mirror(BotFixtures.uptrendWithPullback()));
        MultiDemo d = demo();
        d.tick();
        ObjectNode s = status(d);
        assertTrue(coin(s, "LINK").path("position").isMissingNode());
        assertTrue(quoted.isEmpty(), "no quote, no trade");
    }

    @Test
    void withoutPricesItWaitsAndTheStateSurvivesARestart() {
        setUpTrend("ARBUSDT", BotFixtures.uptrendWithPullback());
        MultiDemo d = demo();
        d.tick();
        assertFalse(coin(status(d), "ARB").path("position").isMissingNode());
        MultiDemo again = demo();
        assertFalse(coin(status(again), "ARB").path("position").isMissingNode(), "position restored from the file");
        pricesDown = true;
        now += 10 * 60_000;
        again.tick();
        assertEquals("DATA_STALE", status(again).path("state").asText());
        again.stop();
        assertFalse(demo().running(), "a stopped DEMO stays stopped after a restart");
    }

    @Test
    void thePathQuoteIsReadOnlyAndRoutesThroughWeth() throws Exception {
        String[] sent = new String[1];
        EvmRpc.Transport fake = (uri, body) -> {
            JsonNode req;
            try {
                req = json.readTree(body);
            } catch (java.io.IOException e) {
                throw new EvmRpc.RpcException("BAD");
            }
            for (JsonNode r : req) {
                assertTrue(ArbitrumQuoter.METHODS.contains(r.path("method").asText()));
            }
            sent[0] = req.get(2).path("params").get(0).path("data").asText();
            String w = "0".repeat(63);
            return ("[{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":\"0xa4b1\"},{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"0x989680\"},{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":\"0x"
                    + w + "5" + w + "0" + w + "0" + w + "7" + "\"}]").getBytes(StandardCharsets.UTF_8);
        };
        MultiDemo.Coin link = MultiDemo.COINS.get(2);
        ArbitrumQuoter.Quote q = new ArbitrumQuoter(fake).quotePath(false, link.token(), link.fee(), BigInteger.TEN);
        assertEquals(BigInteger.valueOf(5), q.amountOut());
        assertTrue(sent[0].startsWith(ArbitrumQuoter.QUOTE_PATH_SELECTOR));
        assertTrue(sent[0].contains(link.token().substring(2) + "000bb8" + ArbitrumQuoter.WETH.substring(2) + "0001f4" + ArbitrumQuoter.USDC.substring(2)),
                "token →0.3%→ WETH →0.05%→ USDC");
        assertEquals(7, MultiDemo.COINS.size());
    }
}
