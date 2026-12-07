package byx.service.dextrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Fase 4a: chave, assinatura, RLP, chamadas e o que a carteira do bot pode (e não pode) enviar. */
class DexTradeTest {
    static final byte[] HARDHAT0 = Evm.unhex("ac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80");

    @Test
    void theKeyGivesTheKnownAddressAndSignaturesRecoverToIt() {
        Evm.Key k = new Evm.Key(HARDHAT0);
        assertEquals("0xf39fd6e51aad88f6f4ce6ab8827279cfffb92266", k.address);
        byte[] h = Evm.keccak("byx".getBytes());
        Evm.Key.Sig s = k.sign(h);
        assertTrue(s.s().compareTo(Evm.HALF_N) <= 0, "low s");
        assertEquals(k.address, Evm.recover(h, s.r(), s.s(), s.recId()));
        assertEquals(s, k.sign(h), "RFC 6979: deterministic");
        assertFalse(k.toString().contains("ac0974"), "the key never prints");
        assertThrows(IllegalArgumentException.class, () -> new Evm.Key(new byte[32]));
    }

    @Test
    void keccakAndSelectorsMatchTheKnownValues() {
        assertEquals("0xc5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470", Evm.hex(Evm.keccak(new byte[0])));
        assertEquals("a9059cbb", DexWallet.SEL_TRANSFER);
        assertEquals("095ea7b3", DexWallet.SEL_APPROVE);
        assertEquals("70a08231", DexWallet.SEL_BALANCE_OF);
        assertEquals("dd62ed3e", DexWallet.SEL_ALLOWANCE);
        assertEquals("d0e30db0", DexWallet.SEL_DEPOSIT);
        assertEquals("2e1a7d4d", DexWallet.SEL_WITHDRAW);
        assertEquals("c6a5026a", DexWallet.SEL_QUOTE);
        assertEquals("04e45aaf", DexWallet.SEL_EXACT_IN);
        assertEquals("5ae401dc", DexWallet.SEL_MULTICALL);
    }

    @Test
    void rlpAndTheEip1559EnvelopeFollowTheSpec() {
        assertEquals("0x80", Evm.hex(Evm.rlp(BigInteger.ZERO)));
        assertEquals("0x0f", Evm.hex(Evm.rlp(BigInteger.valueOf(15))));
        assertEquals("0x820400", Evm.hex(Evm.rlp(BigInteger.valueOf(1024))));
        assertEquals("0xc0", Evm.hex(Evm.rlp(List.of())));
        assertEquals("0x83646f67", Evm.hex(Evm.rlp("dog".getBytes())));
        assertEquals("0xc88363617483646f67", Evm.hex(Evm.rlp(List.of("cat".getBytes(), "dog".getBytes()))));
        byte[] long56 = new byte[56];
        assertEquals("b838", Evm.hex(Evm.rlp(long56)).substring(2, 6));
        Evm.Key k = new Evm.Key(HARDHAT0);
        Evm.Tx t = new Evm.Tx(421614, BigInteger.ZERO, BigInteger.ZERO, BigInteger.valueOf(200_000_000), BigInteger.valueOf(21_000),
                "0x7c04a1f179b6b887a346a935c1191655eed67497", BigInteger.TEN, new byte[0]);
        byte[] raw = t.signed(k);
        assertEquals(0x02, raw[0]);
        // o signatário recuperado do hash de assinatura é a própria chave (o nó fará o mesmo)
        byte[] body = java.util.Arrays.copyOfRange(raw, 1, raw.length);
        int n = body.length;
        byte[] r = java.util.Arrays.copyOfRange(body, n - 66, n - 33);
        byte[] s = java.util.Arrays.copyOfRange(body, n - 32, n);
        assertEquals((byte) 0xa0, r[0]);
        int recId = body[n - 67] == (byte) 0x80 ? 0 : body[n - 67];
        assertEquals(k.address, Evm.recover(t.signingHash(), new BigInteger(1, java.util.Arrays.copyOfRange(r, 1, 33)), new BigInteger(1, s), recId));
    }

    @Test
    void theSwapCallAlwaysPaysTheWalletItselfAndCarriesADeadlineAndAMinimum() {
        DexNet n = DexNet.ARBITRUM_SEPOLIA;
        String me = "0xf39fd6e51aad88f6f4ce6ab8827279cfffb92266";
        String d = DexWallet.swapCalldata(n, true, BigInteger.valueOf(1_000_000), BigInteger.valueOf(390_000_000_000_000L), me, 1_800_000_000L);
        assertTrue(d.startsWith("0x5ae401dc" + Evm.word(BigInteger.valueOf(1_800_000_000L)) + Evm.word(BigInteger.valueOf(0x40)) + Evm.word(BigInteger.ONE)));
        String inner = d.substring(2 + 8 + 64 * 5);
        assertTrue(inner.startsWith("04e45aaf" + Evm.word(n.usdc) + Evm.word(n.weth) + Evm.word(BigInteger.valueOf(500)) + Evm.word(me)));
        assertEquals(0, (d.length() - 2 - 8) % 64, "ABI words are whole");
        assertEquals(Evm.word(BigInteger.valueOf(228)), d.substring(2 + 8 + 64 * 4, 2 + 8 + 64 * 5), "inner call length");
    }

    // ---- fluxo com nó roteirizado ----------------------------------------------------------------------------------------------------------

    /** Nó falso: responde por método; registra cada envio bruto para conferir destino e dados. */
    static final class FakeNode implements DexRpc.Transport {
        final ObjectMapper json = new ObjectMapper();
        final List<JsonNode> requests = new ArrayList<>();
        final List<String> sentTo = new ArrayList<>();
        BigInteger usdc = BigInteger.valueOf(3_000_000);
        BigInteger weth = BigInteger.ZERO;
        BigInteger allowance = BigInteger.ZERO;
        boolean revertSwap;
        long chainId = 421614;

        @Override
        public byte[] post(java.net.URI uri, byte[] body) {
            try {
                JsonNode r = json.readTree(body);
                requests.add(r);
                String m = r.path("method").asText();
                Object result = switch (m) {
                    case "eth_chainId" -> "0x" + Long.toHexString(chainId);
                    case "eth_getBalance" -> "0x2386f26fc10000";
                    case "eth_getTransactionCount" -> "0x5";
                    case "eth_gasPrice" -> "0x5f5e100";
                    case "eth_estimateGas" -> {
                        String to = r.path("params").get(0).path("to").asText();
                        if (revertSwap && to.equals(DexNet.ARBITRUM_SEPOLIA.router)) {
                            yield null;
                        }
                        yield "0x30d40";
                    }
                    case "eth_sendRawTransaction" -> {
                        sentTo.add(m);
                        // após a troca, o saldo de WETH sobe
                        weth = weth.add(BigInteger.valueOf(390_000_000_000_000L));
                        yield "0x" + "ab".repeat(32);
                    }
                    case "eth_getTransactionReceipt" -> json.createObjectNode().put("status", "0x1");
                    case "eth_call" -> {
                        String to = r.path("params").get(0).path("to").asText();
                        String data = r.path("params").get(0).path("data").asText();
                        BigInteger v = data.startsWith("0x" + DexWallet.SEL_QUOTE) ? BigInteger.valueOf(400_000_000_000_000L)
                                : data.startsWith("0x" + DexWallet.SEL_ALLOWANCE) ? allowance
                                : to.equals(DexNet.ARBITRUM_SEPOLIA.usdc) || to.equals(DexNet.ARBITRUM_ONE.usdc) ? usdc : weth;
                        yield "0x" + Evm.word(v);
                    }
                    default -> throw new IllegalStateException(m);
                };
                if (result == null) {
                    return json.writeValueAsBytes(json.createObjectNode().set("error", json.createObjectNode().put("message", "execution reverted: Too little received")));
                }
                var o = json.createObjectNode();
                if (result instanceof JsonNode n) o.set("result", n); else o.put("result", (String) result);
                return json.writeValueAsBytes(o);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        List<JsonNode> sends() {
            return requests.stream().filter(r -> r.path("method").asText().equals("eth_estimateGas")).toList();
        }
    }

    DexWallet wallet(FakeNode node) {
        return new DexWallet(new DexRpc(DexNet.ARBITRUM_SEPOLIA, node), new Evm.Key(HARDHAT0), () -> 1_000_000L, ms -> { });
    }

    @Test
    void aBuyApprovesTheRouterForTheExactAmountThenSwapsWithTheMinimum() throws Exception {
        FakeNode node = new FakeNode();
        DexWallet.Swap s = wallet(node).swap(true, BigInteger.valueOf(1_000_000));
        List<JsonNode> sends = node.sends();
        assertEquals(2, sends.size(), "approve + swap");
        JsonNode approve = sends.get(0).path("params").get(0);
        assertEquals(DexNet.ARBITRUM_SEPOLIA.usdc, approve.path("to").asText());
        assertEquals("0x095ea7b3" + Evm.word(DexNet.ARBITRUM_SEPOLIA.router) + Evm.word(BigInteger.valueOf(1_000_000)), approve.path("data").asText());
        assertEquals(DexNet.ARBITRUM_SEPOLIA.router, sends.get(1).path("params").get(0).path("to").asText());
        assertEquals(BigInteger.valueOf(396_000_000_000_000L), s.minOut(), "quote − 1%");
        assertTrue(sends.get(1).path("params").get(0).path("data").asText().contains(Evm.word(s.minOut())));
        assertEquals(BigInteger.valueOf(780_000_000_000_000L), s.out().add(BigInteger.valueOf(390_000_000_000_000L)), "out = balance delta of the swap tx");
    }

    @Test
    void aSwapTheNetworkWouldRefuseIsNeverSigned() {
        FakeNode node = new FakeNode();
        node.allowance = BigInteger.TEN.pow(12);
        node.revertSwap = true;
        DexWallet.WalletException e = assertThrows(DexWallet.WalletException.class, () -> wallet(node).swap(true, BigInteger.valueOf(1_000_000)));
        assertEquals("WOULD_REVERT", e.code);
        assertTrue(node.sentTo.isEmpty(), "nothing was sent");
    }

    @Test
    void notEnoughBalanceOrTheWrongNetworkStopBeforeAnything() {
        FakeNode node = new FakeNode();
        assertEquals("NOT_ENOUGH_USDC", assertThrows(DexWallet.WalletException.class, () -> wallet(node).swap(true, BigInteger.valueOf(9_000_000))).code);
        FakeNode other = new FakeNode();
        other.chainId = 42161;
        assertEquals("NETWORK_MISMATCH", assertThrows(DexWallet.WalletException.class, () -> wallet(other).swap(true, BigInteger.ONE)).code);
        assertTrue(node.sentTo.isEmpty() && other.sentTo.isEmpty());
    }

    @Test
    void returnAllUnwrapsTheWethAndOnlySendsEthAndUsdcToTheFixedAddress() throws Exception {
        FakeNode node = new FakeNode();
        node.weth = BigInteger.valueOf(5_000_000_000_000L);
        DexWallet w = wallet(node);
        assertEquals("BAD_RETURN_ADDRESS", assertThrows(DexWallet.WalletException.class, () -> w.returnAll(w.address())).code);
        String to = "0x1f18991fab226906bfdc46321ad4f3683aee5586";
        w.returnAll(to);
        List<JsonNode> sends = node.sends();
        JsonNode first = sends.get(0).path("params").get(0);
        assertEquals(DexNet.ARBITRUM_SEPOLIA.weth, first.path("to").asText(), "WETH becomes ETH first");
        assertEquals("0x2e1a7d4d" + Evm.word(BigInteger.valueOf(5_000_000_000_000L)), first.path("data").asText());
        for (JsonNode s : sends.subList(1, sends.size())) {
            JsonNode tx = s.path("params").get(0);
            String dest = tx.path("to").asText();
            String data = tx.path("data").asText();
            assertTrue(dest.equals(to) && data.equals("0x") || dest.equals(DexNet.ARBITRUM_SEPOLIA.usdc) && data.startsWith("0xa9059cbb" + Evm.word(to)),
                    "only ETH and USDC to the return address: " + tx);
        }
    }

    @Test
    void theTestSendIsOneUsdcToTheReturnAddress() throws Exception {
        FakeNode node = new FakeNode();
        String to = "0x1f18991fab226906bfdc46321ad4f3683aee5586";
        wallet(node).testReturn(to, DexTestAccount.TEST_RETURN_USDC);
        JsonNode tx = node.sends().get(0).path("params").get(0);
        assertEquals(DexNet.ARBITRUM_SEPOLIA.usdc, tx.path("to").asText());
        assertEquals("0xa9059cbb" + Evm.word(to) + Evm.word(BigInteger.valueOf(1_000_000)), tx.path("data").asText());
    }

    @Test
    void limitsAndAmountsAreCheckedBeforeAnyNetworkCall() {
        java.math.BigDecimal max = DexNet.ARBITRUM_SEPOLIA.maxUsdc;
        assertEquals("OVER_LIMIT", assertThrows(DexTestAccount.DexException.class, () -> DexTestAccount.amount("5.01", max, 6)).code);
        assertEquals("OVER_LIMIT", assertThrows(DexTestAccount.DexException.class, () -> DexTestAccount.amount("10.01", DexNet.ARBITRUM_ONE.maxUsdc, 6)).code);
        assertEquals("BAD_AMOUNT", assertThrows(DexTestAccount.DexException.class, () -> DexTestAccount.amount("0.0000001", max, 6)).code);
        assertEquals("BAD_AMOUNT", assertThrows(DexTestAccount.DexException.class, () -> DexTestAccount.amount("-1", max, 6)).code);
        assertEquals(BigInteger.valueOf(1_500_000), assertDoesNotThrow("1,5"));
    }

    private static BigInteger assertDoesNotThrow(String s) {
        try {
            return DexTestAccount.amount(s, DexNet.ARBITRUM_SEPOLIA.maxUsdc, 6);
        } catch (DexTestAccount.DexException e) {
            throw new AssertionError(e.code);
        }
    }

    @Test
    void theIpcIsClosedAndNeedsASession() {
        DexIpc ipc = new DexIpc(null, null);
        ObjectMapper json = new ObjectMapper();
        var resp = json.createObjectNode();
        ipc.handle(1L, "dex.trade", json.createObjectNode().put("session", "x".repeat(43)).put("net", "test").put("side", "BUY").put("amount", "1").put("to", "0x00"), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText(), "no destination, calldata or contract from the panel");
        resp = json.createObjectNode();
        ipc.handle(1L, "dex.status", json.createObjectNode().put("session", "x".repeat(43)).put("net", "42161"), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText(), "the network is only test or real");
        resp = json.createObjectNode();
        ipc.handle(1L, "dex.status", json.createObjectNode().put("session", "x".repeat(43)), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText(), "the network is required");
        resp = json.createObjectNode();
        ipc.handle(1L, "dex.status", json.createObjectNode().put("session", "x".repeat(43)).put("net", "real"), resp);
        assertEquals("AUTH_REQUIRED", resp.path("error").path("code").asText());
        assertEquals(java.util.Set.of("dex.status", "dex.create", "dex.wrap", "dex.trade", "dex.setReturn", "dex.testReturn", "dex.returnAll"), DexIpc.OPERATIONS);
    }

    @Test
    void theBotWalletIsPinnedToItsTwoNetworksAndTheirContracts() throws Exception {
        assertEquals(List.of(DexNet.ARBITRUM_SEPOLIA, DexNet.ARBITRUM_ONE), List.of(DexNet.values()), "4a test + 4b-1 real, nothing else");
        assertEquals(421614, DexNet.ARBITRUM_SEPOLIA.chainId);
        assertEquals("0x101f443b4d1b059569d643917553c771e1b9663e", DexNet.ARBITRUM_SEPOLIA.router);
        DexNet one = DexNet.ARBITRUM_ONE;
        assertEquals(42161, one.chainId);
        assertEquals("https://arb1.arbitrum.io/rpc", one.rpc.toString());
        assertEquals("0x68b3465833fb72a70ecdf485e0e4c7bd8665fc45", one.router, "SwapRouter02, checked on chain 2026-12-06");
        assertEquals("0x61ffe014ba17989e743c5f6cb21bf9697530b21e", one.quoter);
        assertEquals("0x82af49447d8a07e3bd95bd0d56f35241523fbab1", one.weth);
        assertEquals("0xaf88d065e77c8cc2239327c5edb3a432268e5831", one.usdc);
        assertEquals(500, one.fee);
        assertTrue(one.real && !DexNet.ARBITRUM_SEPOLIA.real);
        assertEquals(30, one.slippageBps, "0.3% on the real network");
        assertEquals(new java.math.BigDecimal("10"), one.maxUsdPerAction);
        assertEquals(new java.math.BigDecimal("55"), one.maxWalletUsd, "US$ 50 budget + 10%");
        assertTrue(one.key != DexNet.ARBITRUM_SEPOLIA.key, "never the same key on both networks");
        assertEquals(java.util.Set.of("eth_chainId", "eth_getBalance", "eth_call", "eth_getTransactionCount", "eth_gasPrice", "eth_estimateGas",
                "eth_sendRawTransaction", "eth_getTransactionReceipt"), DexRpc.METHODS);
        assertEquals("NOT_ALLOWED", assertThrows(DexRpc.RpcException.class,
                () -> DexRpc.Transport.jdk(DexNet.ARBITRUM_SEPOLIA).post(java.net.URI.create("https://arb1.arbitrum.io/rpc"), new byte[0])).code);
        // só este pacote assina; nenhum outro usa a chave do bot
        try (Stream<Path> files = Files.walk(Path.of("src/main/java/byx/service"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = Path.of("src/main/java/byx/service").relativize(f).toString();
                String src = Files.readString(f);
                if (!rel.startsWith("dextrade/") && !rel.equals("secrets/SecretId.java")) {
                    assertFalse(src.contains("DEX_TESTNET_BOT_KEY") || src.contains("DEX_MAINNET_BOT_KEY"), rel + " must not read the bot keys");
                }
                if (!rel.startsWith("dextrade/") && !rel.equals("ServiceMain.java") && !rel.equals("ServiceInstance.java")) {
                    assertFalse(src.contains("byx.service.dextrade"), rel + " must not use the bot wallet");
                }
            }
        }
        String wallet = Files.readString(Path.of("src/main/java/byx/service/dextrade/DexWallet.java"));
        for (String banned : new String[] {"setApprovalForAll", "permit(", "transferFrom", "delegatecall", "type(uint256).max", "MAX_VALUE"}) {
            assertFalse(wallet.contains(banned), "DexWallet must not contain " + banned);
        }
        assertNull(System.getenv("BYX_DEX_MAINNET"), "no environment switch: the network comes only from the closed enum");
    }
}
