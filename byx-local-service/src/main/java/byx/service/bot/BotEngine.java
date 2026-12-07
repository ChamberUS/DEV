package byx.service.bot;

import byx.service.market.Allowlist;
import byx.service.market.HttpGet;
import byx.service.market.MarketView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Motor do primeiro bot BYX ("BYX Pilot", EXPERIMENTAL) no modo DEMO: carteira simulada de US$ 500.000 (US$ 250.000 Spot + US$ 250.000 Futuros 1x)
 * operando ETHUSDT com dados públicos reais. Sinal em velas de 15 min ({@link Strategy}), momento de entrada pelo fluxo do book ({@link Micro}),
 * limites de {@link Risk}, execução e contabilidade em {@link PaperBroker}. Nenhuma ordem real sai deste motor.
 */
public final class BotEngine implements AutoCloseable {
    public static final long BAR_MS = TimeUnit.MINUTES.toMillis(15);
    public static final double DEMO_BALANCE = 500_000;
    static final long TICK_MS = 250;
    static final long SPOT_POLL_MS = 2_000;
    static final long SPOT_MAX_AGE_MS = 10_000;
    static final long HISTORY_RETRY_MS = 30_000;
    static final long FUNDING_MS = TimeUnit.HOURS.toMillis(8);
    static final int MAX_BARS = 400;
    static final int STATE_VERSION = 1;

    public enum State { STOPPED, WARMING_UP, RUNNING, DATA_STALE }

    /** DEMO: carteira simulada Spot + Futuros. REAL: conta Binance Spot do usuário (só compra), com orçamento definido ao armar. */
    public enum Mode { DEMO, REAL }

    static final long STOP_CHECK_MS = 3_000;

    /** O motor pede o feed público só enquanto roda (mesma regra de um assinante do painel). */
    public interface FeedLease {
        void acquire();

        void release();
    }

    private final Supplier<MarketView> view;
    private final FeedLease lease;
    private final HttpGet http;
    private final Path stateFile;
    private final Clock clock;
    private Strategy strategy = new Strategy(Strategy.Params.defaults(), BAR_MS);
    /** Ritmo: ACTIVE (faixa + tendência, só DEMO) ou SELECTIVE (só tendência; sempre no REAL). */
    private String pace = "SELECTIVE";
    private String restoredPace;
    private final Risk risk = Risk.defaults();
    private final Micro micro = new Micro(Micro.Config.defaults());
    private final HypeGuard hype = new HypeGuard(HypeGuard.Config.defaults());
    private HypeGuard.Assessment lastHype;
    private final ObjectMapper json = new ObjectMapper();
    private final ScheduledExecutorService timer;

    private PaperBroker broker;
    private boolean running;
    private long startedAtMs;
    private State state = State.STOPPED;
    private String stateReason = "stopped";
    private final List<Bar> bars = new ArrayList<>();
    private boolean needsHistory = true;
    private long historyNotBeforeMs;
    private Strategy.Decision lastDecision;
    private Strategy.Setup pending;
    private String entryGate = "NO_SETUP";
    private Micro.Snapshot lastMicro;
    private volatile double spotBid = Double.NaN;
    private volatile double spotAsk = Double.NaN;
    private volatile long spotAtMs;
    private volatile long spotNotBeforeMs;
    private long fundingEpoch = -1;
    private boolean dirty;
    private long savedAtMs;
    private ScheduledFuture<?> ticking;
    private ScheduledFuture<?> spotPolling;

    /** Diário do bot: o que ele concluiu e fez, em códigos estáveis (o painel traduz). Só em memória; os fills restaurados entram como eventos. */
    public record Event(long timeMs, String kind, String code, String side, String market, double price, double pnl) {
    }

    static final int JOURNAL_MAX = 60;
    private final java.util.ArrayDeque<Event> journal = new java.util.ArrayDeque<>();
    private int fillsJournaled;
    private String journaledState;
    private String journaledHype;
    private String journaledGate;
    private long waitJournaledMs;

    private final Mode mode;
    private final java.util.Set<Market> markets;
    private double budget;
    /** DEMO: valor em US$ por operação escolhido pelo usuário (0 = automático, pelo risco de cada operação). */
    private double tradeUsd;
    private long stopCheckedMs;
    /** DEMO: onde o Spot é executado na simulação. BINANCE = preço da Binance; ARBITRUM_DEX = cotação real da Uniswap na Arbitrum (fase 3). */
    public static final java.util.Set<String> VENUES = java.util.Set.of("BINANCE", "ARBITRUM_DEX");
    private String venueChoice = "BINANCE";
    private Venue dex;

    public BotEngine(Supplier<MarketView> view, FeedLease lease, HttpGet http, Path stateFile, Clock clock, boolean ownThreads) {
        this(Mode.DEMO, view, lease, http, stateFile, clock, ownThreads);
    }

    public BotEngine(Mode mode, Supplier<MarketView> view, FeedLease lease, HttpGet http, Path stateFile, Clock clock, boolean ownThreads) {
        this.mode = mode;
        this.markets = mode == Mode.DEMO ? java.util.EnumSet.allOf(Market.class) : java.util.EnumSet.of(Market.SPOT);
        this.view = view;
        this.lease = lease;
        this.http = http;
        this.stateFile = stateFile;
        this.clock = clock;
        this.timer = ownThreads ? Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "byx-bot");
            t.setDaemon(true);
            return t;
        }) : null;
        this.broker = mode == Mode.DEMO ? new PaperBroker(DEMO_BALANCE / 2, DEMO_BALANCE / 2) : new PaperBroker(0, 0);
        restore();
        // DEMO começa no ATIVO (para ver o bot trabalhar); o REAL é sempre SELETIVO
        applyPace(mode == Mode.REAL ? "SELECTIVE" : restoredPace == null ? "ACTIVE" : restoredPace);
    }

    public synchronized boolean running() {
        return running;
    }

    public Mode mode() {
        return mode;
    }

    /** REAL: liga a execução na corretora (credenciais verificadas). Sem ela, o REAL não arma nem volta sozinho. */
    public synchronized void attachVenue(Venue v) {
        broker.venue(v);
    }

    /** DEMO: oferece a execução simulada na DEX (o ServiceMain liga; sem ela, só BINANCE existe). Reaplica a escolha salva. */
    public synchronized void offerDex(byx.service.dex.ArbitrumQuoter quoter) {
        if (mode != Mode.DEMO) {
            throw new IllegalStateException("demo only");
        }
        dex = new DexVenue(quoter, clock::millis);
        applyVenue();
    }

    /** DEMO: BINANCE ou ARBITRUM_DEX. Vale a partir da próxima execução (uma posição aberta sai pelo local escolhido agora). */
    public synchronized void setVenue(String next) {
        if (mode != Mode.DEMO) {
            throw new IllegalStateException("demo only");
        }
        if (!VENUES.contains(next) || "ARBITRUM_DEX".equals(next) && dex == null) {
            throw new IllegalArgumentException(next);
        }
        venueChoice = next;
        applyVenue();
        dirty = true;
        save(true);
    }

    public synchronized boolean dexAvailable() {
        return dex != null;
    }

    public synchronized String venue() {
        return venueChoice;
    }

    private void applyVenue() {
        if (mode == Mode.DEMO) {
            broker.venue("ARBITRUM_DEX".equals(venueChoice) && dex != null ? dex : Venue.PAPER);
        }
    }

    public synchronized boolean venueAttached() {
        return broker.venue().real();
    }

    /**
     * REAL: arma o bot com um orçamento em USDT (o máximo que ele pode usar). Sem posição aberta, o livro-caixa é rebaseado para o orçamento;
     * com posição aberta, o orçamento só vale a partir da próxima entrada.
     */
    /** DEMO: quanto colocar em cada operação (US$); 0 volta ao automático. Vale a partir da próxima entrada. */
    public synchronized void setTradeUsd(double usd) {
        if (mode == Mode.REAL) {
            throw new IllegalStateException("demo only");
        }
        tradeUsd = usd > 0 ? usd : 0;
        dirty = true;
        save(true);
    }

    /** DEMO: ACTIVE ou SELECTIVE. Recalcula a decisão sobre as velas já carregadas (sem esperar a próxima vela). */
    public synchronized void setPace(String next) {
        if (mode == Mode.REAL && !"SELECTIVE".equals(next)) {
            throw new IllegalStateException("real is selective only");
        }
        if (!"ACTIVE".equals(next) && !"SELECTIVE".equals(next)) {
            throw new IllegalArgumentException(next);
        }
        applyPace(next);
        dirty = true;
        save(true);
    }

    private void applyPace(String next) {
        boolean changed = !next.equals(pace);
        pace = next;
        strategy = new Strategy("ACTIVE".equals(next) ? Strategy.Params.active() : Strategy.Params.defaults(), BAR_MS);
        if (changed && bars.size() >= strategy.params().warmup()) {
            lastDecision = strategy.onBarClose(bars);
        }
    }

    public synchronized String pace() {
        return pace;
    }

    public synchronized double tradeUsd() {
        return tradeUsd;
    }

    public synchronized void arm(double budgetUsd) {
        if (mode != Mode.REAL || !broker.venue().real()) {
            throw new IllegalStateException("REAL_NOT_CONNECTED");
        }
        PaperBroker.Account a = broker.account(Market.SPOT);
        budget = budgetUsd;
        if (a.position == null) {
            a.startBalance = budgetUsd;
            a.cash = budgetUsd;
            a.dayStartEquity = budgetUsd;
            a.dayStartMs = 0;
            a.peakEquity = budgetUsd;
        }
        start();
    }

    /** Botão de emergência: para o bot e fecha tudo a mercado (cancelando o stop na corretora). Devolve quantas posições fechou. */
    public synchronized int kill() {
        stop();
        return flatten();
    }

    public synchronized String lastError() {
        return broker.lastError();
    }

    /** Volta a rodar se o DEMO estava ligado quando o serviço parou. */
    public synchronized void resumeIfRunning() {
        if (running) {
            if (mode == Mode.REAL && !broker.venue().real()) {
                running = false; // sem credenciais verificadas não volta (o arquivo segue dizendo que estava ligado)
                return;
            }
            running = false;
            start();
        }
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        if (mode == Mode.REAL && !broker.venue().real()) {
            throw new IllegalStateException("REAL_NOT_CONNECTED");
        }
        running = true;
        startedAtMs = clock.millis();
        state = State.WARMING_UP;
        stateReason = "loading_history";
        needsHistory = true;
        historyNotBeforeMs = 0;
        lease.acquire();
        note(startedAtMs, "STATE", "STARTED", null, null, Double.NaN, Double.NaN);
        journaledState = State.WARMING_UP.name();
        if (timer != null) {
            ticking = timer.scheduleWithFixedDelay(this::safeTick, 0, TICK_MS, TimeUnit.MILLISECONDS);
            spotPolling = timer.scheduleWithFixedDelay(this::pollSpot, 0, SPOT_POLL_MS, TimeUnit.MILLISECONDS);
        }
        dirty = true;
        save(true);
    }

    /** Parar não fecha posições: elas ficam na carteira (e sem stop vigiado) até o bot voltar ou o usuário zerar. */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        if (ticking != null) {
            ticking.cancel(false);
            spotPolling.cancel(false);
        }
        lease.release();
        state = State.STOPPED;
        stateReason = "stopped";
        pending = null;
        journalFills();
        note(clock.millis(), "STATE", "STOPPED", null, null, Double.NaN, Double.NaN);
        journaledState = null;
        journaledHype = null;
        journaledGate = null;
        dirty = true;
        save(true);
    }

    /** Zera o DEMO: fecha o que estiver aberto (sem contabilizar) e volta aos US$ 500.000. */
    public synchronized void reset() {
        if (mode != Mode.DEMO) {
            throw new IllegalStateException("DEMO_ONLY");
        }
        broker = new PaperBroker(DEMO_BALANCE / 2, DEMO_BALANCE / 2);
        applyVenue();
        pending = null;
        lastDecision = null;
        journal.clear();
        fillsJournaled = 0;
        note(clock.millis(), "STATE", "RESET", null, null, Double.NaN, Double.NaN);
        dirty = true;
        save(true);
    }

    /** Fecha agora as posições abertas a mercado (botão do usuário). */
    public synchronized int flatten() {
        MarketView v = view.get();
        int n = 0;
        if (markets.contains(Market.FUTURES) && broker.account(Market.FUTURES).position != null && !v.bids().isEmpty() && !v.asks().isEmpty()) {
            n += broker.close(clock.millis(), Market.FUTURES, v.bids().get(0)[0], v.asks().get(0)[0], "USER_FLATTEN") != null ? 1 : 0;
        }
        if (broker.account(Market.SPOT).position != null && spotFresh(clock.millis())) {
            n += broker.close(clock.millis(), Market.SPOT, spotBid, spotAsk, "USER_FLATTEN") != null ? 1 : 0;
        }
        pending = null;
        dirty = true;
        save(true);
        return n;
    }

    private void safeTick() {
        try {
            tick();
        } catch (RuntimeException e) {
            byx.service.Log.event("bot", "tick_error");
        }
    }

    synchronized void tick() {
        if (!running) {
            return;
        }
        long now = clock.millis();
        MarketView v = view.get();
        boolean live = v.feed() == MarketView.Feed.LIVE && v.book() == MarketView.BookState.LIVE && !v.bids().isEmpty() && !v.asks().isEmpty();
        if (live) {
            micro.onBook(now, v.bids(), v.asks());
        }
        for (Market m : Market.values()) {
            rollDay(broker.account(m), now, m == Market.SPOT ? spotMid() : mid(v));
        }
        if (needsHistory) {
            if (now >= historyNotBeforeMs) {
                loadHistory(now);
            }
        } else {
            absorb(v.candles(), now);
        }
        if (!live) {
            state = needsHistory ? State.WARMING_UP : State.DATA_STALE;
            stateReason = "futures_feed_" + v.feed().name().toLowerCase();
            save(false);
            return;
        }
        double fBid = v.bids().get(0)[0];
        double fAsk = v.asks().get(0)[0];
        if (markets.contains(Market.FUTURES)) {
            manage(Market.FUTURES, fBid, fAsk, now);
            funding(now, v);
        }
        if (spotFresh(now)) {
            manage(Market.SPOT, spotBid, spotAsk, now);
        }
        List<double[]> trades = new ArrayList<>();
        for (MarketView.Trade t : v.trades()) {
            trades.add(new double[] {t.timeMs(), t.qty(), t.buy() ? 1 : 0});
        }
        lastMicro = micro.snapshot(now, v.updatedAtMs() > 0 ? v.updatedAtMs() : now, trades);
        lastHype = assessHype(now, v);
        if (lastHype.level() == HypeGuard.Level.EXTREME) {
            tighten(Market.FUTURES, fBid, fAsk);
            if (spotFresh(now)) {
                tighten(Market.SPOT, spotBid, spotAsk);
            }
        }
        if (pending != null && now > pending.validUntilMs()) {
            entryGate = "SETUP_EXPIRED";
            note(now, "WAIT", "SETUP_EXPIRED", pending.side().name(), null, Double.NaN, Double.NaN);
            journaledGate = null;
            pending = null;
        }
        if (pending != null) {
            String gate = micro.gate(pending.side(), lastMicro);
            if (gate == null) {
                String fut = markets.contains(Market.FUTURES) ? hype.blocks(lastHype, Market.FUTURES, pending.side()) : "MARKET_DISABLED";
                String spot = Market.SPOT.allows(pending.side()) ? hype.blocks(lastHype, Market.SPOT, pending.side()) : "SPOT_LONG_ONLY";
                if (fut != null && spot != null) {
                    gate = markets.contains(Market.FUTURES) ? fut : spot; // bloqueado onde opera: espera (o setup segue válido até expirar)
                } else {
                    if (fut == null) {
                        enter(pending, Market.FUTURES, fBid, fAsk, now);
                    }
                    if (spot == null && spotFresh(now)) {
                        enter(pending, Market.SPOT, spotBid, spotAsk, now);
                    }
                    pending = null;
                }
            }
            entryGate = gate == null ? "ENTERED" : gate;
            if (gate != null && !gate.equals("MICRO_WARMUP") && !gate.equals(journaledGate) && now - waitJournaledMs >= 30_000) { // fluxo oscila a cada tick: no máximo um aviso a cada 30 s
                journaledGate = gate;
                waitJournaledMs = now;
                note(now, "WAIT", gate, pending == null ? null : pending.side().name(), null, Double.NaN, Double.NaN);
            } else if (gate == null) {
                journaledGate = null;
            }
        }
        if (needsHistory) {
            state = State.WARMING_UP;
            stateReason = "loading_history";
        } else if (bars.size() < strategy.params().warmup()) {
            state = State.WARMING_UP;
            stateReason = "indicator_warmup";
        } else {
            state = State.RUNNING;
            stateReason = spotFresh(now) ? "ok" : "spot_quote_stale";
        }
        for (Market m : Market.values()) {
            PaperBroker.Account a = broker.account(m);
            double eq = a.equity(m == Market.SPOT ? spotMid() : mid(v));
            if (eq > a.peakEquity) {
                a.peakEquity = eq;
            }
            if (a.peakEquity > 0) {
                a.maxDrawdownPct = Math.max(a.maxDrawdownPct, (a.peakEquity - eq) / a.peakEquity * 100);
            }
        }
        journalTick(now);
        save(false);
    }

    /** Mudanças de estado e de nível de hype viram eventos (só quando mudam); fills novos viram entradas/saídas. */
    private void journalTick(long now) {
        if (!state.name().equals(journaledState)) {
            journaledState = state.name();
            note(now, "STATE", state.name(), null, null, Double.NaN, Double.NaN);
        }
        if (lastHype != null && !lastHype.level().name().equals(journaledHype)) {
            boolean first = journaledHype == null;
            journaledHype = lastHype.level().name();
            if (!first || lastHype.level() != HypeGuard.Level.CALM) {
                note(now, "HYPE", journaledHype, null, null, Double.NaN, Double.NaN);
            }
        }
        journalFills();
    }

    private void journalFills() {
        List<PaperBroker.Fill> fills = broker.fills();
        if (fillsJournaled > fills.size()) {
            fillsJournaled = 0;
        }
        for (int i = fillsJournaled; i < fills.size(); i++) {
            PaperBroker.Fill f = fills.get(i);
            if (!f.action().equals("FUNDING")) {
                note(f.timeMs(), f.action(), f.reason(), f.side().name(), f.market().name(), f.price(), f.action().equals("CLOSE") ? f.pnl() - f.fee() : Double.NaN);
            }
        }
        fillsJournaled = fills.size();
    }

    private void note(long now, String kind, String code, String side, String market, double price, double pnl) {
        journal.addLast(new Event(now, kind, code, side, market, price, pnl));
        while (journal.size() > JOURNAL_MAX) {
            journal.removeFirst();
        }
    }

    /** Fechamento de vela: o que a estratégia concluiu e, se armou, o lado. */
    private void journalDecision(long now, Strategy.Decision d) {
        if (d.setup() != null) {
            note(now, "SETUP", d.reason(), d.setup().side().name(), null, d.close(), Double.NaN);
        } else {
            note(now, "BAR", d.reason(), null, null, d.close(), Double.NaN);
        }
        journaledGate = null;
    }

    /** Eventos mais novos primeiro. */
    public synchronized List<Event> journal() {
        List<Event> out = new ArrayList<>(journal);
        java.util.Collections.reverse(out);
        return out;
    }

    private void manage(Market m, double bid, double ask, long now) {
        PaperBroker.Account a = broker.account(m);
        PaperBroker.Position p = a.position;
        if (p == null) {
            return;
        }
        double exitPx = p.side == Side.LONG ? bid : ask;
        if (broker.venue().real()) {
            // o stop vive NA CORRETORA: confere se executou (não vende de novo); só fecha por conta própria se o preço furou o limite do stop
            if (now - stopCheckedMs >= STOP_CHECK_MS) {
                stopCheckedMs = now;
                try {
                    Venue.Exec ex = broker.venue().stopFill(p);
                    if (ex != null) {
                        p.stopOrderId = 0;
                        broker.book(now, m, ex, "STOP_LOSS");
                        a.cooldownUntilMs = now + risk.cooldownBarsAfterStop() * BAR_MS;
                        dirty = true;
                        return;
                    }
                } catch (Venue.VenueException e) {
                    // sem resposta agora: tenta de novo no próximo intervalo
                }
            }
            boolean gapped = exitPx <= p.stop * (1 - 2 * RealSpotVenue.STOP_LIMIT_SLACK);
            boolean target = exitPx >= p.target;
            if (gapped || target || p.stopOrderId == 0) {
                if (broker.close(now, m, bid, ask, gapped ? "STOP_LOSS" : target ? "TAKE_PROFIT" : "PROTECTION_FAILED") != null) {
                    if (gapped) {
                        a.cooldownUntilMs = now + risk.cooldownBarsAfterStop() * BAR_MS;
                    }
                    dirty = true;
                }
            }
            return;
        }
        boolean stopHit = p.side == Side.LONG ? exitPx <= p.stop : exitPx >= p.stop;
        boolean targetHit = p.side == Side.LONG ? exitPx >= p.target : exitPx <= p.target;
        if (stopHit || targetHit) {
            broker.close(now, m, bid, ask, stopHit ? "STOP_LOSS" : "TAKE_PROFIT");
            if (stopHit) {
                a.cooldownUntilMs = now + risk.cooldownBarsAfterStop() * BAR_MS;
            }
            dirty = true;
        }
    }

    private void enter(Strategy.Setup s, Market m, double bid, double ask, long now) {
        if (!m.allows(s.side()) || !markets.contains(m)) {
            return;
        }
        PaperBroker.Account a = broker.account(m);
        if (a.position != null || now < a.cooldownUntilMs || a.entriesToday >= risk.maxEntriesPerDay()) {
            return;
        }
        double px = s.side() == Side.LONG ? ask : bid;
        double equity = a.equity(px);
        if (a.dayStartEquity > 0 && (a.dayStartEquity - equity) / a.dayStartEquity * 100 >= risk.maxDailyLossPct()) {
            return;
        }
        double stopDist = s.stopAtr() * s.atr();
        if (s.targetR() < risk.minRiskReward()) {
            return;
        }
        double stop = px - s.side().sign() * stopDist;
        double target = px + s.side().sign() * s.targetR() * stopDist;
        double qty = (tradeUsd > 0 && mode == Mode.DEMO ? Math.min(tradeUsd / px, a.cash * 0.98 / px) : risk.quantity(equity, a.cash, px, stopDist))
                * (lastHype == null ? 1 : lastHype.sizeFactor(hype.config()));
        if (broker.open(now, m, s.side(), qty, bid, ask, stop, target, s.reason()) != null) {
            if (a.position != null) {
                a.position.kind = s.range() ? "RANGE" : "TREND";
            }
            dirty = true;
            if (broker.venue().real()) {
                protectOrClose(m, now, bid, ask);
            }
        }
    }

    private HypeGuard.Assessment assessHype(long now, MarketView v) {
        List<HypeGuard.Minute> minutes = new ArrayList<>();
        for (MarketView.Candle c : v.candles()) {
            minutes.add(new HypeGuard.Minute(c.openMs(), c.open(), c.high(), c.low(), c.close(), c.volume()));
        }
        double atr = lastDecision == null ? Double.NaN : lastDecision.atr();
        Bar last = bars.isEmpty() ? null : bars.get(bars.size() - 1);
        double spread = lastMicro == null ? 0 : lastMicro.spreadBps();
        return hype.assess(now, minutes, atr, last, v.fundingRate(), Double.isFinite(spread) ? spread : 0);
    }

    /** Hype extremo: aperta o stop para tightenAtr × ATR do preço atual quando isso protege mais que o stop vigente (nunca afrouxa). */
    /** REAL: posição sem stop na corretora não fica aberta. */
    private void protectOrClose(Market m, long now, double bid, double ask) {
        PaperBroker.Position p = broker.account(m).position;
        try {
            broker.venue().protect(p);
        } catch (Venue.VenueException e) {
            byx.service.Log.event("bot", "protect_failed " + e.code);
            broker.close(now, m, bid, ask, "PROTECTION_FAILED");
        }
        dirty = true;
    }

    private void tighten(Market m, double bid, double ask) {
        PaperBroker.Position p = broker.account(m).position;
        double atr = lastDecision == null ? Double.NaN : lastDecision.atr();
        if (p == null || !(atr > 0)) {
            return;
        }
        double d = hype.config().tightenAtr() * atr;
        if (broker.venue().real()) {
            // trocar o stop na corretora custa duas chamadas: só quando melhora pelo menos 0,25 ATR
            if (p.side == Side.LONG && bid - d > p.stop + 0.25 * atr) {
                p.stop = bid - d;
                protectOrClose(m, clock.millis(), bid, ask);
            }
            return;
        }
        if (p.side == Side.LONG && bid - d > p.stop) {
            p.stop = bid - d;
            dirty = true;
        } else if (p.side == Side.SHORT && ask + d < p.stop) {
            p.stop = ask + d;
            dirty = true;
        }
    }

    private void funding(long now, MarketView v) {
        long epoch = now / FUNDING_MS;
        if (fundingEpoch < 0) {
            fundingEpoch = epoch;
            return;
        }
        if (epoch != fundingEpoch) {
            fundingEpoch = epoch;
            if (v.fundingRate() != null && v.mark() != null) {
                broker.applyFunding(now, v.fundingRate(), v.mark());
                dirty = true;
            }
        }
    }

    private void rollDay(PaperBroker.Account a, long now, double mark) {
        long day = now - Math.floorMod(now, TimeUnit.DAYS.toMillis(1));
        if (a.dayStartMs != day) {
            a.dayStartMs = day;
            a.dayStartEquity = a.equity(mark);
            a.entriesToday = 0;
            dirty = true;
        }
    }

    // ---- velas ---------------------------------------------------------------------------------------------------------

    private void loadHistory(long now) {
        historyNotBeforeMs = now + HISTORY_RETRY_MS;
        try {
            HttpGet.Response r = http.get(Allowlist.REST_KLINES_15M);
            if (r.status() != 200) {
                stateReason = "history_http_" + r.status();
                return;
            }
            JsonNode arr = json.readTree(r.body());
            List<Bar> loaded = new ArrayList<>();
            for (JsonNode k : arr) {
                long close = k.get(6).asLong();
                if (close >= now) {
                    continue; // vela ainda em formação
                }
                loaded.add(new Bar(k.get(0).asLong(), k.get(1).asDouble(), k.get(2).asDouble(), k.get(3).asDouble(), k.get(4).asDouble(), k.get(5).asDouble()));
            }
            if (loaded.isEmpty()) {
                stateReason = "history_empty";
                return;
            }
            bars.clear();
            bars.addAll(loaded);
            trim();
            needsHistory = false;
            lastDecision = strategy.onBarClose(bars);
            journalDecision(now, lastDecision);
            if (lastDecision.setup() != null && now <= lastDecision.setup().validUntilMs()) {
                pending = lastDecision.setup();
            }
        } catch (IOException | RuntimeException e) {
            stateReason = "history_unavailable";
        }
    }

    /** Fecha velas de 15 min a partir das velas de 1 min do feed. Falta de minuto ou de intervalo → recarrega o histórico. */
    void absorb(List<MarketView.Candle> minutes, long now) {
        if (minutes.isEmpty() || bars.isEmpty()) {
            return;
        }
        long lastClosed = bars.get(bars.size() - 1).openMs();
        long current = bucket(minutes.get(minutes.size() - 1).openMs());
        for (long b = lastClosed + BAR_MS; b < current; b += BAR_MS) {
            double o = 0, h = Double.NEGATIVE_INFINITY, l = Double.POSITIVE_INFINITY, c = 0, vol = 0;
            int n = 0;
            for (MarketView.Candle m : minutes) {
                if (bucket(m.openMs()) == b) {
                    if (n == 0) {
                        o = m.open();
                    }
                    h = Math.max(h, m.high());
                    l = Math.min(l, m.low());
                    c = m.close();
                    vol += m.volume();
                    n++;
                }
            }
            if (n < BAR_MS / 60_000) {
                needsHistory = true; // minuto faltando (feed caiu/religou): o histórico oficial resolve
                historyNotBeforeMs = 0;
                return;
            }
            bars.add(new Bar(b, o, h, l, c, vol));
            trim();
            onBarClose(now);
        }
    }

    private void onBarClose(long now) {
        Strategy.Decision d = strategy.onBarClose(bars);
        lastDecision = d;
        journalDecision(now, d);
        MarketView v = view.get();
        boolean fut = !v.bids().isEmpty() && !v.asks().isEmpty();
        for (Market m : Market.values()) {
            PaperBroker.Position p = broker.account(m).position;
            if (p == null) {
                continue;
            }
            // operação de faixa não sai por "quebra de tendência": só no stop ou no alvo
            boolean exit = !"RANGE".equals(p.kind) && (p.side == Side.LONG ? d.exitLong() : d.exitShort());
            if (!exit) {
                continue;
            }
            if (m == Market.FUTURES && fut) {
                broker.close(now, m, v.bids().get(0)[0], v.asks().get(0)[0], "TREND_EXIT");
            } else if (m == Market.SPOT && spotFresh(now)) {
                broker.close(now, m, spotBid, spotAsk, "TREND_EXIT");
            }
            dirty = true;
        }
        pending = d.setup();
        entryGate = pending == null ? d.reason() : "WAITING_FLOW";
    }

    private static long bucket(long openMs) {
        return openMs - Math.floorMod(openMs, BAR_MS);
    }

    private void trim() {
        while (bars.size() > MAX_BARS) {
            bars.remove(0);
        }
    }

    // ---- Spot -----------------------------------------------------------------------------------------------------------

    void pollSpot() {
        long now = clock.millis();
        if (now < spotNotBeforeMs) {
            return;
        }
        try {
            HttpGet.Response r = http.get(Allowlist.SPOT_BOOK_TICKER);
            if (r.status() == 429 || r.status() == 418) {
                spotNotBeforeMs = now + Math.max(60_000, r.retryAfterSec() * 1000);
                return;
            }
            if (r.status() != 200) {
                return;
            }
            JsonNode t = json.readTree(r.body());
            double b = t.path("bidPrice").asDouble(Double.NaN);
            double a = t.path("askPrice").asDouble(Double.NaN);
            if (b > 0 && a > b) {
                spotBid = b;
                spotAsk = a;
                spotAtMs = now;
            }
        } catch (IOException | RuntimeException e) {
            // sem cotação nova: a idade da cotação já bloqueia entradas no Spot
        }
    }

    private boolean spotFresh(long now) {
        return spotBid > 0 && now - spotAtMs <= SPOT_MAX_AGE_MS;
    }

    private double spotMid() {
        return spotBid > 0 ? (spotBid + spotAsk) / 2 : Double.NaN;
    }

    private static double mid(MarketView v) {
        if (!v.bids().isEmpty() && !v.asks().isEmpty()) {
            return (v.bids().get(0)[0] + v.asks().get(0)[0]) / 2;
        }
        return v.last() == null ? Double.NaN : v.last();
    }

    // ---- estado para o painel ----------------------------------------------------------------------------------------

    public synchronized ObjectNode status(ObjectNode out) {
        long now = clock.millis();
        MarketView v = view.get();
        out.put("bot", "BYX Pilot");
        out.put("experimental", true);
        out.put("mode", mode.name());
        if (mode == Mode.REAL) {
            ObjectNode r = out.putObject("real");
            r.put("connected", broker.venue().real());
            r.put("budget", budget > 0 ? budget : broker.account(Market.SPOT).startBalance);
            if (broker.lastError() != null) {
                r.put("lastError", broker.lastError());
            }
        }
        out.put("symbol", Allowlist.SYMBOL);
        out.put("running", running);
        out.put("tradeUsd", tradeUsd);
        out.put("pace", pace);
        if (mode == Mode.DEMO) {
            out.put("venue", venueChoice);
            out.put("dexAvailable", dex != null);
            if (dex instanceof DexVenue d && "ARBITRUM_DEX".equals(venueChoice)) {
                d.status(out.putObject("dex"));
            }
        }
        out.put("state", running ? state.name() : State.STOPPED.name());
        out.put("reason", running ? stateReason : "stopped");
        out.put("startedAtMs", startedAtMs);
        out.put("nowMs", now);
        out.put("barMinutes", BAR_MS / 60_000);
        out.put("barsLoaded", bars.size());
        out.put("warmupBars", strategy.params().warmup());
        double fMid = mid(v);
        put(out, "futuresMid", fMid);
        put(out, "spotMid", spotMid());
        out.put("spotQuoteAgeMs", spotAtMs == 0 ? -1 : now - spotAtMs);
        if (v.fundingRate() != null) {
            out.put("fundingRate", v.fundingRate());
        }
        ObjectNode sig = out.putObject("signal");
        if (lastDecision != null) {
            sig.put("barOpenMs", lastDecision.barOpenMs());
            sig.put("regime", lastDecision.regime().name());
            sig.put("reason", lastDecision.reason());
            put(sig, "close", lastDecision.close());
            put(sig, "emaFast", lastDecision.emaFast());
            put(sig, "emaSlow", lastDecision.emaSlow());
            put(sig, "smaMacro", lastDecision.smaMacro());
            put(sig, "atr", lastDecision.atr());
        } else {
            sig.put("regime", Strategy.Regime.UNKNOWN.name());
            sig.put("reason", "NO_DECISION_YET");
        }
        sig.put("entryGate", entryGate);
        if (pending != null) {
            ObjectNode p = sig.putObject("pending");
            p.put("side", pending.side().name());
            p.put("validUntilMs", pending.validUntilMs());
        }
        if (lastMicro != null) {
            ObjectNode m = out.putObject("micro");
            put(m, "ofi3s", lastMicro.ofi());
            put(m, "micropriceEdgeBps", lastMicro.micropriceEdgeBps());
            put(m, "spreadBps", lastMicro.spreadBps());
            put(m, "tradeImbalance", lastMicro.tradeImbalance());
        }
        if (lastHype != null) {
            ObjectNode h = out.putObject("hype");
            h.put("level", lastHype.level().name());
            ArrayNode r = h.putArray("reasons");
            lastHype.reasons().forEach(r::add);
            put(h, "volumeRatio", lastHype.volumeRatio());
            put(h, "moveAtr", lastHype.moveAtr());
            put(h, "rangeAtr", lastHype.rangeAtr());
            h.put("funding", lastHype.funding());
            h.put("sizeFactor", lastHype.sizeFactor(hype.config()));
            h.put("blockedUntilMs", lastHype.blockedUntilMs());
        }
        double totalStart = 0;
        double totalEquity = 0;
        ArrayNode accs = out.putArray("accounts");
        for (Market mk : markets) {
            PaperBroker.Account a = broker.account(mk);
            double mark = mk == Market.SPOT ? spotMid() : fMid;
            double eq = a.equity(mark);
            totalStart += a.startBalance;
            totalEquity += eq;
            ObjectNode o = accs.addObject();
            o.put("market", mk.name());
            o.put("startBalance", a.startBalance);
            o.put("cash", a.cash);
            put(o, "equity", eq);
            put(o, "pnl", eq - a.startBalance);
            put(o, "pnlPct", (eq - a.startBalance) / a.startBalance * 100);
            o.put("realizedPnl", a.realizedPnl);
            o.put("fees", a.fees);
            o.put("funding", a.funding);
            o.put("trades", a.trades);
            o.put("wins", a.wins);
            o.put("entriesToday", a.entriesToday);
            o.put("maxDrawdownPct", a.maxDrawdownPct);
            put(o, "dayStartEquity", a.dayStartEquity > 0 ? a.dayStartEquity : a.startBalance);
            put(o, "peakEquity", a.peakEquity > 0 ? a.peakEquity : a.startBalance);
            o.put("cooldownUntilMs", a.cooldownUntilMs);
            if (a.position != null) {
                PaperBroker.Position p = a.position;
                ObjectNode po = o.putObject("position");
                po.put("side", p.side.name());
                po.put("qty", p.qty);
                po.put("entry", p.entry);
                po.put("stop", p.stop);
                po.put("target", p.target);
                po.put("openedMs", p.openedMs);
                if (mark > 0) {
                    po.put("unrealizedPnl", (mark - p.entry) * p.qty * p.side.sign());
                }
            }
        }
        ObjectNode tot = out.putObject("total");
        tot.put("startBalance", totalStart);
        put(tot, "equity", totalEquity);
        put(tot, "pnl", totalEquity - totalStart);
        put(tot, "pnlPct", (totalEquity - totalStart) / totalStart * 100);
        ArrayNode fl = out.putArray("fills");
        List<PaperBroker.Fill> fills = broker.fills();
        for (int i = fills.size() - 1; i >= 0 && i >= fills.size() - 50; i--) {
            PaperBroker.Fill f = fills.get(i);
            ObjectNode o = fl.addObject();
            o.put("timeMs", f.timeMs());
            o.put("market", f.market().name());
            o.put("action", f.action());
            o.put("side", f.side().name());
            o.put("qty", f.qty());
            o.put("price", f.price());
            o.put("fee", f.fee());
            o.put("pnl", f.pnl());
            o.put("reason", f.reason());
        }
        journalFills();
        ArrayNode ev = out.putArray("events");
        int n = 0;
        List<Event> recent = new ArrayList<>(journal);
        recent.sort(java.util.Comparator.comparingLong(Event::timeMs).reversed());
        for (java.util.Iterator<Event> it = recent.iterator(); it.hasNext() && n < 40; n++) {
            Event e = it.next();
            ObjectNode o = ev.addObject();
            o.put("timeMs", e.timeMs());
            o.put("kind", e.kind());
            o.put("code", e.code());
            if (e.side() != null) {
                o.put("side", e.side());
            }
            if (e.market() != null) {
                o.put("market", e.market());
            }
            if (Double.isFinite(e.price())) {
                o.put("price", e.price());
            }
            if (Double.isFinite(e.pnl())) {
                o.put("pnl", e.pnl());
            }
        }
        ObjectNode lim = out.putObject("limits");
        lim.put("riskPerTradePct", risk.riskPerTradePct());
        lim.put("maxPositionPct", risk.maxPositionPct());
        lim.put("maxDailyLossPct", risk.maxDailyLossPct());
        lim.put("maxEntriesPerDay", risk.maxEntriesPerDay());
        lim.put("stopAtr", strategy.params().stopAtr());
        lim.put("targetR", strategy.params().targetR());
        lim.put("leverage", 1);
        return out;
    }

    private static void put(ObjectNode o, String k, double v) {
        if (Double.isFinite(v)) {
            o.put(k, v);
        } else {
            o.putNull(k);
        }
    }

    // ---- persistência -----------------------------------------------------------------------------------------------

    record Saved(int version, boolean running, long startedAtMs, Map<Market, PaperBroker.Account> accounts, List<PaperBroker.Fill> fills, double budget, double tradeUsd, String pace, String venue) {
    }

    private void save(boolean force) {
        long now = clock.millis();
        if (!dirty && !force || !force && now - savedAtMs < 2_000) {
            return;
        }
        try {
            Map<Market, PaperBroker.Account> accs = new EnumMap<>(Market.class);
            for (Market m : Market.values()) {
                accs.put(m, broker.account(m));
            }
            byte[] data = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(new Saved(STATE_VERSION, running, startedAtMs, accs, broker.fills(), budget, tradeUsd, pace, venueChoice));
            Files.createDirectories(stateFile.getParent());
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.write(tmp, data);
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            dirty = false;
            savedAtMs = now;
        } catch (IOException e) {
            byx.service.Log.event("bot", "state_save_failed");
        }
    }

    private void restore() {
        if (!Files.isRegularFile(stateFile)) {
            return;
        }
        try {
            Saved s = json.readValue(stateFile.toFile(), Saved.class);
            if (s.version() != STATE_VERSION || s.accounts() == null || s.accounts().size() != Market.values().length) {
                return;
            }
            broker = new PaperBroker(new EnumMap<>(s.accounts()), s.fills() == null ? List.of() : s.fills());
            running = s.running();
            startedAtMs = s.startedAtMs();
            budget = s.budget();
            tradeUsd = s.tradeUsd() > 0 ? s.tradeUsd() : 0;
            restoredPace = "ACTIVE".equals(s.pace()) || "SELECTIVE".equals(s.pace()) ? s.pace() : null;
            venueChoice = s.venue() != null && VENUES.contains(s.venue()) ? s.venue() : "BINANCE";
        } catch (IOException | RuntimeException e) {
            byx.service.Log.event("bot", "state_restore_failed"); // estado ilegível: começa um DEMO novo, o arquivo fica para análise
        }
    }

    @Override
    public synchronized void close() {
        boolean was = running;
        if (running) {
            stop();
            running = was; // lembrar que estava ligado: volta sozinho no próximo início do serviço
            dirty = true;
            save(true);
        }
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
