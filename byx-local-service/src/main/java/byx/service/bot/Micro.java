package byx.service.bot;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Microestrutura no melhor nível do book (H001 OFI estilo Cont; H002 desvio do microprice). Alimentado a cada tick do motor com o topo do
 * book dos Futuros. A pesquisa achou associação positiva em 250 ms–5 s mas NÃO provou lucro: aqui é só um filtro de momento de entrada
 * (não entra contra o fluxo), nunca um gerador de sinal.
 */
public final class Micro {
    public record Config(long ofiWindowMs, double maxSpreadBps, long maxAgeMs) {
        public static Config defaults() {
            return new Config(3_000, 3.0, 3_000);
        }
    }

    public record Snapshot(double ofi, double micropriceEdgeBps, double spreadBps, double tradeImbalance, long ageMs, boolean ready) {
    }

    private record Top(long t, double bid, double bidQty, double ask, double askQty) {
    }

    private final Config cfg;
    private final ArrayDeque<double[]> ofi = new ArrayDeque<>(); // {t, incremento}
    private Top prev;
    private Top cur;

    public Micro(Config cfg) {
        this.cfg = cfg;
    }

    public void onBook(long nowMs, List<double[]> bids, List<double[]> asks) {
        if (bids.isEmpty() || asks.isEmpty()) {
            return;
        }
        Top t = new Top(nowMs, bids.get(0)[0], bids.get(0)[1], asks.get(0)[0], asks.get(0)[1]);
        if (cur != null && t.bid == cur.bid && t.ask == cur.ask && t.bidQty == cur.bidQty && t.askQty == cur.askQty) {
            return;
        }
        prev = cur;
        cur = t;
        if (prev != null) {
            ofi.addLast(new double[] {nowMs, increment(prev, cur)});
        }
        while (!ofi.isEmpty() && ofi.peekFirst()[0] < nowMs - cfg.ofiWindowMs()) {
            ofi.removeFirst();
        }
    }

    static double increment(Top p, Top c) {
        double bid = 0;
        if (c.bid >= p.bid) {
            bid += c.bidQty;
        }
        if (c.bid <= p.bid) {
            bid -= p.bidQty;
        }
        double ask = 0;
        if (c.ask <= p.ask) {
            ask -= c.askQty;
        }
        if (c.ask >= p.ask) {
            ask += p.askQty;
        }
        return bid + ask;
    }

    /** trades: agressões recentes (buy = agressor comprou), usadas para o desequilíbrio de fluxo da janela. */
    public Snapshot snapshot(long nowMs, long bookUpdatedMs, List<double[]> trades) {
        if (cur == null) {
            return new Snapshot(0, 0, Double.NaN, 0, Long.MAX_VALUE, false);
        }
        double sum = 0;
        for (double[] o : ofi) {
            if (o[0] >= nowMs - cfg.ofiWindowMs()) {
                sum += o[1];
            }
        }
        double mid = (cur.bid + cur.ask) / 2;
        double q = cur.bidQty + cur.askQty;
        double micro = q > 0 ? (cur.ask * cur.bidQty + cur.bid * cur.askQty) / q : mid;
        double buy = 0;
        double sell = 0;
        for (double[] t : trades) { // {timeMs, qty, buy?1:0}
            if (t[0] >= nowMs - cfg.ofiWindowMs()) {
                if (t[2] > 0) {
                    buy += t[1];
                } else {
                    sell += t[1];
                }
            }
        }
        double imb = buy + sell > 0 ? (buy - sell) / (buy + sell) : 0;
        long age = Math.max(0, nowMs - bookUpdatedMs);
        return new Snapshot(sum, (micro - mid) / mid * 10_000, (cur.ask - cur.bid) / mid * 10_000, imb, age, prev != null);
    }

    /** null = fluxo permite a entrada agora; senão o motivo de esperar. */
    public String gate(Side side, Snapshot s) {
        if (!s.ready()) {
            return "MICRO_WARMUP";
        }
        if (s.ageMs() > cfg.maxAgeMs()) {
            return "MARKET_DATA_STALE";
        }
        if (!(s.spreadBps() <= cfg.maxSpreadBps())) {
            return "SPREAD_TOO_WIDE";
        }
        boolean flowOk = side == Side.LONG ? s.ofi() > 0 && s.micropriceEdgeBps() >= 0 : s.ofi() < 0 && s.micropriceEdgeBps() <= 0;
        return flowOk ? null : "ORDER_FLOW_AGAINST";
    }
}
