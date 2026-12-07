package byx.service.dextrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.secrets.SecretBytes;
import byx.service.secrets.SecretId;
import byx.service.secrets.SecretStatus;
import byx.service.secrets.SecretStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fase 4b-1: a carteira REAL tem chave própria, teto em dólar, Touch ID para mudar a devolução e envio de teste antes de devolver tudo. */
class DexRealAccountTest {
    static final String BACK = "0x1f18991fab226906bfdc46321ad4f3683aee5586";

    static final class MapStore implements SecretStore {
        final Map<SecretId, byte[]> items = new HashMap<>();

        public SecretStatus status() {
            return SecretStatus.SECURE_STORAGE_AVAILABLE;
        }

        public void write(SecretId id, SecretBytes v) {
            items.put(id, v.copyBytes());
        }

        public boolean update(SecretId id, SecretBytes v) {
            return items.replace(id, v.copyBytes()) != null;
        }

        public Optional<SecretBytes> read(SecretId id) {
            byte[] b = items.get(id);
            return b == null ? Optional.empty() : Optional.of(SecretBytes.copyOf(b));
        }

        public boolean delete(SecretId id) {
            return items.remove(id) != null;
        }
    }

    @TempDir
    Path dir;

    DexTestAccount account(DexNet net, MapStore store, DexTradeTest.FakeNode node, DexConfirm confirm) {
        node.chainId = net.chainId;
        DexRpc rpc = new DexRpc(net, node);
        return new DexTestAccount(net, confirm, store, key -> new DexWallet(rpc, key, System::currentTimeMillis, ms -> { }), dir.resolve(net.wire + ".json"),
                System::currentTimeMillis);
    }

    static ObjectNode settle(DexTestAccount a) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            ObjectNode s = new ObjectMapper().createObjectNode();
            a.status(s);
            if (!s.has("job")) {
                return s;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("job did not finish");
    }

    @Test
    void eachNetworkHasItsOwnKey() throws Exception {
        MapStore store = new MapStore();
        DexTestAccount test = account(DexNet.ARBITRUM_SEPOLIA, store, new DexTradeTest.FakeNode(), s -> { });
        DexTestAccount real = account(DexNet.ARBITRUM_ONE, store, new DexTradeTest.FakeNode(), s -> { });
        test.create();
        real.create();
        assertEquals(java.util.Set.of(SecretId.DEX_TESTNET_BOT_KEY, SecretId.DEX_MAINNET_BOT_KEY), store.items.keySet());
        assertFalse(java.util.Arrays.equals(store.items.get(SecretId.DEX_TESTNET_BOT_KEY), store.items.get(SecretId.DEX_MAINNET_BOT_KEY)));
        ObjectNode t = settle(test);
        ObjectNode r = settle(real);
        assertNotEquals(t.path("address").asText(), r.path("address").asText());
        assertTrue(r.path("real").asBoolean() && !t.path("real").asBoolean());
        assertEquals("10", r.path("limits").path("usdPerAction").asText());
        assertEquals(30, r.path("limits").path("slippageBps").asInt());
    }

    @Test
    void onTheRealNetworkTheReturnAddressNeedsTouchIdAndATestSend() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        boolean[] allow = {false};
        DexTradeTest.FakeNode node = new DexTradeTest.FakeNode();
        DexTestAccount real = account(DexNet.ARBITRUM_ONE, new MapStore(), node, s -> {
            asked.incrementAndGet();
            assertTrue(s.contains("REAL") && (s.contains("0x1f1899...ee5586") || s.contains("0xababab...ababab")), "Touch ID shows the address: " + s);
            if (!allow[0]) {
                throw new DexTestAccount.DexException("TOUCH_ID_REFUSED");
            }
        });
        real.create();
        real.setReturn(BACK);
        ObjectNode s = settle(real);
        assertFalse(s.has("returnAddress"), "refused Touch ID changes nothing");
        assertEquals("TOUCH_ID_REFUSED", s.path("journal").get(0).path("error").asText());
        allow[0] = true;
        real.setReturn(BACK);
        s = settle(real);
        assertEquals(BACK, s.path("returnAddress").asText());
        assertFalse(s.path("returnTested").asBoolean());
        assertEquals(2, asked.get());
        assertEquals("RETURN_NOT_TESTED", assertThrows(DexTestAccount.DexException.class, real::returnAll).code);
        assertTrue(node.sentTo.isEmpty(), "nothing sent yet");
        real.testReturn();
        s = settle(real);
        assertTrue(s.path("returnTested").asBoolean(), s.toString());
        assertEquals("TEST_RETURN", s.path("journal").get(0).path("kind").asText());
        // trocar o endereço de novo exige outro teste
        real.setReturn("0x" + "ab".repeat(20));
        assertFalse(settle(real).path("returnTested").asBoolean());
    }

    @Test
    void theTestNetworkKeepsTheOldBehaviour() throws Exception {
        DexTestAccount test = account(DexNet.ARBITRUM_SEPOLIA, new MapStore(), new DexTradeTest.FakeNode(), s -> {
            throw new AssertionError("no Touch ID on the test network");
        });
        test.create();
        test.setReturn(BACK);
        assertEquals(BACK, settle(test).path("returnAddress").asText());
        test.returnAll();
        assertFalse(settle(test).path("journal").get(0).has("error"));
    }

    @Test
    void onTheRealNetworkDollarLimitsStopTheActionBeforeAnythingIsSent() throws Exception {
        DexTradeTest.FakeNode node = new DexTradeTest.FakeNode();
        DexTestAccount real = account(DexNet.ARBITRUM_ONE, new MapStore(), node, s -> { });
        real.create();
        assertEquals("OVER_LIMIT", assertThrows(DexTestAccount.DexException.class, () -> real.trade("BUY", "10.01")).code);
        // a pool falsa cota 0,0004 "USDC-unidades" altíssimo: vender WETH passa de US$ 10
        node.weth = new java.math.BigInteger("1000000000000000");
        real.trade("SELL", "0.001");
        assertEquals("OVER_LIMIT_USD", settle(real).path("journal").get(0).path("error").asText());
        // comprar 10 USDC cabe por ação, mas a carteira (ETH + WETH cotados) passa de US$ 55
        node.usdc = java.math.BigInteger.valueOf(10_000_000);
        real.trade("BUY", "10");
        assertEquals("OVER_BUDGET", settle(real).path("journal").get(0).path("error").asText());
        real.wrap("0.001");
        assertEquals("OVER_LIMIT_USD", settle(real).path("journal").get(0).path("error").asText());
        assertTrue(node.sentTo.isEmpty(), "nothing was sent");
    }
}
