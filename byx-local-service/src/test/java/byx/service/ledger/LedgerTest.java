package byx.service.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LedgerTest {
    static final String A = "0x00000000000000000000000000000000000000a1";
    static final String BYX = "byx1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnuuw3tc";
    static final ObjectMapper JSON = new ObjectMapper();

    /** Nó falso: responde ao lote com o chain id da rede e os saldos configurados; guarda todo pedido para inspeção. */
    static final class FakeNode implements EvmRpc.Transport {
        final Map<String, BigInteger> native_ = new HashMap<>(); // address -> wei (todas as redes)
        final Map<String, BigInteger> tokens = new HashMap<>(); // contract|address -> unidades
        final List<JsonNode> requests = new ArrayList<>();
        final List<URI> uris = new ArrayList<>();
        Long chainOverride;
        String fail;

        @Override
        public byte[] post(URI uri, byte[] body) throws EvmRpc.RpcException {
            if (fail != null) {
                throw new EvmRpc.RpcException(fail);
            }
            EvmNet net = null;
            for (EvmNet n : EvmNet.values()) {
                if (n.rpc.equals(uri)) {
                    net = n;
                }
            }
            if (net == null) {
                throw new EvmRpc.RpcException("NOT_ALLOWED");
            }
            uris.add(uri);
            try {
                JsonNode req = JSON.readTree(body);
                requests.add(req);
                ArrayNode out = JSON.createArrayNode();
                for (JsonNode c : req) {
                    ObjectNode r = out.addObject();
                    r.put("jsonrpc", "2.0");
                    r.put("id", c.path("id").asInt());
                    switch (c.path("method").asText()) {
                        case "eth_chainId" -> r.put("result", "0x" + Long.toHexString(chainOverride != null ? chainOverride : net.chainId));
                        case "eth_getBalance" -> r.put("result", "0x" + native_.getOrDefault(c.path("params").get(0).asText(), BigInteger.ZERO).toString(16));
                        case "eth_call" -> {
                            String to = c.path("params").get(0).path("to").asText();
                            String data = c.path("params").get(0).path("data").asText();
                            String addr = "0x" + data.substring(data.length() - 40);
                            String hex = tokens.getOrDefault(to + "|" + addr, BigInteger.ZERO).toString(16);
                            r.put("result", "0x" + "0".repeat(64 - hex.length()) + hex);
                        }
                        default -> r.putObject("error").put("code", -32601);
                    }
                }
                return JSON.writeValueAsBytes(out);
            } catch (java.io.IOException e) {
                throw new EvmRpc.RpcException("BAD");
            }
        }
    }

    static final class FakeByx implements Ledger.ByxBalances {
        boolean up;
        final Map<String, BigInteger> ubyx = new HashMap<>();

        public boolean available() {
            return up;
        }

        public Optional<BigInteger> ubyx(String address) {
            return Optional.ofNullable(ubyx.get(address));
        }
    }

    static final Ledger.Prices PRICES = new Ledger.Prices() {
        public double eth() {
            return 3000;
        }

        public double btc() {
            return 90000;
        }
    };

    static Ledger ledger(Path dir, FakeNode node, FakeByx byx, AtomicLong clock) {
        return new Ledger(dir, new EvmRpc(node), byx, PRICES, clock::get);
    }

    static BigInteger eth(String v) {
        return new java.math.BigDecimal(v).movePointRight(18).toBigIntegerExact();
    }

    @Test
    void theRpcAsksOnlyReadMethodsAndChecksTheChainId() throws Exception {
        FakeNode node = new FakeNode();
        node.native_.put(A, eth("1.5"));
        node.tokens.put("0xdac17f958d2ee523a2206206994597c13d831ec7|" + A, BigInteger.valueOf(250_000_000)); // 250 USDT
        var got = new EvmRpc(node).balances(EvmNet.ETHEREUM, List.of(A));
        assertEquals(eth("1.5"), got.get(A).get("ETH"));
        assertEquals(BigInteger.valueOf(250_000_000), got.get(A).get("USDT"));
        for (JsonNode c : node.requests.getFirst()) {
            assertTrue(EvmRpc.METHODS.contains(c.path("method").asText()), c.toString());
            if (c.path("method").asText().equals("eth_call")) {
                assertTrue(c.path("params").get(0).path("data").asText().startsWith(EvmRpc.BALANCE_OF), "only balanceOf");
            }
        }
        node.chainOverride = 56L; // um nó que responde por outra rede nunca tem saldo aceito
        assertEquals("NETWORK_MISMATCH", assertThrows(EvmRpc.RpcException.class, () -> new EvmRpc(node).balances(EvmNet.ETHEREUM, List.of(A))).code);
        assertEquals("BAD_ADDRESS", assertThrows(EvmRpc.RpcException.class, () -> new EvmRpc(node).balances(EvmNet.BASE, List.of("0xABC"))).code);
    }

    @Test
    void manyAddressesAreSplitIntoBoundedBatches() throws Exception {
        FakeNode node = new FakeNode();
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            many.add(String.format("0x%040x", i + 1));
        }
        var got = new EvmRpc(node).balances(EvmNet.ETHEREUM, many);
        assertEquals(10, got.size());
        assertTrue(node.requests.size() > 1);
        for (JsonNode r : node.requests) {
            assertTrue(r.size() <= EvmRpc.MAX_CALLS);
            assertEquals("eth_chainId", r.get(0).path("method").asText(), "every batch proves the network first");
        }
    }

    @Test
    void watchesAreValidatedAndTheListIsClosed(@TempDir Path dir) throws Exception {
        Ledger l = ledger(dir, new FakeNode(), new FakeByx(), new AtomicLong(1));
        assertEquals("BAD_ADDRESS", assertThrows(Ledger.LedgerException.class, () -> l.add("x", "TREASURY", "0x123")).code);
        assertEquals("BAD_ADDRESS", assertThrows(Ledger.LedgerException.class, () -> l.add("x", "TREASURY", "byx1notvalid")).code);
        assertEquals("BAD_GROUP", assertThrows(Ledger.LedgerException.class, () -> l.add("x", "OTHER", A)).code);
        assertEquals("BAD_LABEL", assertThrows(Ledger.LedgerException.class, () -> l.add("<script>", "TEAM", A)).code);
        Ledger.Watch w = l.add("Tesouraria", "TREASURY", A.toUpperCase().replace("0X", "0x"));
        assertEquals(A, w.address(), "EVM addresses are stored in lower case");
        assertEquals(Ledger.Kind.BYX, l.add("BYX", "TREASURY", BYX).kind());
        assertEquals("DUPLICATE", assertThrows(Ledger.LedgerException.class, () -> l.add("again", "BOT", A)).code);
        for (int i = 2; i < Ledger.MAX_WATCHES; i++) {
            l.add("w" + i, "TEAM", String.format("0x%040x", i + 100));
        }
        assertEquals("LIMIT", assertThrows(Ledger.LedgerException.class, () -> l.add("one more", "TEAM", String.format("0x%040x", 999))).code);
        l.close();
        Ledger again = ledger(dir, new FakeNode(), new FakeByx(), new AtomicLong(1));
        ObjectNode s = JSON.createObjectNode();
        again.status(s);
        assertEquals(Ledger.MAX_WATCHES, s.path("watches").size(), "the list survives a restart");
        again.remove(w.id());
        assertEquals("NOT_FOUND", assertThrows(Ledger.LedgerException.class, () -> again.remove(w.id())).code);
        again.close();
    }

    @Test
    void everyObservedChangeIsJournaledOnceAndSurvivesARestart(@TempDir Path dir) throws Exception {
        FakeNode node = new FakeNode();
        FakeByx byx = new FakeByx();
        AtomicLong clock = new AtomicLong(1_000);
        node.native_.put(A, eth("2"));
        node.tokens.put("0xaf88d065e77c8cc2239327c5edb3a432268e5831|" + A, BigInteger.valueOf(1_000_000_000)); // 1000 USDC na Arbitrum
        Ledger l = ledger(dir, node, byx, clock);
        Ledger.Watch w = l.add("Tesouraria", "TREASURY", A);
        l.refresh();
        ObjectNode h = JSON.createObjectNode();
        l.history(h, 20);
        // ETH nas 3 redes (o mesmo endereço vale em todas) + USDC na Arbitrum
        assertEquals(4, h.path("entries").size());
        h.path("entries").forEach(e -> assertEquals("OPENING", e.path("kind").asText()));
        l.refresh();
        h = JSON.createObjectNode();
        l.history(h, 20);
        assertEquals(4, h.path("entries").size(), "nothing changed, nothing is written");

        node.native_.put(A, eth("1.25"));
        clock.addAndGet(60_000);
        l.refresh();
        h = JSON.createObjectNode();
        l.history(h, 20);
        assertEquals(7, h.path("entries").size());
        JsonNode last = h.path("entries").get(0);
        assertEquals("CHANGE", last.path("kind").asText());
        assertEquals("-0.75", last.path("delta").asText());
        assertEquals("1.25", last.path("balance").asText());
        assertEquals("Tesouraria", last.path("wallet").asText());

        ObjectNode s = JSON.createObjectNode();
        l.status(s);
        assertTrue(s.path("readOnly").asBoolean());
        JsonNode watch = s.path("watches").get(0);
        assertEquals(w.id(), watch.path("id").asText());
        // 3 × 1.25 ETH × 3000 + 1000 USDC
        assertEquals(12_250.0, watch.path("usd").asDouble(), 1e-6);
        assertEquals(12_250.0, s.path("groups").path("TREASURY").asDouble(), 1e-6);
        assertEquals("OK", s.path("journal").path("integrity").asText());
        s.path("networks").forEach(n -> assertTrue(Map.of("ETHEREUM", "OK", "ARBITRUM", "OK", "BASE", "OK", "BYX", "IDLE").get(n.path("id").asText()).equals(n.path("state").asText()), n.toString()));
        l.close();

        Ledger again = ledger(dir, node, byx, clock);
        again.refresh();
        h = JSON.createObjectNode();
        again.history(h, 20);
        assertEquals(7, h.path("entries").size(), "a restart resumes from the journal and repeats nothing");
        again.close();
    }

    @Test
    void aNetworkThatFailsKeepsTheLastBalancesAndSaysSo(@TempDir Path dir) throws Exception {
        FakeNode node = new FakeNode();
        node.native_.put(A, eth("1"));
        Ledger l = ledger(dir, node, new FakeByx(), new AtomicLong(1));
        l.add("Bot", "BOT", A);
        l.refresh();
        node.fail = "RATE_LIMITED";
        l.refresh();
        ObjectNode s = JSON.createObjectNode();
        l.status(s);
        s.path("networks").forEach(n -> {
            if (!n.path("id").asText().equals("BYX")) {
                assertEquals("RATE_LIMITED", n.path("state").asText());
            }
        });
        assertEquals(9000.0, s.path("watches").get(0).path("usd").asDouble(), 1e-6, "last known balances stay");
        l.close();
    }

    @Test
    void theByxChainIsReadOnlyWhenTheAppHasANode(@TempDir Path dir) throws Exception {
        FakeByx byx = new FakeByx();
        byx.ubyx.put(BYX, BigInteger.valueOf(12_500_000)); // 12.5 BYX
        Ledger l = ledger(dir, new FakeNode(), byx, new AtomicLong(1));
        l.add("BYX treasury", "TREASURY", BYX);
        l.refresh();
        ObjectNode s = JSON.createObjectNode();
        l.status(s);
        assertEquals("UNAVAILABLE", byxState(s), "no node in this build: said plainly, nothing invented");
        assertEquals(0, s.path("watches").get(0).path("balances").size());
        byx.up = true;
        l.refresh();
        s = JSON.createObjectNode();
        l.status(s);
        assertEquals("OK", byxState(s));
        JsonNode row = s.path("watches").get(0).path("balances").get(0);
        assertEquals("BYX", row.get(0).asText());
        assertEquals("12.5", row.get(2).asText());
        assertTrue(row.get(3).isNull(), "BYX has no market price yet");
        assertFalse(s.path("watches").get(0).path("priced").asBoolean());
        l.close();
    }

    private static String byxState(ObjectNode s) {
        for (JsonNode n : s.path("networks")) {
            if (n.path("id").asText().equals("BYX")) {
                return n.path("state").asText();
            }
        }
        return null;
    }

    @Test
    void aTamperedJournalIsBrokenAndNeverWrittenAgain(@TempDir Path dir) throws Exception {
        FakeNode node = new FakeNode();
        node.native_.put(A, eth("1"));
        Ledger l = ledger(dir, node, new FakeByx(), new AtomicLong(1));
        l.add("T", "TREASURY", A);
        l.refresh();
        l.close();
        Path file = dir.resolve("journal.jsonl");
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, text.replaceFirst("\"balance\":\"1000000000000000000\"", "\"balance\":\"9000000000000000000\""));
        long before = Files.size(file);
        node.native_.put(A, eth("2"));
        Ledger again = ledger(dir, node, new FakeByx(), new AtomicLong(2));
        again.refresh();
        ObjectNode s = JSON.createObjectNode();
        again.status(s);
        assertEquals("BROKEN", s.path("journal").path("integrity").asText());
        assertEquals(before, Files.size(file), "a broken journal is never appended to");
        again.close();
    }

    @Test
    void theIpcNeedsASessionAndClosedFields(@TempDir Path dir) throws Exception {
        Ledger l = ledger(dir, new FakeNode(), new FakeByx(), new AtomicLong(1));
        LedgerIpc ipc = new LedgerIpc(null, l);
        ObjectNode resp = JSON.createObjectNode();
        ipc.handle(7, "ledger.status", JSON.readTree("{\"v\":1,\"id\":\"a\",\"op\":\"ledger.status\",\"session\":\"" + "x".repeat(43) + "\"}"), resp);
        assertEquals("AUTH_REQUIRED", resp.path("error").path("code").asText());
        resp = JSON.createObjectNode();
        ipc.handle(7, "ledger.status", JSON.readTree("{\"v\":1,\"id\":\"a\",\"op\":\"ledger.status\",\"session\":\"x\",\"extra\":\"1\"}"), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText());
        resp = JSON.createObjectNode();
        ipc.handle(7, "ledger.send", JSON.readTree("{\"v\":1,\"id\":\"a\",\"op\":\"ledger.send\",\"session\":\"x\"}"), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText());
        assertFalse(LedgerIpc.handles("ledger.send"));
        assertEquals(java.util.Set.of("ledger.status", "ledger.history", "ledger.refresh", "ledger.watchAdd", "ledger.watchRemove"), LedgerIpc.OPERATIONS,
                "phase 1 is read-only: no operation moves money");
        l.close();
    }
}
