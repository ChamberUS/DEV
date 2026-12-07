package byx.service.ledger;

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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cliente JSON-RPC SOMENTE LEITURA para os nós públicos de {@link EvmNet}. Métodos FECHADOS: eth_chainId, eth_getBalance e eth_call apenas com o
 * seletor balanceOf(address) num contrato da lista da rede. Não existe envio de transação, assinatura, conta ou chave aqui. Toda resposta confere o
 * chain id da rede antes de qualquer saldo ser aceito.
 */
public final class EvmRpc {
    public static final Set<String> METHODS = Set.of("eth_chainId", "eth_getBalance", "eth_call");
    /** balanceOf(address) */
    public static final String BALANCE_OF = "0x70a08231";
    static final int MAX_BODY = 128 * 1024;
    static final int MAX_CALLS = 40;
    public static final Pattern ADDRESS = Pattern.compile("0x[0-9a-f]{40}");
    private static final Pattern QTY = Pattern.compile("0x[0-9a-fA-F]{1,64}");
    private static final Pattern WORD = Pattern.compile("0x[0-9a-fA-F]{64}");

    public static final class RpcException extends Exception {
        public final String code;

        public RpcException(String code) {
            super(code);
            this.code = code;
        }
    }

    /** POST de um corpo JSON para um nó da lista; devolve o corpo de uma resposta 200. */
    public interface Transport {
        byte[] post(URI uri, byte[] body) throws RpcException;

        static Transport jdk() {
            HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(8)).build();
            return (uri, body) -> {
                if (!EvmNet.isRpc(uri)) {
                    throw new RpcException("NOT_ALLOWED");
                }
                HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12)).header("Content-Type", "application/json")
                        .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
                HttpResponse<InputStream> resp;
                try {
                    resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RpcException("INTERRUPTED");
                } catch (IOException e) {
                    throw new RpcException("NETWORK");
                }
                try (InputStream in = resp.body()) {
                    int status = resp.statusCode();
                    if (status == 429) {
                        throw new RpcException("RATE_LIMITED");
                    }
                    if (status != 200) {
                        throw new RpcException("HTTP_" + status);
                    }
                    byte[] data = in.readNBytes(MAX_BODY + 1);
                    if (data.length > MAX_BODY) {
                        throw new RpcException("TOO_LARGE");
                    }
                    return data;
                } catch (IOException e) {
                    throw new RpcException("NETWORK");
                }
            };
        }
    }

    private record Call(int id, String address, EvmNet.Token token) {
    }

    private final Transport transport;
    private final ObjectMapper json = new ObjectMapper();

    public EvmRpc(Transport transport) {
        this.transport = transport;
    }

    /** Saldo bruto (menor unidade) de cada endereço: ETH nativo e cada token da rede. Tudo ou nada: qualquer item com erro falha a rede inteira. */
    public Map<String, Map<String, BigInteger>> balances(EvmNet net, List<String> addresses) throws RpcException {
        List<Call> calls = new ArrayList<>();
        int id = 1;
        for (String a : addresses) {
            if (!ADDRESS.matcher(a).matches()) {
                throw new RpcException("BAD_ADDRESS");
            }
            calls.add(new Call(id++, a, EvmNet.NATIVE));
            for (EvmNet.Token t : net.tokens) {
                calls.add(new Call(id++, a, t));
            }
        }
        Map<String, Map<String, BigInteger>> out = new LinkedHashMap<>();
        for (int from = 0; from < calls.size(); from += MAX_CALLS - 1) {
            List<Call> chunk = calls.subList(from, Math.min(calls.size(), from + MAX_CALLS - 1));
            Map<Integer, String> results = batch(net, chunk);
            for (Call c : chunk) {
                String r = results.get(c.id());
                BigInteger v;
                if (c.token().contract() == null) {
                    if (r == null || !QTY.matcher(r).matches()) {
                        throw new RpcException("BAD_RESPONSE");
                    }
                    v = new BigInteger(r.substring(2), 16);
                } else {
                    if (r == null || !WORD.matcher(r).matches()) {
                        throw new RpcException("BAD_RESPONSE");
                    }
                    v = new BigInteger(r.substring(2), 16);
                }
                out.computeIfAbsent(c.address(), k -> new LinkedHashMap<>()).put(c.token().symbol(), v);
            }
        }
        return out;
    }

    private Map<Integer, String> batch(EvmNet net, List<Call> chunk) throws RpcException {
        ArrayNode req = json.createArrayNode();
        req.add(call(0, "eth_chainId", json.createArrayNode()));
        for (Call c : chunk) {
            ArrayNode params = json.createArrayNode();
            if (c.token().contract() == null) {
                params.add(c.address());
                params.add("latest");
                req.add(call(c.id(), "eth_getBalance", params));
            } else {
                ObjectNode tx = params.addObject();
                tx.put("to", c.token().contract());
                tx.put("data", BALANCE_OF + "000000000000000000000000" + c.address().substring(2));
                params.add("latest");
                req.add(call(c.id(), "eth_call", params));
            }
        }
        JsonNode resp;
        try {
            resp = json.readTree(transport.post(net.rpc, json.writeValueAsBytes(req)));
        } catch (IOException e) {
            throw new RpcException("BAD_RESPONSE");
        }
        if (resp == null || !resp.isArray()) {
            throw new RpcException(resp != null && resp.has("error") ? "RPC_ERROR" : "BAD_RESPONSE");
        }
        Map<Integer, String> results = new HashMap<>();
        for (JsonNode item : resp) {
            if (!item.path("id").canConvertToInt()) {
                continue;
            }
            if (item.has("error") || !item.path("result").isTextual()) {
                throw new RpcException("RPC_ERROR");
            }
            results.put(item.path("id").asInt(), item.path("result").asText());
        }
        String chain = results.get(0);
        if (chain == null || !QTY.matcher(chain).matches() || !BigInteger.valueOf(net.chainId).equals(new BigInteger(chain.substring(2), 16))) {
            throw new RpcException("NETWORK_MISMATCH");
        }
        return results;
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
