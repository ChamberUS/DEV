package byx.service.bot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Guarda de hype: mede euforia/pânico no PRÓPRIO ETHUSDT (pico de volume, disparo de preço, vela fora do normal, funding extremo, spread
 * alargado) e decide como o bot se protege. ELEVATED: metade do tamanho e não entra a favor do disparo (não compra topo de euforia nem vende
 * fundo de pânico). EXTREME: nenhuma entrada até o mercado acalmar por {@link Config#calmMs()} e stops das posições abertas apertados para
 * {@link Config#tightenAtr()} × ATR. Funding lotado bloqueia o lado lotado nos Futuros.
 */
public final class HypeGuard {
    public enum Level { CALM, ELEVATED, EXTREME }

    public record Config(int volumeLookbackMin, double volumeElevated, double volumeExtreme, int moveWindowMin, double moveElevatedAtr, double moveExtremeAtr,
            double rangeElevatedAtr, double rangeExtremeAtr, double fundingElevated, double fundingExtreme, double spreadElevatedBps, long calmMs,
            double elevatedSize, double tightenAtr) {
        public static Config defaults() {
            return new Config(60, 4, 8, 5, 1.0, 2.0, 2.5, 4.0, 0.0005, 0.001, 1.5, 30 * 60_000L, 0.5, 1.0);
        }
    }

    /** Minuto de mercado (1m) usado pela guarda. */
    public record Minute(long openMs, double open, double high, double low, double close, double volume) {
    }

    /** moveSign: +1 disparo para cima, −1 para baixo, 0 sem disparo relevante. */
    public record Assessment(Level level, List<String> reasons, double volumeRatio, double moveAtr, double rangeAtr, double funding, int moveSign,
            long blockedUntilMs) {
        public double sizeFactor(Config c) {
            return level == Level.CALM ? 1 : level == Level.ELEVATED ? c.elevatedSize() : 0;
        }
    }

    private final Config cfg;
    private long blockedUntilMs;

    public HypeGuard(Config cfg) {
        this.cfg = cfg;
    }

    public Config config() {
        return cfg;
    }

    /** minutes: velas de 1 min (a última pode estar em formação); atr15: ATR das velas de 15 min; lastBar: última vela de 15 min fechada. */
    public Assessment assess(long now, List<Minute> minutes, double atr15, Bar lastBar, Double fundingRate, double spreadBps) {
        List<String> reasons = new ArrayList<>();
        Level level = Level.CALM;
        double vr = Double.NaN;
        double move = Double.NaN;
        double range = Double.NaN;
        int sign = 0;
        int n = minutes.size();
        if (n >= cfg.volumeLookbackMin() + 2) {
            Minute last = minutes.get(n - 2); // último minuto FECHADO
            double[] vols = new double[cfg.volumeLookbackMin()];
            for (int i = 0; i < vols.length; i++) {
                vols[i] = minutes.get(n - 3 - i).volume();
            }
            Arrays.sort(vols);
            double median = vols[vols.length / 2];
            vr = median > 0 ? last.volume() / median : Double.NaN;
            if (vr >= cfg.volumeExtreme()) {
                level = max(level, Level.EXTREME);
                reasons.add("VOLUME_SPIKE_EXTREME");
            } else if (vr >= cfg.volumeElevated()) {
                level = max(level, Level.ELEVATED);
                reasons.add("VOLUME_SPIKE");
            }
        }
        if (atr15 > 0 && n > cfg.moveWindowMin()) {
            double now0 = minutes.get(n - 1).close();
            double then = minutes.get(n - 1 - cfg.moveWindowMin()).close();
            move = Math.abs(now0 - then) / atr15;
            if (move >= cfg.moveElevatedAtr()) {
                sign = now0 > then ? 1 : -1;
            }
            if (move >= cfg.moveExtremeAtr()) {
                level = max(level, Level.EXTREME);
                reasons.add(sign > 0 ? "PRICE_SPIKE_UP_EXTREME" : "PRICE_SPIKE_DOWN_EXTREME");
            } else if (move >= cfg.moveElevatedAtr()) {
                level = max(level, Level.ELEVATED);
                reasons.add(sign > 0 ? "PRICE_SPIKE_UP" : "PRICE_SPIKE_DOWN");
            }
        }
        if (atr15 > 0 && lastBar != null) {
            range = (lastBar.high() - lastBar.low()) / atr15;
            if (range >= cfg.rangeExtremeAtr()) {
                level = max(level, Level.EXTREME);
                reasons.add("CANDLE_RANGE_EXTREME");
            } else if (range >= cfg.rangeElevatedAtr()) {
                level = max(level, Level.ELEVATED);
                reasons.add("CANDLE_RANGE_WIDE");
            }
        }
        double f = fundingRate == null ? 0 : fundingRate;
        if (Math.abs(f) >= cfg.fundingExtreme()) {
            level = max(level, Level.EXTREME);
            reasons.add(f > 0 ? "FUNDING_CROWDED_LONG_EXTREME" : "FUNDING_CROWDED_SHORT_EXTREME");
        } else if (Math.abs(f) >= cfg.fundingElevated()) {
            level = max(level, Level.ELEVATED);
            reasons.add(f > 0 ? "FUNDING_CROWDED_LONG" : "FUNDING_CROWDED_SHORT");
        }
        if (spreadBps >= cfg.spreadElevatedBps()) {
            level = max(level, Level.ELEVATED);
            reasons.add("SPREAD_WIDE");
        }
        if (level == Level.EXTREME) {
            blockedUntilMs = now + cfg.calmMs();
        } else if (now < blockedUntilMs) {
            level = Level.EXTREME; // o hype extremo recente ainda vale: espera o mercado acalmar
            reasons.add("COOLING_DOWN");
        }
        return new Assessment(level, List.copyOf(reasons), vr, move, range, f, sign, blockedUntilMs);
    }

    /** null = a guarda permite entrar nesse mercado/lado; senão o motivo do bloqueio. */
    public String blocks(Assessment a, Market market, Side side) {
        if (a.level() == Level.EXTREME) {
            return "HYPE_EXTREME";
        }
        if (a.level() == Level.ELEVATED && a.moveSign() != 0 && (side == Side.LONG ? a.moveSign() > 0 : a.moveSign() < 0)) {
            return "HYPE_CHASE_BLOCKED";
        }
        if (market == Market.FUTURES && Math.abs(a.funding()) >= cfg.fundingElevated() && (side == Side.LONG ? a.funding() > 0 : a.funding() < 0)) {
            return "HYPE_CROWDED_SIDE";
        }
        return null;
    }

    private static Level max(Level a, Level b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
