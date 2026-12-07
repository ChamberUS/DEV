package byx.service.bot;

import java.util.ArrayList;
import java.util.List;

final class BotFixtures {
    private BotFixtures() {
    }

    static final long T0 = 1_780_000_000_000L - Math.floorMod(1_780_000_000_000L, BotEngine.BAR_MS);

    /** Alta firme e depois um recuo de 3 velas até a EMA rápida e uma vela de retomada com volume. */
    static List<Bar> uptrendWithPullback() {
        List<Bar> bars = new ArrayList<>();
        double px = 2000;
        for (int i = 0; i < 260; i++) {
            double o = px;
            px *= 1.0015 + (i % 3 == 0 ? -0.0006 : 0.0003);
            bars.add(new Bar(T0 + i * BotEngine.BAR_MS, o, Math.max(o, px) * 1.003, Math.min(o, px) * 0.997, px, 100));
        }
        double top = px;
        for (int i = 0; i < 3; i++) {
            double o = px;
            px *= 0.9965;
            bars.add(new Bar(T0 + bars.size() * BotEngine.BAR_MS, o, o * 1.0003, px * 0.999, px, 90));
        }
        double o = px;
        px *= 1.004;
        bars.add(new Bar(T0 + bars.size() * BotEngine.BAR_MS, o, px * 1.0005, o * 0.9995, px, 140));
        assert px < top * 1.01;
        return bars;
    }

    static List<Bar> mirror(List<Bar> up) {
        List<Bar> out = new ArrayList<>();
        double k = up.get(0).open() * 2;
        for (Bar b : up) {
            out.add(new Bar(b.openMs(), k - b.open(), k - b.low(), k - b.high(), k - b.close(), b.volume()));
        }
        return out;
    }

    static List<Bar> flat(int n) {
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double c = 2000 + (i % 2 == 0 ? 1 : -1);
            bars.add(new Bar(T0 + i * BotEngine.BAR_MS, 2000, 2002, 1998, c, 100));
        }
        return bars;
    }
}
