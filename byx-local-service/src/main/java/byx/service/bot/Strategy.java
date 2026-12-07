package byx.service.bot;

import java.util.List;

/**
 * Estratégia combinada do primeiro bot BYX (EXPERIMENTAL). Junta o que a pesquisa já tem, sem prometer lucro:
 * <ol>
 * <li>Regime (Adaptive Trader): EMA rápida x lenta com inclinação e distância mínima → TRENDING_UP / TRENDING_DOWN / RANGING.</li>
 * <li>Filtro macro (trend following): só compra acima da SMA longa e só vende abaixo dela.</li>
 * <li>Gatilho (pullback continuation): recuo de profundidade medida em ATR depois de uma máxima/mínima recente, retomada com fechamento a favor
 * e sem esticar demais em relação à EMA rápida.</li>
 * <li>Saídas: stop em múltiplos de ATR, alvo em múltiplos de R e saída na vela quando a base da tendência se perde.</li>
 * <li>Mercado lateral (sem tendência firme): reversão nas bordas da faixa (bandas de Bollinger). Compra quando a vela anterior furou a banda
 * de baixo e a atual fecha de volta para dentro, em alta; vende no espelho. Stop curto em ATR, alvo em R; não sai por "quebra de tendência".</li>
 * </ol>
 * O filtro de microestrutura (OFI/microprice, hipóteses H001/H002) não mora aqui: ele decide o MOMENTO da entrada dentro da vela seguinte
 * ({@link Micro}). Tudo é função pura do prefixo de velas fechadas.
 */
public final class Strategy {
    public record Params(int fast, int slow, int macro, int atrPeriod, int slopeLookback, int regimePersistence, double minEmaGap,
            int pullbackMinBars, int pullbackMaxBars, double minDepthAtr, double maxDepthAtr, double touchAtr, double maxExtensionAtr,
            int volumePeriod, double minVolumeRatio, double stopAtr, double targetR, boolean rangeTrades, int bandPeriod, double bandK,
            double rangeStopAtr, double rangeTargetR) {
        /** SELETIVO (padrão; o único no REAL): só a perna de tendência, filtros originais. ~1 operação/dia. */
        public static Params defaults() {
            return new Params(20, 50, 200, 14, 5, 3, 0.0015, 2, 10, 0.5, 3.0, 0.35, 1.0, 20, 0.8, 2.0, 2.0, false, 20, 2.5, 1.0, 1.5);
        }

        /**
         * ATIVO (só DEMO): tendência com filtro de volume mais leve + faixa (Bollinger 20/2,5, stop 1 ATR, alvo 1,5 R). ~4 operações/dia.
         * Teste em 2×13,5 dias de ETHUSDT 15m (2026-11/12, taxas incluídas): +4,9% e −1,3%; o SELETIVO fez +0,8% e +2,1%. Mais operações
         * não é vantagem comprovada: serve para ver o bot trabalhar.
         */
        public static Params active() {
            return new Params(20, 50, 200, 14, 5, 3, 0.0015, 2, 10, 0.5, 3.0, 0.35, 1.0, 20, 0.6, 2.0, 2.0, true, 20, 2.5, 1.0, 1.5);
        }

        int warmup() {
            return Math.max(macro, slow + slopeLookback + regimePersistence) + 2;
        }
    }

    public enum Regime { UNKNOWN, RANGING, TRENDING_UP, TRENDING_DOWN }

    /** Entrada candidata: vale até {@code validUntilMs}; preço de stop/alvo são recalculados sobre o preço real de execução. */
    public record Setup(Side side, double atr, double close, String reason, long validUntilMs, double stopAtr, double targetR) {
        /** RANGE_*: operação de faixa (sai só no stop/alvo); PULLBACK_*: tendência. */
        public boolean range() {
            return reason.startsWith("RANGE");
        }
    }

    public record Decision(long barOpenMs, Regime regime, Setup setup, boolean exitLong, boolean exitShort, String reason, double close, double emaFast,
            double emaSlow, double smaMacro, double atr) {
    }

    private final Params p;
    private final long barMs;

    public Strategy(Params p, long barMs) {
        this.p = p;
        this.barMs = barMs;
    }

    public Params params() {
        return p;
    }

    public Decision onBarClose(List<Bar> bars) {
        int i = bars.size() - 1;
        if (i < 0) {
            return new Decision(0, Regime.UNKNOWN, null, false, false, "NO_DATA", Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
        Bar last = bars.get(i);
        if (bars.size() < p.warmup()) {
            return new Decision(last.openMs(), Regime.UNKNOWN, null, false, false, "WARMUP", last.close(), Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
        double[] c = Indicators.closes(bars);
        double[] f = Indicators.ema(c, p.fast());
        double[] s = Indicators.ema(c, p.slow());
        double[] m = Indicators.sma(c, p.macro());
        double[] a = Indicators.atr(bars, p.atrPeriod());
        double close = last.close();
        double atr = a[i];
        Regime regime = regime(c, f, s, i);
        boolean persistentUp = true;
        boolean persistentDown = true;
        for (int k = 0; k < p.regimePersistence(); k++) {
            Regime r = regime(c, f, s, i - k);
            persistentUp &= r == Regime.TRENDING_UP;
            persistentDown &= r == Regime.TRENDING_DOWN;
        }
        boolean exitLong = close < s[i] || regime == Regime.TRENDING_DOWN;
        boolean exitShort = close > s[i] || regime == Regime.TRENDING_UP;
        long valid = last.openMs() + 2 * barMs; // a entrada pode acontecer durante a vela SEGUINTE à que fechou
        Setup setup = null;
        String reason;
        if (!(atr > 0)) {
            reason = "ATR_UNAVAILABLE";
        } else if (persistentUp) {
            if (!(close > m[i])) {
                reason = "MACRO_FILTER_LONG_REJECTED";
            } else {
                reason = pullback(bars, f, s, a, i, Side.LONG);
                if (reason == null) {
                    setup = new Setup(Side.LONG, atr, close, "PULLBACK_LONG", valid, p.stopAtr(), p.targetR());
                    reason = "SETUP_LONG";
                }
            }
        } else if (persistentDown) {
            if (!(close < m[i])) {
                reason = "MACRO_FILTER_SHORT_REJECTED";
            } else {
                reason = pullback(bars, f, s, a, i, Side.SHORT);
                if (reason == null) {
                    setup = new Setup(Side.SHORT, atr, close, "PULLBACK_SHORT", valid, p.stopAtr(), p.targetR());
                    reason = "SETUP_SHORT";
                }
            }
        } else if (p.rangeTrades()) {
            Side side = rangeEdge(bars, c, i);
            if (side == null) {
                reason = "RANGE_WAITING_EDGE";
            } else {
                setup = new Setup(side, atr, close, side == Side.LONG ? "RANGE_LONG" : "RANGE_SHORT", valid, p.rangeStopAtr(), p.rangeTargetR());
                reason = side == Side.LONG ? "SETUP_RANGE_LONG" : "SETUP_RANGE_SHORT";
            }
        } else {
            reason = regime == Regime.RANGING ? "REGIME_RANGING" : "REGIME_NOT_PERSISTENT";
        }
        return new Decision(last.openMs(), regime, setup, exitLong, exitShort, reason, close, f[i], s[i], m[i], atr);
    }

    /** Faixa: a vela anterior furou a banda e a atual voltou para dentro a favor (LONG na de baixo, SHORT na de cima); senão null. */
    Side rangeEdge(List<Bar> bars, double[] c, int i) {
        int n = p.bandPeriod();
        if (i < n + 1) {
            return null;
        }
        double[] mid = Indicators.sma(c, n);
        double[] lower = new double[2];
        double[] upper = new double[2];
        for (int k = 0; k < 2; k++) {
            int j = i - 1 + k;
            double sum = 0;
            for (int t = j - n + 1; t <= j; t++) {
                sum += (c[t] - mid[j]) * (c[t] - mid[j]);
            }
            double sd = Math.sqrt(sum / n);
            lower[k] = mid[j] - p.bandK() * sd;
            upper[k] = mid[j] + p.bandK() * sd;
        }
        Bar prev = bars.get(i - 1);
        Bar now = bars.get(i);
        if (prev.low() <= lower[0] && now.close() > lower[1] && now.close() > now.open() && now.close() < mid[i]) {
            return Side.LONG;
        }
        if (prev.high() >= upper[0] && now.close() < upper[1] && now.close() < now.open() && now.close() > mid[i]) {
            return Side.SHORT;
        }
        return null;
    }

    Regime regime(double[] c, double[] f, double[] s, int i) {
        int j = i - p.slopeLookback();
        if (j < 0 || Double.isNaN(f[j]) || Double.isNaN(s[i])) {
            return Regime.UNKNOWN;
        }
        double gap = Math.abs(f[i] - s[i]) / c[i];
        if (gap < p.minEmaGap()) {
            return Regime.RANGING;
        }
        if (f[i] > s[i] && f[i] > f[j] && c[i] > s[i]) {
            return Regime.TRENDING_UP;
        }
        if (f[i] < s[i] && f[i] < f[j] && c[i] < s[i]) {
            return Regime.TRENDING_DOWN;
        }
        return Regime.RANGING;
    }

    /** null = gatilho aprovado; senão o motivo da recusa. */
    String pullback(List<Bar> bars, double[] f, double[] s, double[] a, int i, Side side) {
        boolean longSide = side == Side.LONG;
        int from = Math.max(0, i - p.pullbackMaxBars());
        int ext = -1;
        double extreme = longSide ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        for (int k = from; k < i; k++) {
            double v = longSide ? bars.get(k).high() : bars.get(k).low();
            if (longSide ? v > extreme : v < extreme) {
                extreme = v;
                ext = k;
            }
        }
        int age = i - ext;
        if (ext < 0 || age < p.pullbackMinBars()) {
            return "PULLBACK_NOT_DETECTED";
        }
        double trough = longSide ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        int troughIdx = -1;
        for (int k = ext + 1; k <= i; k++) {
            double v = longSide ? bars.get(k).low() : bars.get(k).high();
            if (longSide ? v < trough : v > trough) {
                trough = v;
                troughIdx = k;
            }
        }
        double atr = a[i];
        double depth = Math.abs(extreme - trough) / atr;
        if (depth < p.minDepthAtr()) {
            return "PULLBACK_TOO_SHALLOW";
        }
        if (depth > p.maxDepthAtr()) {
            return "PULLBACK_TOO_DEEP";
        }
        boolean touched = longSide ? trough <= f[troughIdx] + p.touchAtr() * atr : trough >= f[troughIdx] - p.touchAtr() * atr;
        if (!touched) {
            return "PULLBACK_DID_NOT_REACH_FAST_EMA";
        }
        boolean foundation = longSide ? trough > s[troughIdx] - 0.5 * atr : trough < s[troughIdx] + 0.5 * atr;
        if (!foundation) {
            return "TREND_FOUNDATION_BROKEN";
        }
        double close = bars.get(i).close();
        double prev = bars.get(i - 1).close();
        boolean resumed = longSide ? close > prev && close > f[i] : close < prev && close < f[i];
        if (!resumed) {
            return "RESUMPTION_NOT_CONFIRMED";
        }
        if (Math.abs(close - f[i]) / atr > p.maxExtensionAtr()) {
            return "ENTRY_OVEREXTENDED";
        }
        double vr = Indicators.volumeRatio(bars, i, p.volumePeriod());
        if (!(vr >= p.minVolumeRatio())) {
            return "VOLUME_TOO_LOW";
        }
        return null;
    }
}
