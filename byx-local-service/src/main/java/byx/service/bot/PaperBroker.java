package byx.service.bot;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Corretora SIMULADA do modo DEMO. Execução a mercado no melhor preço do lado agressor + slippage, taxas de taker da Binance (Spot 0,10%;
 * Futuros 0,05%), funding dos Futuros a cada liquidação (taxa do markPrice), passos de quantidade da Binance (0,0001 ETH spot; 0,001 ETH futuros).
 * Nenhuma ordem sai daqui: é só contabilidade.
 */
public final class PaperBroker {
    public static final double SPOT_FEE = 0.0010;
    public static final double FUTURES_FEE = 0.0005;
    public static final double SLIPPAGE_BPS = 0.5;

    public static final class Position {
        public Side side;
        public double qty;
        public double entry;
        public double stop;
        public double target;
        public long openedMs;
        public double margin; // Futuros: margem 1x reservada; Spot: custo pago
        public long stopOrderId; // REAL: ordem de stop na corretora (0 = nenhuma)
        public String kind; // "RANGE": operação de faixa (sai só no stop/alvo); null/"TREND": tendência

        public Position() {
        }
    }

    public static final class Account {
        public Market market;
        public double startBalance;
        public double cash;
        public Position position;
        public double realizedPnl;
        public double fees;
        public double funding;
        public int trades;
        public int wins;
        public long dayStartMs;
        public double dayStartEquity;
        public int entriesToday;
        public long cooldownUntilMs;
        public double peakEquity;
        public double maxDrawdownPct;

        public Account() {
        }

        Account(Market market, double balance) {
            this.market = market;
            this.startBalance = balance;
            this.cash = balance;
            this.dayStartEquity = balance;
            this.peakEquity = balance;
        }

        public double equity(double mark) {
            if (position == null || !(mark > 0)) {
                return cash + (position == null ? 0 : position.margin);
            }
            if (market == Market.SPOT) {
                return cash + position.qty * mark;
            }
            return cash + position.margin + (mark - position.entry) * position.qty * position.side.sign();
        }
    }

    public record Fill(long timeMs, Market market, String action, Side side, double qty, double price, double fee, double pnl, String reason) {
    }

    final Map<Market, Account> accounts = new EnumMap<>(Market.class);
    private Venue venue = Venue.PAPER;
    private String lastError;
    final List<Fill> fills = new ArrayList<>();
    static final int MAX_FILLS = 500;

    public PaperBroker(double spotBalance, double futuresBalance) {
        accounts.put(Market.SPOT, new Account(Market.SPOT, spotBalance));
        accounts.put(Market.FUTURES, new Account(Market.FUTURES, futuresBalance));
    }

    PaperBroker(Map<Market, Account> restored, List<Fill> restoredFills) {
        accounts.putAll(restored);
        fills.addAll(restoredFills);
    }

    public void venue(Venue v) {
        this.venue = v;
    }

    public Venue venue() {
        return venue;
    }

    /** Último erro da corretora (REAL), para o painel. */
    public String lastError() {
        return lastError;
    }

    public Account account(Market m) {
        return accounts.get(m);
    }

    public List<Fill> fills() {
        return List.copyOf(fills);
    }

    static double fee(Market m) {
        return m == Market.SPOT ? SPOT_FEE : FUTURES_FEE;
    }

    static double step(Market m) {
        return m == Market.SPOT ? 0.0001 : 0.001;
    }

    static double roundDown(double qty, double step) {
        return Math.floor(qty / step + 1e-9) * step;
    }

    /** bid/ask = melhor oferta do mercado onde a ordem seria executada. */
    public Fill open(long now, Market m, Side side, double qty, double bid, double ask, double stop, double target, String reason) {
        Account a = accounts.get(m);
        if (a.position != null || !m.allows(side)) {
            return null;
        }
        qty = roundDown(qty, step(m));
        if (qty <= 0) {
            return null;
        }
        double est = (side == Side.LONG ? ask : bid) * (1 + SLIPPAGE_BPS / 10_000);
        if (qty * est * (1 + fee(m)) > a.cash) {
            return null;
        }
        Venue.Exec ex;
        try {
            ex = venue.open(m, side, qty, bid, ask);
        } catch (Venue.VenueException e) {
            lastError = e.code;
            return null;
        }
        lastError = null;
        qty = ex.qty();
        double px = ex.price();
        double notional = qty * px;
        double fee = ex.feeUsd();
        Position p = new Position();
        p.side = side;
        p.qty = qty;
        p.entry = px;
        p.stop = stop;
        p.target = target;
        p.openedMs = now;
        p.margin = notional;
        a.cash -= notional + fee;
        a.fees += fee;
        a.position = p;
        a.entriesToday++;
        return record(new Fill(now, m, "OPEN", side, qty, px, fee, 0, reason));
    }

    public Fill close(long now, Market m, double bid, double ask, String reason) {
        Account a = accounts.get(m);
        Position p = a.position;
        if (p == null) {
            return null;
        }
        Venue.Exec ex;
        try {
            ex = venue.close(m, p, bid, ask);
        } catch (Venue.VenueException e) {
            lastError = e.code;
            return null;
        }
        lastError = null;
        return book(now, m, ex, reason);
    }

    /** Registra uma saída já executada (ex.: o stop da corretora disparou). */
    public Fill book(long now, Market m, Venue.Exec ex, String reason) {
        Account a = accounts.get(m);
        Position p = a.position;
        if (p == null) {
            return null;
        }
        double px = ex.price();
        double fee = ex.feeUsd();
        double q = Math.min(p.qty, ex.qty()); // REAL: o que de fato saiu (resíduo abaixo do passo fica na conta do usuário)
        double gross = (px - p.entry) * q * p.side.sign();
        if (m == Market.SPOT) {
            a.cash += q * px - fee;
        } else {
            a.cash += p.margin + gross - fee;
        }
        a.fees += fee;
        a.realizedPnl += gross;
        a.trades++;
        if (gross - fee > 0) {
            a.wins++;
        }
        a.position = null;
        return record(new Fill(now, m, "CLOSE", p.side, q, px, fee, gross, reason));
    }

    /** Funding dos Futuros: comprado paga taxa positiva, vendido recebe (e vice-versa). */
    public void applyFunding(long now, double rate, double mark) {
        Account a = accounts.get(Market.FUTURES);
        Position p = a.position;
        if (p == null || !(mark > 0) || Double.isNaN(rate)) {
            return;
        }
        double amount = -p.side.sign() * p.qty * mark * rate;
        a.cash += amount;
        a.funding += amount;
        record(new Fill(now, Market.FUTURES, "FUNDING", p.side, p.qty, mark, 0, amount, "FUNDING"));
    }

    private Fill record(Fill f) {
        fills.add(f);
        while (fills.size() > MAX_FILLS) {
            fills.remove(0);
        }
        return f;
    }
}
