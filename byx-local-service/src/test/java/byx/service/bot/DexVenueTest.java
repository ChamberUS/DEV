package byx.service.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.dex.ArbitrumQuoter;
import byx.service.ledger.EvmRpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DexVenueTest {
    private final ObjectMapper json = new ObjectMapper();
    /** amountOut da próxima cotação; null = a DEX não cota (erro no eth_call). */
    private BigInteger nextOut;
    private String lastData;

    static String word(BigInteger v) {
        String h = v.toString(16);
        return "0".repeat(64 - h.length()) + h;
    }

    private final EvmRpc.Transport fake = (uri, body) -> {
        try {
            JsonNode req = json.readTree(body);
            lastData = req.get(2).path("params").get(0).path("data").asText();
        } catch (java.io.IOException e) {
            throw new EvmRpc.RpcException("BAD");
        }
        String quote = nextOut == null ? "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":3,\"message\":\"execution reverted\"}}"
                : "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":\"0x" + word(nextOut) + word(BigInteger.ONE) + word(BigInteger.ONE) + word(BigInteger.valueOf(100_000)) + "\"}";
        return ("[{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":\"0xa4b1\"},{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"0x989680\"}," + quote + "]")
                .getBytes(StandardCharsets.UTF_8);
    };

    private static PaperBroker.Position longSpot(double qty, double entry) {
        PaperBroker.Position p = new PaperBroker.Position();
        p.side = Side.LONG;
        p.qty = qty;
        p.entry = entry;
        return p;
    }

    @Test
    void spotBuyAndSellUseTheRealDexQuoteAndPayGasComparedWithBinance() throws Exception {
        DexVenue v = new DexVenue(new ArbitrumQuoter(fake), () -> 42);
        // 1 ETH a 3000 na Binance: a DEX entrega 0,999 WETH por 3000 USDC → 3003,003 por ETH, 10 bps pior
        nextOut = new BigInteger("999000000000000000");
        Venue.Exec buy = v.open(Market.SPOT, Side.LONG, 1.0, 2999.99, 3000.0);
        assertTrue(lastData.startsWith(ArbitrumQuoter.QUOTE_SELECTOR), "QuoterV2 quoteExactInputSingle");
        assertTrue(lastData.contains(ArbitrumQuoter.USDC.substring(2) + "0".repeat(24) + ArbitrumQuoter.WETH.substring(2)), "USDC in, WETH out");
        assertEquals(0.999, buy.qty(), 1e-12);
        assertEquals(3003.003, buy.price(), 1e-3);
        // gás: (100 000 do quoter + 60 000) × 0,01 gwei × 1,5 = 2,4e-6 ETH × 3000 = US$ 0,0072
        assertEquals(0.0072, buy.feeUsd(), 1e-9);
        PaperBroker.Position p = longSpot(buy.qty(), buy.price());
        nextOut = BigInteger.valueOf(2_990_000_000L);
        Venue.Exec sell = v.close(Market.SPOT, p, 3000.0, 3000.01);
        assertEquals(2_990_000_000L / 0.999 / 1e6, sell.price(), 1e-6);
        ObjectNode st = json.createObjectNode();
        v.status(st);
        assertEquals(2, st.path("fills").asInt());
        assertEquals(0, st.path("fallbacks").asInt());
        assertEquals("SELL", st.path("last").path("side").asText());
        assertTrue(st.path("avgDiffBps").asDouble() > 0, "worse than Binance is positive");
        assertEquals(0.0144, st.path("gasUsd").asDouble(), 1e-9);
    }

    @Test
    void noQuoteBlocksAnEntryButNeverTrapsAnExitAndFuturesStaySimulated() throws Exception {
        DexVenue v = new DexVenue(new ArbitrumQuoter(fake), () -> 42);
        nextOut = null;
        Venue.VenueException e = assertThrows(Venue.VenueException.class, () -> v.open(Market.SPOT, Side.LONG, 1.0, 2999.99, 3000.0));
        assertEquals("DEX_NO_QUOTE", e.code);
        PaperBroker.Position p = longSpot(1.0, 3000);
        Venue.Exec out = v.close(Market.SPOT, p, 3000.0, 3000.01);
        assertEquals(Venue.PAPER.close(Market.SPOT, p, 3000.0, 3000.01), out, "falls back to the simulated Binance exit");
        lastData = null;
        Venue.Exec fut = v.open(Market.FUTURES, Side.SHORT, 1.0, 2999.99, 3000.0);
        assertEquals(Venue.PAPER.open(Market.FUTURES, Side.SHORT, 1.0, 2999.99, 3000.0), fut);
        assertEquals(null, lastData, "futures never ask the DEX");
        ObjectNode st = json.createObjectNode();
        v.status(st);
        assertEquals(1, st.path("fallbacks").asInt());
        assertEquals("NO_QUOTE", st.path("lastError").asText());
    }

    @Test
    void theQuoterRefusesAnotherChain() {
        ArbitrumQuoter q = new ArbitrumQuoter((uri, body) -> "[{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":\"0x1\"},{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"0x1\"},{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":\"0x\"}]"
                .getBytes(StandardCharsets.UTF_8));
        EvmRpc.RpcException e = assertThrows(EvmRpc.RpcException.class, () -> q.quote(true, BigInteger.TEN));
        assertEquals("NETWORK_MISMATCH", e.code);
    }
}
