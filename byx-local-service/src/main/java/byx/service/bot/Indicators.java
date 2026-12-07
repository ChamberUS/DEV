package byx.service.bot;

import java.util.List;

/** Indicadores determinísticos sobre um prefixo de velas fechadas (sem estado escondido). Índices sem valor = NaN. */
final class Indicators {
    private Indicators() {
    }

    static double[] closes(List<Bar> bars) {
        double[] c = new double[bars.size()];
        for (int i = 0; i < c.length; i++) {
            c[i] = bars.get(i).close();
        }
        return c;
    }

    /** EMA semeada pela SMA dos primeiros n valores. */
    static double[] ema(double[] v, int n) {
        double[] out = nan(v.length);
        if (v.length < n) {
            return out;
        }
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += v[i];
        }
        double k = 2.0 / (n + 1);
        out[n - 1] = sum / n;
        for (int i = n; i < v.length; i++) {
            out[i] = (v[i] - out[i - 1]) * k + out[i - 1];
        }
        return out;
    }

    static double[] sma(double[] v, int n) {
        double[] out = nan(v.length);
        double sum = 0;
        for (int i = 0; i < v.length; i++) {
            sum += v[i];
            if (i >= n) {
                sum -= v[i - n];
            }
            if (i >= n - 1) {
                out[i] = sum / n;
            }
        }
        return out;
    }

    /** ATR de Wilder. */
    static double[] atr(List<Bar> bars, int n) {
        double[] out = nan(bars.size());
        if (bars.size() <= n) {
            return out;
        }
        double sum = 0;
        for (int i = 1; i <= n; i++) {
            sum += trueRange(bars.get(i), bars.get(i - 1).close());
        }
        out[n] = sum / n;
        for (int i = n + 1; i < bars.size(); i++) {
            out[i] = (out[i - 1] * (n - 1) + trueRange(bars.get(i), bars.get(i - 1).close())) / n;
        }
        return out;
    }

    static double trueRange(Bar b, double prevClose) {
        return Math.max(b.high() - b.low(), Math.max(Math.abs(b.high() - prevClose), Math.abs(b.low() - prevClose)));
    }

    /** Volume da vela i dividido pela média das n velas ANTERIORES. */
    static double volumeRatio(List<Bar> bars, int i, int n) {
        if (i < n) {
            return Double.NaN;
        }
        double sum = 0;
        for (int j = i - n; j < i; j++) {
            sum += bars.get(j).volume();
        }
        return sum <= 0 ? Double.NaN : bars.get(i).volume() / (sum / n);
    }

    private static double[] nan(int n) {
        double[] a = new double[n];
        java.util.Arrays.fill(a, Double.NaN);
        return a;
    }
}
