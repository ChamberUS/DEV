package byx.service.trade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cliente ASSINADO da conta Spot da Binance, só para o bot. Lista FECHADA de rotas (método + caminho) em api.binance.com, símbolo fixo ETHUSDT;
 * não existe rota de saque, transferência, margem, empréstimo ou outro símbolo. Assinatura HMAC-SHA256 da query, chave no cabeçalho;
 * corpo de erro devolve só o código numérico da Binance (nunca a mensagem nem a chave).
 */
public final class BinanceSpot {
    public static final String HOST = "api.binance.com";
    public static final String SYMBOL = "ETHUSDT";
    static final String KEY_HEADER = "X-MBX-APIKEY";
    static final long RECV_WINDOW = 5_000;
    /** Rotas permitidas: "MÉTODO caminho". */
    public static final Set<String> ROUTES = Set.of("GET /api/v3/time", "GET /api/v3/exchangeInfo", "GET /api/v3/account", "GET /sapi/v1/account/apiRestrictions",
            "POST /api/v3/order", "DELETE /api/v3/order", "GET /api/v3/order");
    static final Set<String> SIGNED = Set.of("GET /api/v3/account", "GET /sapi/v1/account/apiRestrictions", "POST /api/v3/order", "DELETE /api/v3/order",
            "GET /api/v3/order");

    public static final class SpotException extends Exception {
        public final String code;

        public SpotException(String code) {
            super(code);
            this.code = code;
        }
    }

    public record Credentials(String key, byte[] secret) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    public record Filters(double stepSize, double minQty, double tickSize, double minNotional) {
    }

    public record Order(long orderId, String status, double executedQty, double quoteQty, double commissionEth, double commissionUsdt, double commissionOther) {
        public double avgPrice() {
            return executedQty > 0 ? quoteQty / executedQty : Double.NaN;
        }
    }

    private final SpotTransport transport;
    private final Credentials creds;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private long offsetMs;

    public BinanceSpot(SpotTransport transport, Credentials creds, LongSupplier clock) {
        this.transport = transport;
        this.creds = creds;
        this.clock = clock;
    }

    /** Acerta o relógio pelo servidor (assinatura com timestamp fora da janela é recusada pela Binance). */
    public void syncTime() throws SpotException {
        JsonNode t = call("GET", "/api/v3/time", "");
        offsetMs = t.path("serverTime").asLong(clock.getAsLong()) - clock.getAsLong();
    }

    public Filters filters() throws SpotException {
        JsonNode info = call("GET", "/api/v3/exchangeInfo", "symbol=" + SYMBOL);
        double step = 0, minQty = 0, tick = 0, minNotional = 0;
        for (JsonNode s : info.path("symbols")) {
            if (!SYMBOL.equals(s.path("symbol").asText())) {
                continue;
            }
            for (JsonNode f : s.path("filters")) {
                switch (f.path("filterType").asText()) {
                    case "LOT_SIZE" -> {
                        step = f.path("stepSize").asDouble();
                        minQty = f.path("minQty").asDouble();
                    }
                    case "PRICE_FILTER" -> tick = f.path("tickSize").asDouble();
                    case "NOTIONAL", "MIN_NOTIONAL" -> minNotional = Math.max(minNotional, f.path("minNotional").asDouble());
                    default -> {
                    }
                }
            }
        }
        if (!(step > 0 && tick > 0)) {
            throw new SpotException("FILTERS_UNAVAILABLE");
        }
        return new Filters(step, minQty, tick, minNotional);
    }

    public JsonNode account() throws SpotException {
        return call("GET", "/api/v3/account", "omitZeroBalances=true");
    }

    public JsonNode restrictions() throws SpotException {
        return call("GET", "/sapi/v1/account/apiRestrictions", "");
    }

    public Order marketBuy(double qty, Filters f, String clientId) throws SpotException {
        return order(call("POST", "/api/v3/order", "symbol=" + SYMBOL + "&side=BUY&type=MARKET&quantity=" + qty(qty, f) + "&newOrderRespType=FULL&newClientOrderId=" + id(clientId)));
    }

    public Order marketSell(double qty, Filters f, String clientId) throws SpotException {
        return order(call("POST", "/api/v3/order", "symbol=" + SYMBOL + "&side=SELL&type=MARKET&quantity=" + qty(qty, f) + "&newOrderRespType=FULL&newClientOrderId=" + id(clientId)));
    }

    /** Stop de proteção NA CORRETORA: vale mesmo com o app/serviço desligado. */
    public Order stopLossSell(double qty, double stopPrice, double limitPrice, Filters f, String clientId) throws SpotException {
        return order(call("POST", "/api/v3/order", "symbol=" + SYMBOL + "&side=SELL&type=STOP_LOSS_LIMIT&timeInForce=GTC&quantity=" + qty(qty, f) + "&stopPrice=" + price(stopPrice, f)
                + "&price=" + price(limitPrice, f) + "&newOrderRespType=FULL&newClientOrderId=" + id(clientId)));
    }

    public Order cancel(long orderId) throws SpotException {
        return order(call("DELETE", "/api/v3/order", "symbol=" + SYMBOL + "&orderId=" + orderId));
    }

    public Order query(long orderId) throws SpotException {
        return order(call("GET", "/api/v3/order", "symbol=" + SYMBOL + "&orderId=" + orderId));
    }

    static String qty(double qty, Filters f) throws SpotException {
        double q = Math.floor(qty / f.stepSize() + 1e-9) * f.stepSize();
        if (q <= 0 || q < f.minQty()) {
            throw new SpotException("QTY_BELOW_MINIMUM");
        }
        return plain(q, f.stepSize());
    }

    static String price(double p, Filters f) {
        return plain(Math.floor(p / f.tickSize() + 1e-9) * f.tickSize(), f.tickSize());
    }

    private static String plain(double v, double step) {
        int decimals = Math.max(0, (int) Math.round(-Math.log10(step)));
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    private static String id(String clientId) throws SpotException {
        if (clientId == null || !clientId.matches("[A-Za-z0-9_-]{1,36}")) {
            throw new SpotException("BAD_CLIENT_ID");
        }
        return clientId;
    }

    private Order order(JsonNode o) {
        double qty = o.path("executedQty").asDouble();
        double quote = o.path("cummulativeQuoteQty").asDouble();
        double eth = 0, usdt = 0, other = 0;
        for (JsonNode f : o.path("fills")) {
            double c = f.path("commission").asDouble();
            switch (f.path("commissionAsset").asText()) {
                case "ETH" -> eth += c;
                case "USDT" -> usdt += c;
                default -> other += c;
            }
        }
        return new Order(o.path("orderId").asLong(), o.path("status").asText(), qty, quote, eth, usdt, other);
    }

    JsonNode call(String method, String path, String query) throws SpotException {
        String route = method + " " + path;
        if (!ROUTES.contains(route)) {
            throw new SpotException("ROUTE_NOT_ALLOWED");
        }
        String q = query;
        String key = null;
        if (SIGNED.contains(route)) {
            q = (q.isEmpty() ? "" : q + "&") + "recvWindow=" + RECV_WINDOW + "&timestamp=" + (clock.getAsLong() + offsetMs);
            q = q + "&signature=" + sign(q);
            key = creds.key();
        }
        URI uri = URI.create("https://" + HOST + path + (q.isEmpty() ? "" : "?" + q));
        SpotTransport.Response r;
        try {
            r = transport.send(method, uri, key);
        } catch (IOException e) {
            throw new SpotException("NETWORK");
        }
        JsonNode body;
        try {
            body = json.readTree(r.body());
        } catch (IOException e) {
            throw new SpotException("BAD_RESPONSE");
        }
        if (r.status() == 429 || r.status() == 418) {
            throw new SpotException("RATE_LIMITED");
        }
        if (r.status() != 200) {
            throw new SpotException("BINANCE_" + (body == null ? r.status() : body.path("code").asInt(r.status())));
        }
        return body;
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(creds.secret(), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("hmac_unavailable");
        }
    }
}
