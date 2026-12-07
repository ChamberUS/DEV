package byx.service.bot;

import byx.service.dex.ArbitrumQuoter;
import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * DEMO multimoedas na Uniswap da Arbitrum (aprovado pelo dono em 2026-12-06). Carteira simulada PRÓPRIA de US$ 100.000, separada do bot do ETH.
 * Para cada moeda da lista fixa: a mesma estratégia do bot (ritmo ATIVO) sobre velas de 15 min do Spot da Binance; só compra e vende de volta
 * (sem short); entrada e saída pela cotação REAL da Uniswap (rota moeda ↔ WETH ↔ USDC, com taxa das pools e impacto do tamanho) mais o gás estimado.
 * Até US$ 5.000 por operação, 3 moedas abertas, risco de 0,5% do patrimônio no stop, perda diária máxima de 2%. Nada é assinado nem enviado.
 */
public final class MultiDemo implements AutoCloseable {
    public static final double START = 100_000;
    public static final double MAX_TRADE_USD = 5_000;
    public static final int MAX_OPEN = 3;
    static final double MIN_TRADE_USD = 50;
    static final long BAR_MS = BotEngine.BAR_MS;
    static final long TICK_MS = 30_000;
    static final long BAR_DELAY_MS = 5_000;
    static final int MAX_FILLS = 500;

    /** Moeda da lista fixa: o par da Binance (sinal), o token na Arbitrum e a taxa da pool token/WETH. Conferidos na cadeia em 2026-12-06. */
    public record Coin(String symbol, String binance, String token, int decimals, int fee) {
    }

    public static final List<Coin> COINS = List.of(
            new Coin("WBTC", "BTCUSDT", "0x2f2a2543b76a4166549f7aab2e75bef0aefc5b0f", 8, 500),
            new Coin("ARB", "ARBUSDT", "0x912ce59144191c1204e64559fe8253a0e49e6548", 18, 500),
            new Coin("LINK", "LINKUSDT", "0xf97f4df75117a78c1a5a0dbb814af92458539fb4", 18, 3000),
            new Coin("UNI", "UNIUSDT", "0xfa7f8980b0f1e64a2062791cc3b0871572f1f7f0", 18, 3000),
            new Coin("GMX", "GMXUSDT", "0xfc5a1a6eb076a2c7ad06ed22c90d7e710e35ad0a", 18, 3000),
            new Coin("PENDLE", "PENDLEUSDT", "0x0c880f6761f1af8d9aa9c466984b80dab9a8c9e8", 18, 3000),
            new Coin("AAVE", "AAVEUSDT", "0xba5ddd1f9d7f570dc94a51479a000e3bce967196", 18, 3000));

    /** Cotação da Uniswap por rota (em produção, {@link ArbitrumQuoter#quotePath}). */
    public interface Quotes {
        ArbitrumQuoter.Quote quote(Coin c, boolean buy, BigInteger amountIn) throws Exception;
    }

    public record Position(double qty, double entryPx, double entryUsd, double entryGas, double stop, double target, boolean range, long openedMs) {
    }

    public record Fill(long timeMs, String coin, String action, double qty, double price, double usd, double gasUsd, double refPrice, double diffBps, double pnl,
            String reason) {
    }

    /** Estado salvo (um arquivo, gravado a cada mudança). */
    record Saved(int version, boolean running, long startedAtMs, double cash, Map<String, Position> positions, List<Fill> fills, Map<String, double[]> stats,
            long dayStartMs, double dayStartEquity, Map<String, Long> cooldownUntil) {
    }

    private final HttpGet http;
    private final Quotes quotes;
    private final Path stateFile;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private final Strategy strategy = new Strategy(Strategy.Params.active(), BAR_MS);
    private final ScheduledExecutorService timer;

    private boolean running;
    private long startedAtMs;
    private double cash = START;
    private final Map<String, Position> positions = new LinkedHashMap<>();
    private final List<Fill> fills = new ArrayList<>();
    /** por moeda: [operações, ganhos, resultado US$, gás US$] */
    private final Map<String, double[]> stats = new HashMap<>();
    private final Map<String, Long> cooldownUntil = new HashMap<>();
    private final Map<String, Double> prices = new HashMap<>();
    private final Map<String, String> lastReason = new HashMap<>();
    private final Map<String, String> regime = new HashMap<>();
    private long dayStartMs;
    private double dayStartEquity = START;
    private long lastBarDone;
    private long pricesAtMs;
    private String state = "STOPPED";
    private String stateReason = "stopped";
    private String lastError;

    public MultiDemo(HttpGet http, Quotes quotes, Path stateFile, LongSupplier clock, boolean ownThread) {
        this.http = http;
        this.quotes = quotes;
        this.stateFile = stateFile;
        this.clock = clock;
        boolean fresh = !Files.exists(stateFile);
        restore();
        if (fresh) {
            // primeira vez: liga sozinho (é simulação; o dono pediu para rodar)
            running = true;
            startedAtMs = clock.getAsLong();
            save();
        }
        this.timer = ownThread ? Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "byx-bot-multi");
            t.setDaemon(true);
            return t;
        }) : null;
    }

    /** Liga o relógio (a cada 30 s). */
    public void begin() {
        if (timer != null) {
            timer.scheduleWithFixedDelay(() -> {
                try {
                    tick();
                } catch (RuntimeException e) {
                    synchronized (this) {
                        lastError = "INTERNAL";
                    }
                }
            }, 3, TICK_MS / 1000, TimeUnit.SECONDS);
        }
    }

    public synchronized boolean running() {
        return running;
    }

    public synchronized void start() {
        if (!running) {
            running = true;
            startedAtMs = clock.getAsLong();
            lastBarDone = 0;
            save();
        }
    }

    public synchronized void stop() {
        running = false;
        state = "STOPPED";
        stateReason = "stopped";
        save();
    }

    /** Volta ao saldo inicial (só parado). */
    public synchronized void reset() {
        cash = START;
        positions.clear();
        fills.clear();
        stats.clear();
        cooldownUntil.clear();
        dayStartMs = 0;
        dayStartEquity = START;
        save();
    }

    // ---- ciclo --------------------------------------------------------------------------------------------------------------------------------

    void tick() {
        boolean on;
        synchronized (this) {
            on = running;
        }
        if (!on) {
            return;
        }
        long now = clock.getAsLong();
        if (!readPrices(now)) {
            synchronized (this) {
                state = "DATA_STALE";
                stateReason = "prices_unavailable";
            }
            return;
        }
        synchronized (this) {
            rollDay(now);
            state = "RUNNING";
            stateReason = "ok";
        }
        // stops e alvos pelo preço da Binance; a saída executa na cotação da Uniswap
        for (Coin c : COINS) {
            Position p;
            Double px;
            synchronized (this) {
                p = positions.get(c.symbol());
                px = prices.get(c.binance());
            }
            if (p != null && px != null) {
                if (px <= p.stop()) {
                    exit(c, p, px, "STOP", now);
                } else if (px >= p.target()) {
                    exit(c, p, px, "TARGET", now);
                }
            }
        }
        long barClose = now / BAR_MS * BAR_MS;
        if (barClose > lastBarDone && now - barClose >= BAR_DELAY_MS) {
            lastBarDone = barClose;
            for (Coin c : COINS) {
                onBar(c, now);
            }
            synchronized (this) {
                save();
            }
        }
    }

    private boolean readPrices(long now) {
        try {
            HttpGet.Response r = http.get(Allowlist.MULTI_PRICES);
            if (r.status() != 200) {
                return now - pricesAtMs < 120_000;
            }
            JsonNode arr = json.readTree(r.body());
            Map<String, Double> got = new HashMap<>();
            for (JsonNode n : arr) {
                double v = n.path("price").asDouble(Double.NaN);
                if (v > 0) {
                    got.put(n.path("symbol").asText(), v);
                }
            }
            if (!got.containsKey("ETHUSDT")) {
                return false;
            }
            synchronized (this) {
                prices.putAll(got);
                pricesAtMs = now;
            }
            return true;
        } catch (Exception e) {
            return now - pricesAtMs < 120_000;
        }
    }

    private void onBar(Coin c, long now) {
        List<Bar> bars = new ArrayList<>();
        try {
            HttpGet.Response r = http.get(Allowlist.spotKlines15m(c.binance()));
            if (r.status() != 200) {
                note(c, "HISTORY_HTTP_" + r.status());
                return;
            }
            for (JsonNode k : json.readTree(r.body())) {
                if (k.get(6).asLong() >= now) {
                    continue; // vela ainda aberta
                }
                bars.add(new Bar(k.get(0).asLong(), k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(), k.get(5).asDouble()));
            }
        } catch (Exception e) {
            note(c, "HISTORY_UNAVAILABLE");
            return;
        }
        Strategy.Decision d = strategy.onBarClose(bars);
        Position p;
        Double px;
        synchronized (this) {
            regime.put(c.symbol(), d.regime().name());
            p = positions.get(c.symbol());
            px = prices.get(c.binance());
        }
        if (px == null) {
            return;
        }
        if (p != null) {
            if (!p.range() && d.exitLong()) {
                exit(c, p, px, "TREND_LOST", now);
            } else {
                note(c, "HOLDING");
            }
            return;
        }
        Strategy.Setup s = d.setup();
        if (s == null) {
            note(c, d.reason());
            return;
        }
        if (s.side() != Side.LONG) {
            note(c, "SPOT_LONG_ONLY");
            return;
        }
        if (s.validUntilMs() < now) {
            note(c, "SETUP_EXPIRED");
            return;
        }
        String block = blocked(c, now);
        if (block != null) {
            note(c, block);
            return;
        }
        enter(c, s, px, now);
    }

    private synchronized String blocked(Coin c, long now) {
        if (positions.size() >= MAX_OPEN) {
            return "MAX_OPEN";
        }
        if (cooldownUntil.getOrDefault(c.symbol(), 0L) > now) {
            return "COOLDOWN";
        }
        if (equity() < dayStartEquity * (1 - Risk.defaults().maxDailyLossPct() / 100)) {
            return "DAILY_LOSS_LIMIT";
        }
        return null;
    }

    private void enter(Coin c, Strategy.Setup s, double px, long now) {
        double stopDist = s.stopAtr() * s.atr();
        double usd;
        synchronized (this) {
            double eq = equity();
            double byRisk = stopDist > 0 ? eq * Risk.defaults().riskPerTradePct() / 100 / stopDist * px : 0;
            usd = Math.min(MAX_TRADE_USD, Math.min(byRisk, cash * 0.98));
        }
        if (!(usd >= MIN_TRADE_USD)) {
            note(c, "TOO_SMALL");
            return;
        }
        BigInteger in = BigDecimal.valueOf(usd).setScale(6, RoundingMode.DOWN).movePointRight(6).toBigInteger();
        ArbitrumQuoter.Quote q;
        try {
            q = quotes.quote(c, true, in);
        } catch (Exception e) {
            note(c, "DEX_NO_QUOTE");
            return;
        }
        double qty = new BigDecimal(q.amountOut()).movePointLeft(c.decimals()).doubleValue();
        if (!(qty > 0)) {
            note(c, "DEX_NO_QUOTE");
            return;
        }
        double fillPx = usd / qty;
        double gas = gasUsd(q);
        double stop = fillPx - stopDist;
        double target = fillPx + s.targetR() * stopDist;
        synchronized (this) {
            if (positions.containsKey(c.symbol()) || positions.size() >= MAX_OPEN) {
                return;
            }
            cash -= usd + gas;
            positions.put(c.symbol(), new Position(qty, fillPx, usd, gas, stop, target, s.range(), now));
            addFill(new Fill(now, c.symbol(), "BUY", qty, fillPx, usd, gas, px, (fillPx / px - 1) * 10_000, 0, s.reason()));
            lastReason.put(c.symbol(), "ENTERED");
            save();
        }
    }

    private void exit(Coin c, Position p, double px, String reason, long now) {
        BigInteger in = BigDecimal.valueOf(p.qty()).setScale(c.decimals(), RoundingMode.DOWN).movePointRight(c.decimals()).toBigInteger();
        ArbitrumQuoter.Quote q;
        try {
            q = quotes.quote(c, false, in);
        } catch (Exception e) {
            note(c, "DEX_NO_QUOTE_EXIT"); // tenta de novo no próximo ciclo (30 s)
            return;
        }
        double out = new BigDecimal(q.amountOut()).movePointLeft(6).doubleValue();
        double gas = gasUsd(q);
        double pnl = out - gas - p.entryUsd() - p.entryGas();
        synchronized (this) {
            if (positions.remove(c.symbol()) == null) {
                return;
            }
            cash += out - gas;
            double[] st = stats.computeIfAbsent(c.symbol(), k -> new double[4]);
            st[0]++;
            if (pnl > 0) {
                st[1]++;
            }
            st[2] += pnl;
            st[3] += gas + p.entryGas();
            if (reason.equals("STOP")) {
                cooldownUntil.put(c.symbol(), now + Risk.defaults().cooldownBarsAfterStop() * BAR_MS);
            }
            double fillPx = out / p.qty();
            addFill(new Fill(now, c.symbol(), "SELL", p.qty(), fillPx, out, gas, px, (px / fillPx - 1) * 10_000, pnl, reason));
            lastReason.put(c.symbol(), reason);
            save();
        }
    }

    private double gasUsd(ArbitrumQuoter.Quote q) {
        Double eth;
        synchronized (this) {
            eth = prices.get("ETHUSDT");
        }
        return eth == null ? 0 : DexVenue.gasUsd(q, eth);
    }

    private synchronized void note(Coin c, String reason) {
        lastReason.put(c.symbol(), reason);
    }

    private void addFill(Fill f) {
        fills.add(f);
        while (fills.size() > MAX_FILLS) {
            fills.remove(0);
        }
    }

    private void rollDay(long now) {
        long day = now / 86_400_000L * 86_400_000L;
        if (day != dayStartMs) {
            dayStartMs = day;
            dayStartEquity = equity();
        }
    }

    /** Caixa + posições pelo preço da Binance agora (ou o de entrada, sem preço). */
    synchronized double equity() {
        double e = cash;
        for (Coin c : COINS) {
            Position p = positions.get(c.symbol());
            if (p != null) {
                e += p.qty() * prices.getOrDefault(c.binance(), p.entryPx());
            }
        }
        return e;
    }

    // ---- leitura ------------------------------------------------------------------------------------------------------------------------------

    public synchronized ObjectNode status(ObjectNode out) {
        out.put("running", running);
        out.put("state", running ? state : "STOPPED");
        out.put("reason", running ? stateReason : "stopped");
        out.put("startedAtMs", startedAtMs);
        out.put("startBalance", START);
        out.put("maxTradeUsd", MAX_TRADE_USD);
        out.put("maxOpen", MAX_OPEN);
        out.put("cash", round2(cash));
        double eq = equity();
        out.put("equity", round2(eq));
        out.put("pnl", round2(eq - START));
        double trades = 0;
        double wins = 0;
        double gas = 0;
        ArrayNode coins = out.putArray("coins");
        for (Coin c : COINS) {
            ObjectNode o = coins.addObject();
            o.put("symbol", c.symbol());
            o.put("pair", c.binance());
            Double px = prices.get(c.binance());
            if (px != null) {
                o.put("price", px);
            }
            o.put("regime", regime.getOrDefault(c.symbol(), "UNKNOWN"));
            o.put("lastReason", lastReason.getOrDefault(c.symbol(), "WAITING_BAR"));
            double[] st = stats.getOrDefault(c.symbol(), new double[4]);
            o.put("trades", (int) st[0]);
            o.put("wins", (int) st[1]);
            o.put("pnl", round2(st[2]));
            o.put("gasUsd", round4(st[3]));
            trades += st[0];
            wins += st[1];
            gas += st[3];
            Position p = positions.get(c.symbol());
            if (p != null) {
                ObjectNode po = o.putObject("position");
                po.put("qty", p.qty());
                po.put("entryPx", p.entryPx());
                po.put("entryUsd", round2(p.entryUsd()));
                po.put("stop", p.stop());
                po.put("target", p.target());
                po.put("openedMs", p.openedMs());
                if (px != null) {
                    po.put("unrealized", round2(p.qty() * px - p.entryUsd() - p.entryGas()));
                }
            }
        }
        out.put("trades", (int) trades);
        out.put("wins", (int) wins);
        out.put("gasUsd", round4(gas));
        ArrayNode f = out.putArray("fills");
        for (int i = fills.size() - 1; i >= 0 && i >= fills.size() - 50; i--) {
            Fill x = fills.get(i);
            ObjectNode o = f.addObject();
            o.put("timeMs", x.timeMs());
            o.put("coin", x.coin());
            o.put("action", x.action());
            o.put("qty", x.qty());
            o.put("price", x.price());
            o.put("usd", round2(x.usd()));
            o.put("gasUsd", round4(x.gasUsd()));
            o.put("diffBps", Math.round(x.diffBps() * 10) / 10.0);
            o.put("pnl", round2(x.pnl()));
            o.put("reason", x.reason());
        }
        if (lastError != null) {
            out.put("lastError", lastError);
        }
        return out;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    // ---- estado ---------------------------------------------------------------------------------------------------------------------------------

    private void restore() {
        try {
            if (!Files.exists(stateFile)) {
                return;
            }
            Saved s = json.readValue(stateFile.toFile(), Saved.class);
            running = s.running();
            startedAtMs = s.startedAtMs();
            cash = s.cash();
            if (s.positions() != null) {
                for (Coin c : COINS) {
                    Position p = s.positions().get(c.symbol());
                    if (p != null) {
                        positions.put(c.symbol(), p);
                    }
                }
            }
            if (s.fills() != null) {
                fills.addAll(s.fills());
            }
            if (s.stats() != null) {
                s.stats().forEach((k, v) -> {
                    if (v != null && v.length == 4) {
                        stats.put(k, v);
                    }
                });
            }
            if (s.cooldownUntil() != null) {
                cooldownUntil.putAll(s.cooldownUntil());
            }
            dayStartMs = s.dayStartMs();
            dayStartEquity = s.dayStartEquity();
        } catch (Exception e) {
            byx.service.Log.event("bot_multi", "state_unreadable");
        }
    }

    private void save() {
        try {
            Files.createDirectories(stateFile.getParent());
            Saved s = new Saved(1, running, startedAtMs, cash, positions, fills, stats, dayStartMs, dayStartEquity, cooldownUntil);
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.write(tmp, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(s));
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            byx.service.Log.event("bot_multi", "state_not_saved");
        }
    }

    @Override
    public void close() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
