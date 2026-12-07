package byx.service.dextrade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;

/** Nó da rede da carteira do bot: métodos FECHADOS e um único endereço (o da {@link DexNet} escolhida). Nada de assinatura no nó: só envio de bruto. */
public final class DexRpc {
    public static final Set<String> METHODS = Set.of("eth_chainId", "eth_getBalance", "eth_call", "eth_getTransactionCount", "eth_gasPrice", "eth_estimateGas",
            "eth_sendRawTransaction", "eth_getTransactionReceipt");
    static final int MAX_BODY = 256 * 1024;

    public static final class RpcException extends Exception {
        public final String code;

        public RpcException(String code) {
            super(code);
            this.code = code;
        }
    }

    public interface Transport {
        byte[] post(URI uri, byte[] body) throws RpcException;

        static Transport jdk(DexNet net) {
            HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(8)).build();
            return (uri, body) -> {
                if (!net.rpc.equals(uri)) {
                    throw new RpcException("NOT_ALLOWED");
                }
                HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
                try {
                    HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
                    try (InputStream in = resp.body()) {
                        if (resp.statusCode() == 429) {
                            throw new RpcException("RATE_LIMITED");
                        }
                        if (resp.statusCode() != 200) {
                            throw new RpcException("HTTP_" + resp.statusCode());
                        }
                        byte[] data = in.readNBytes(MAX_BODY + 1);
                        if (data.length > MAX_BODY) {
                            throw new RpcException("TOO_LARGE");
                        }
                        return data;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RpcException("INTERRUPTED");
                } catch (IOException e) {
                    throw new RpcException("NETWORK");
                }
            };
        }
    }

    private final DexNet net;
    private final Transport transport;
    private final ObjectMapper json = new ObjectMapper();
    private boolean chainChecked;

    public DexRpc(DexNet net, Transport transport) {
        this.net = net;
        this.transport = transport;
    }

    public DexNet net() {
        return net;
    }

    JsonNode call(String method, Object... params) throws RpcException {
        if (!METHODS.contains(method)) {
            throw new RpcException("METHOD_NOT_ALLOWED");
        }
        if (!chainChecked && !method.equals("eth_chainId")) {
            BigInteger id = quantity(call("eth_chainId"));
            if (id.longValue() != net.chainId) {
                throw new RpcException("NETWORK_MISMATCH");
            }
            chainChecked = true;
        }
        ObjectNode req = json.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", 1);
        req.put("method", method);
        ArrayNode p = req.putArray("params");
        for (Object o : params) {
            if (o instanceof JsonNode n) {
                p.add(n);
            } else {
                p.add(String.valueOf(o));
            }
        }
        JsonNode resp;
        try {
            resp = json.readTree(transport.post(net.rpc, json.writeValueAsBytes(req)));
        } catch (IOException e) {
            throw new RpcException("BAD_RESPONSE");
        }
        if (resp == null || !resp.isObject()) {
            throw new RpcException("BAD_RESPONSE");
        }
        if (resp.has("error")) {
            String m = resp.path("error").path("message").asText("").toLowerCase(java.util.Locale.ROOT);
            throw new RpcException(m.contains("revert") ? "REVERTED" : m.contains("insufficient funds") ? "INSUFFICIENT_GAS_FUNDS"
                    : m.contains("nonce") ? "NONCE" : "RPC_ERROR");
        }
        return resp.path("result");
    }

    static BigInteger quantity(JsonNode n) throws RpcException {
        String s = n.asText("");
        if (!s.matches("0x[0-9a-fA-F]{1,64}")) {
            throw new RpcException("BAD_RESPONSE");
        }
        return new BigInteger(s.substring(2), 16);
    }

    BigInteger balance(String address) throws RpcException {
        return quantity(call("eth_getBalance", address, "latest"));
    }

    byte[] ethCall(String to, String data, String from) throws RpcException {
        ObjectNode tx = json.createObjectNode();
        if (from != null) {
            tx.put("from", from);
        }
        tx.put("to", to);
        tx.put("data", data);
        String r = call("eth_call", tx, "latest").asText("");
        if (!r.matches("0x([0-9a-fA-F]{2})*")) {
            throw new RpcException("BAD_RESPONSE");
        }
        return Evm.unhex(r);
    }

    BigInteger uintCall(String to, String data) throws RpcException {
        byte[] r = ethCall(to, data, null);
        if (r.length < 32) {
            throw new RpcException("BAD_RESPONSE");
        }
        return new BigInteger(1, java.util.Arrays.copyOf(r, 32));
    }

    BigInteger nonce(String address) throws RpcException {
        return quantity(call("eth_getTransactionCount", address, "pending"));
    }

    BigInteger gasPrice() throws RpcException {
        return quantity(call("eth_gasPrice"));
    }

    BigInteger estimateGas(String from, String to, BigInteger value, String data) throws RpcException {
        ObjectNode tx = json.createObjectNode();
        tx.put("from", from);
        tx.put("to", to);
        tx.put("value", "0x" + value.toString(16));
        tx.put("data", data);
        return quantity(call("eth_estimateGas", tx));
    }

    String sendRaw(byte[] raw) throws RpcException {
        String h = call("eth_sendRawTransaction", Evm.hex(raw)).asText("");
        if (!h.matches("0x[0-9a-fA-F]{64}")) {
            throw new RpcException("BAD_RESPONSE");
        }
        return h.toLowerCase(java.util.Locale.ROOT);
    }

    /** null enquanto não minerada; senão true = sucesso, false = revertida. */
    Boolean receipt(String txHash) throws RpcException {
        JsonNode r = call("eth_getTransactionReceipt", txHash);
        if (r == null || r.isNull() || r.isMissingNode()) {
            return null;
        }
        return "0x1".equals(r.path("status").asText());
    }
}
