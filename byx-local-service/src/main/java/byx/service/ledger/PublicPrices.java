package byx.service.ledger;

import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.function.LongSupplier;

/** Preço público do ETH e do BTC (Binance Spot, rota pública da allowlist), guardado por 1 minuto. Só para estimar o valor em dólar das carteiras. */
public final class PublicPrices implements Ledger.Prices {
    static final long TTL_MS = 60_000;
    private final HttpGet http;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private double eth = Double.NaN;
    private double btc = Double.NaN;
    private long ethAt = Long.MIN_VALUE / 2;
    private long btcAt = Long.MIN_VALUE / 2;

    public PublicPrices(HttpGet http, LongSupplier clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public synchronized double eth() {
        if (clock.getAsLong() - ethAt > TTL_MS) {
            double v = fetch(Allowlist.SPOT_PRICE_ETH);
            if (v > 0) {
                eth = v;
                ethAt = clock.getAsLong();
            }
        }
        return eth;
    }

    @Override
    public synchronized double btc() {
        if (clock.getAsLong() - btcAt > TTL_MS) {
            double v = fetch(Allowlist.SPOT_PRICE_BTC);
            if (v > 0) {
                btc = v;
                btcAt = clock.getAsLong();
            }
        }
        return btc;
    }

    private double fetch(URI uri) {
        try {
            HttpGet.Response r = http.get(uri);
            return r.status() == 200 ? json.readTree(r.body()).path("price").asDouble(Double.NaN) : Double.NaN;
        } catch (java.io.IOException | RuntimeException e) {
            return Double.NaN;
        }
    }
}
