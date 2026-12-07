package byx.service.dex;

import byx.service.ledger.EvmNet;
import byx.service.ledger.EvmRpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cotação REAL e SOMENTE LEITURA da Uniswap V3 na Arbitrum (pool WETH/USDC, taxa 0,05%), pelo contrato oficial QuoterV2. É um eth_call: nada é
 * assinado nem enviado, nenhuma carteira participa. Métodos FECHADOS (chain id, preço do gás e esta única chamada ao quoter); endereços conferidos na
 * cadeia em 2026-12-06 (factory.getPool(WETH, USDC, 500) = 0xc6962004f452be9203591991d15f6b388e09e8d0).
 */
public final class ArbitrumQuoter {
    public static final Set<String> METHODS = Set.of("eth_chainId", "eth_gasPrice", "eth_call");
    public static final String QUOTER = "0x61ffe014ba17989e743c5f6cb21bf9697530b21e";
    /** quoteExactInputSingle((address tokenIn, address tokenOut, uint256 amountIn, uint24 fee, uint160 sqrtPriceLimitX96)) */
    public static final String QUOTE_SELECTOR = "0xc6a5026a";
    public static final int FEE_TIER = 500;
    /** quoteExactInput(bytes path, uint256 amountIn): rota com mais de uma pool (moeda → WETH → USDC), para o DEMO multimoedas. Conferido na cadeia em 2026-12-06. */
    public static final String QUOTE_PATH_SELECTOR = "0xcdca1753";
    public static final String WETH = "0x82af49447d8a07e3bd95bd0d56f35241523fbab1";
    public static final String USDC = "0xaf88d065e77c8cc2239327c5edb3a432268e5831";
    private static final Pattern QTY = Pattern.compile("0x[0-9a-fA-F]{1,64}");
    private static final Pattern RESULT = Pattern.compile("0x[0-9a-fA-F]{256}");
    private static final Pattern PATH_RESULT = Pattern.compile("0x([0-9a-fA-F]{64}){4,40}");
    private static final Pattern ADDR = Pattern.compile("0x[0-9a-f]{40}");

    /** amountOut na menor unidade do token de saída; gasEstimate = gás da troca segundo o quoter; gasPriceWei = preço do gás agora. */
    public record Quote(BigInteger amountOut, long gasEstimate, BigInteger gasPriceWei) {
    }

    private final EvmRpc.Transport transport;
    private final ObjectMapper json = new ObjectMapper();

    public ArbitrumQuoter(EvmRpc.Transport transport) {
        this.transport = transport;
    }

    /** usdcToWeth = comprar ETH com USDC (amountIn em USDC, 6 casas); falso = vender ETH (amountIn em WETH, 18 casas). */
    public Quote quote(boolean usdcToWeth, BigInteger amountIn) throws EvmRpc.RpcException {
        if (amountIn.signum() <= 0 || amountIn.bitLength() > 128) {
            throw new EvmRpc.RpcException("BAD_AMOUNT");
        }
        String in = usdcToWeth ? USDC : WETH;
        String out = usdcToWeth ? WETH : USDC;
        Map<Integer, String> r = batch(QUOTE_SELECTOR + word(in.substring(2)) + word(out.substring(2)) + word(amountIn.toString(16)) + word(Integer.toHexString(FEE_TIER)) + word("0"));
        String gas = r.get(1);
        String res = r.get(2);
        if (gas == null || !QTY.matcher(gas).matches() || res == null || !RESULT.matcher(res).matches()) {
            throw new EvmRpc.RpcException("BAD_RESPONSE");
        }
        BigInteger amountOut = new BigInteger(res.substring(2, 66), 16);
        BigInteger gasEstimate = new BigInteger(res.substring(194, 258), 16);
        if (amountOut.signum() <= 0 || gasEstimate.bitLength() > 40) {
            throw new EvmRpc.RpcException("NO_QUOTE");
        }
        return new Quote(amountOut, gasEstimate.longValue(), new BigInteger(gas.substring(2), 16));
    }

    private Map<Integer, String> batch(String data) throws EvmRpc.RpcException {
        ArrayNode req = json.createArrayNode();
        req.add(call(0, "eth_chainId", json.createArrayNode()));
        req.add(call(1, "eth_gasPrice", json.createArrayNode()));
        ArrayNode params = json.createArrayNode();
        ObjectNode tx = params.addObject();
        tx.put("to", QUOTER);
        tx.put("data", data);
        params.add("latest");
        req.add(call(2, "eth_call", params));
        JsonNode resp;
        try {
            resp = json.readTree(transport.post(EvmNet.ARBITRUM.rpc, json.writeValueAsBytes(req)));
        } catch (IOException e) {
            throw new EvmRpc.RpcException("BAD_RESPONSE");
        }
        if (resp == null || !resp.isArray()) {
            throw new EvmRpc.RpcException("BAD_RESPONSE");
        }
        Map<Integer, String> r = new HashMap<>();
        for (JsonNode item : resp) {
            if (!item.path("id").canConvertToInt()) {
                continue;
            }
            if (item.has("error") || !item.path("result").isTextual()) {
                throw new EvmRpc.RpcException(item.path("id").asInt() == 2 ? "NO_QUOTE" : "RPC_ERROR");
            }
            r.put(item.path("id").asInt(), item.path("result").asText());
        }
        String chain = r.get(0);
        if (chain == null || !QTY.matcher(chain).matches() || !BigInteger.valueOf(EvmNet.ARBITRUM.chainId).equals(new BigInteger(chain.substring(2), 16))) {
            throw new EvmRpc.RpcException("NETWORK_MISMATCH");
        }
        return r;
    }

    /**
     * Cotação por rota (somente leitura): buy = gastar {@code amountIn} USDC comprando {@code token} (USDC →0,05%→ WETH →fee→ token); senão vender
     * {@code amountIn} do token (token →fee→ WETH →0,05%→ USDC). Os tokens e taxas vêm da lista fixa do DEMO, nunca do painel.
     */
    public Quote quotePath(boolean buy, String token, int tokenFee, BigInteger amountIn) throws EvmRpc.RpcException {
        if (amountIn.signum() <= 0 || amountIn.bitLength() > 128 || token == null || !ADDR.matcher(token).matches() || !(tokenFee == 500 || tokenFee == 3000)) {
            throw new EvmRpc.RpcException("BAD_AMOUNT");
        }
        String t = token.substring(2);
        String fee = String.format("%06x", tokenFee);
        String mid = String.format("%06x", FEE_TIER);
        String path = buy ? USDC.substring(2) + mid + WETH.substring(2) + fee + t : t + fee + WETH.substring(2) + mid + USDC.substring(2);
        int len = path.length() / 2;
        String padded = path + "0".repeat(((32 - len % 32) % 32) * 2);
        Map<Integer, String> r = batch(QUOTE_PATH_SELECTOR + word("40") + word(amountIn.toString(16)) + word(Integer.toHexString(len)) + padded);
        String gas = r.get(1);
        String res = r.get(2);
        if (gas == null || !QTY.matcher(gas).matches() || res == null || !PATH_RESULT.matcher(res).matches()) {
            throw new EvmRpc.RpcException("BAD_RESPONSE");
        }
        BigInteger amountOut = new BigInteger(res.substring(2, 66), 16);
        BigInteger gasEstimate = new BigInteger(res.substring(194, 258), 16);
        if (amountOut.signum() <= 0 || gasEstimate.bitLength() > 40) {
            throw new EvmRpc.RpcException("NO_QUOTE");
        }
        return new Quote(amountOut, gasEstimate.longValue(), new BigInteger(gas.substring(2), 16));
    }

    private static String word(String hex) {
        return "0".repeat(64 - hex.length()) + hex;
    }

    private ObjectNode call(int id, String method, ArrayNode params) {
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("method");
        }
        ObjectNode o = json.createObjectNode();
        o.put("jsonrpc", "2.0");
        o.put("id", id);
        o.put("method", method);
        o.set("params", params);
        return o;
    }
}
