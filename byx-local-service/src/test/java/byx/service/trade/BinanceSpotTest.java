package byx.service.trade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class BinanceSpotTest {
    record Sent(String method, URI uri, String key) {
    }

    private final List<Sent> sent = new ArrayList<>();
    private String reply = "{}";
    private int status = 200;
    private final byte[] secret = "s".repeat(64).getBytes(StandardCharsets.US_ASCII);
    private final BinanceSpot spot = new BinanceSpot((m, u, k) -> {
        sent.add(new Sent(m, u, k));
        return new SpotTransport.Response(status, reply.getBytes(StandardCharsets.UTF_8));
    }, new BinanceSpot.Credentials("k".repeat(64), secret), () -> 1_000_000L);
    private final BinanceSpot.Filters f = new BinanceSpot.Filters(0.0001, 0.0001, 0.01, 5);

    @Test
    void signedCallsCarryTheKeyHeaderAndAValidHmacOfTheQuery() throws Exception {
        reply = "{\"orderId\":7,\"status\":\"FILLED\",\"executedQty\":\"0.0500\",\"cummulativeQuoteQty\":\"70.00\",\"fills\":[{\"commission\":\"0.00005\",\"commissionAsset\":\"ETH\"}]}";
        BinanceSpot.Order o = spot.marketBuy(0.05009, f, "byxpilot-buy-1");
        Sent s = sent.get(0);
        assertEquals("POST", s.method());
        assertEquals("api.binance.com", s.uri().getHost());
        assertEquals("/api/v3/order", s.uri().getPath());
        assertEquals("k".repeat(64), s.key());
        String q = s.uri().getRawQuery();
        assertTrue(q.startsWith("symbol=ETHUSDT&side=BUY&type=MARKET&quantity=0.0500&"), q);
        String payload = q.substring(0, q.indexOf("&signature="));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        assertEquals(HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8))), q.substring(q.indexOf("&signature=") + 11));
        assertEquals(1400.0, o.avgPrice(), 1e-9);
        assertEquals(0.00005, o.commissionEth(), 1e-12);
    }

    @Test
    void publicCallsSendNoKeyAndUnknownRoutesAreRefused() throws Exception {
        reply = "{\"serverTime\":1000500}";
        spot.syncTime();
        assertNull(sent.get(0).key());
        assertEquals("ROUTE_NOT_ALLOWED", assertThrows(BinanceSpot.SpotException.class, () -> spot.call("POST", "/sapi/v1/capital/withdraw/apply", "")).code);
        assertEquals("ROUTE_NOT_ALLOWED", assertThrows(BinanceSpot.SpotException.class, () -> spot.call("GET", "/api/v3/openOrders", "")).code);
        assertEquals(1, sent.size(), "a refused route never reaches the network");
    }

    @Test
    void binanceErrorsSurfaceOnlyTheNumericCode() {
        status = 400;
        reply = "{\"code\":-2010,\"msg\":\"Account has insufficient balance\"}";
        assertEquals("BINANCE_-2010", assertThrows(BinanceSpot.SpotException.class, () -> spot.marketSell(1, f, "byxpilot-sell-1")).code);
    }

    @Test
    void quantitiesAndPricesFollowTheExchangeSteps() throws Exception {
        assertEquals("0.1234", BinanceSpot.qty(0.12349, f));
        assertEquals("1399.99", BinanceSpot.price(1399.999, f));
        assertEquals("QTY_BELOW_MINIMUM", assertThrows(BinanceSpot.SpotException.class, () -> BinanceSpot.qty(0.00001, f)).code);
    }

    @Test
    void filtersAreReadFromExchangeInfo() throws Exception {
        reply = "{\"symbols\":[{\"symbol\":\"ETHUSDT\",\"filters\":[{\"filterType\":\"PRICE_FILTER\",\"tickSize\":\"0.01\"},{\"filterType\":\"LOT_SIZE\",\"stepSize\":\"0.0001\",\"minQty\":\"0.0001\"},"
                + "{\"filterType\":\"NOTIONAL\",\"minNotional\":\"5.0\"}]}]}";
        BinanceSpot.Filters got = spot.filters();
        assertEquals(new BinanceSpot.Filters(0.0001, 0.0001, 0.01, 5.0), got);
        assertNull(sent.get(0).key());
    }
}
