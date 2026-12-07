package byx.service.bot;

import byx.service.secrets.SecretBytes;
import byx.service.secrets.SecretId;
import byx.service.secrets.SecretStore;
import byx.service.trade.BinanceSpot;
import byx.service.trade.SpotTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Conta REAL do bot: guarda a chave Binance no Keychain do serviço, confere as permissões ANTES de aceitar (negociação Spot ligada; saque,
 * transferência e empréstimo DESLIGADOS) e entrega a execução real ao motor. A chave nunca volta ao painel: o status só mostra o final dela.
 */
public final class RealAccount {
    private static final Pattern CRED = Pattern.compile("[A-Za-z0-9]{64}");
    static final long REFRESH_MS = 60_000;

    private final SecretStore store;
    private final SpotTransport transport;
    private final LongSupplier clock;
    private final BotEngine engine;
    private BinanceSpot spot;
    private String keyTail;
    private ObjectNode lastCheck;
    private long checkedMs;
    private String checkError;

    public RealAccount(SecretStore store, SpotTransport transport, LongSupplier clock, BotEngine engine) {
        this.store = store;
        this.transport = transport;
        this.clock = clock;
        this.engine = engine;
    }

    public static final class AccountException extends Exception {
        public final String code;

        public AccountException(String code) {
            super(code);
            this.code = code;
        }
    }

    /** No início do serviço: se há chave guardada, reconecta e retoma o bot se ele estava armado. */
    public synchronized void loadOnStart() {
        try {
            Optional<SecretBytes> k = store.read(SecretId.BINANCE_TRADE_KEY);
            Optional<SecretBytes> s = store.read(SecretId.BINANCE_TRADE_SECRET);
            if (k.isEmpty() || s.isEmpty()) {
                return;
            }
            String key = new String(k.get().copyBytes(), StandardCharsets.US_ASCII);
            byte[] secret = s.get().copyBytes();
            attach(key, secret, false);
            engine.resumeIfRunning();
        } catch (Exception e) {
            checkError = e instanceof AccountException a ? a.code : "KEYCHAIN_UNAVAILABLE";
            byx.service.Log.event("bot_real", "load_failed " + checkError);
        }
    }

    public synchronized void connect(String key, String secret) throws AccountException {
        if (key == null || secret == null || !CRED.matcher(key).matches() || !CRED.matcher(secret).matches()) {
            throw new AccountException("BAD_CREDENTIALS_FORMAT");
        }
        if (engine.running()) {
            throw new AccountException("STOP_FIRST");
        }
        byte[] sec = secret.getBytes(StandardCharsets.US_ASCII);
        attach(key, sec, true);
        try {
            write(SecretId.BINANCE_TRADE_KEY, key.getBytes(StandardCharsets.US_ASCII));
            write(SecretId.BINANCE_TRADE_SECRET, sec);
        } catch (Exception e) {
            engine.attachVenue(Venue.PAPER);
            spot = null;
            throw new AccountException("KEYCHAIN_UNAVAILABLE");
        }
    }

    private void write(SecretId id, byte[] v) throws Exception {
        try (SecretBytes b = SecretBytes.copyOf(v)) {
            if (!store.update(id, b)) {
                store.write(id, b);
            }
        }
    }

    /** Verifica a chave na Binance e liga a execução real. strict = recusa chaves com permissões perigosas (sempre no connect). */
    private void attach(String key, byte[] secret, boolean strict) throws AccountException {
        BinanceSpot s = new BinanceSpot(transport, new BinanceSpot.Credentials(key, secret), clock);
        try {
            s.syncTime();
            JsonNode r = s.restrictions();
            String bad = dangerous(r);
            if (bad != null) {
                throw new AccountException(bad);
            }
            JsonNode acc = s.account();
            if (!acc.path("canTrade").asBoolean(false)) {
                throw new AccountException("TRADING_NOT_ALLOWED");
            }
            BinanceSpot.Filters f = s.filters();
            spot = s;
            keyTail = key.substring(key.length() - 4);
            engine.attachVenue(new RealSpotVenue(s, f));
            remember(r, acc);
        } catch (BinanceSpot.SpotException e) {
            throw new AccountException(e.code);
        }
    }

    /** null = permissões aceitáveis para o bot; senão o motivo da recusa. */
    static String dangerous(JsonNode r) {
        if (r.path("enableWithdrawals").asBoolean(true)) {
            return "WITHDRAWALS_ENABLED";
        }
        if (r.path("enableInternalTransfer").asBoolean(false) || r.path("permitsUniversalTransfer").asBoolean(false)) {
            return "TRANSFERS_ENABLED";
        }
        if (r.path("enableMargin").asBoolean(false)) {
            return "MARGIN_ENABLED";
        }
        if (!r.path("enableSpotAndMarginTrading").asBoolean(false)) {
            return "SPOT_TRADING_DISABLED";
        }
        return null;
    }

    private void remember(JsonNode r, JsonNode acc) {
        ObjectNode o = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        o.put("ipRestricted", r.path("ipRestrict").asBoolean(false));
        o.put("withdrawalsDisabled", !r.path("enableWithdrawals").asBoolean(true));
        o.put("spotTrading", r.path("enableSpotAndMarginTrading").asBoolean(false));
        if (r.has("tradingAuthorityExpirationTime")) {
            o.put("tradingExpiresMs", r.path("tradingAuthorityExpirationTime").asLong());
        }
        o.put("canTrade", acc.path("canTrade").asBoolean(false));
        double usdt = 0, eth = 0;
        for (JsonNode b : acc.path("balances")) {
            switch (b.path("asset").asText()) {
                case "USDT" -> usdt = b.path("free").asDouble();
                case "ETH" -> eth = b.path("free").asDouble();
                default -> {
                }
            }
        }
        o.put("usdtFree", usdt);
        o.put("ethFree", eth);
        lastCheck = o;
        checkedMs = clock.getAsLong();
        checkError = null;
    }

    public synchronized void disconnect() throws AccountException {
        if (engine.running()) {
            throw new AccountException("STOP_FIRST");
        }
        try {
            store.delete(SecretId.BINANCE_TRADE_KEY);
            store.delete(SecretId.BINANCE_TRADE_SECRET);
        } catch (Exception e) {
            throw new AccountException("KEYCHAIN_UNAVAILABLE");
        }
        engine.attachVenue(Venue.PAPER);
        spot = null;
        keyTail = null;
        lastCheck = null;
    }

    public synchronized double usdtFree() {
        refresh();
        return lastCheck == null ? 0 : lastCheck.path("usdtFree").asDouble();
    }

    private void refresh() {
        if (spot == null || clock.getAsLong() - checkedMs < REFRESH_MS) {
            return;
        }
        checkedMs = clock.getAsLong();
        try {
            remember(spot.restrictions(), spot.account());
        } catch (BinanceSpot.SpotException e) {
            checkError = e.code;
        }
    }

    public synchronized void status(ObjectNode out) {
        refresh();
        ObjectNode a = out.putObject("account");
        a.put("connected", spot != null);
        if (keyTail != null) {
            a.put("keyEnding", keyTail);
        }
        if (lastCheck != null) {
            a.setAll(lastCheck);
        }
        if (checkError != null) {
            a.put("checkError", checkError);
        }
    }
}
