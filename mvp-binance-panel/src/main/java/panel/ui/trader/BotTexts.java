package panel.ui.trader;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import panel.model.BotLive;

/**
 * Frases curtas e completas sobre o que um bot pensa e faz. Cada frase é inteira e catalogada (a tradução troca a frase toda); números
 * ficam fora da frase, em rótulos próprios ou depois de " · ".
 */
public final class BotTexts {
    private BotTexts() {
    }

    /** Linha de apresentação do BYX Pilot (o que ele é e faz), usada no card e no detalhe. */
    public static final String PILOT_ABOUT = "Follows ETH trends and buys pullbacks, timed by order flow, with a hype guard.";
    public static final String PILOT_STRATEGY = "Trend pullback · 15 min";
    public static final String PILOT_STRATEGY_ACTIVE = "Trend + range · 15 min";

    /** Estratégia conforme o ritmo do bot. */
    public static String strategy(BotLive b) {
        return b != null && b.active() ? PILOT_STRATEGY_ACTIVE : PILOT_STRATEGY;
    }

    static final Map<String, String> REASONS = Map.ofEntries(
            Map.entry("WARMUP", "Loading indicator history"),
            Map.entry("NO_DECISION_YET", "Waiting for the first closed candle"),
            Map.entry("REGIME_RANGING", "Market ranging: no trend to follow"),
            Map.entry("REGIME_NOT_PERSISTENT", "Trend not confirmed for long enough"),
            Map.entry("MACRO_FILTER_LONG_REJECTED", "Price below the long average: no buying"),
            Map.entry("MACRO_FILTER_SHORT_REJECTED", "Price above the long average: no short selling"),
            Map.entry("PULLBACK_NOT_DETECTED", "Waiting for a pullback"),
            Map.entry("PULLBACK_TOO_SHALLOW", "Pullback too shallow"),
            Map.entry("PULLBACK_TOO_DEEP", "Pullback too deep"),
            Map.entry("PULLBACK_DID_NOT_REACH_FAST_EMA", "Pullback did not reach the fast average"),
            Map.entry("TREND_FOUNDATION_BROKEN", "Trend base broken"),
            Map.entry("RESUMPTION_NOT_CONFIRMED", "Waiting for the trend to resume"),
            Map.entry("ENTRY_OVEREXTENDED", "Price too stretched to enter"),
            Map.entry("VOLUME_TOO_LOW", "Volume too low"),
            Map.entry("ATR_UNAVAILABLE", "Volatility unavailable"),
            Map.entry("SETUP_LONG", "Buy setup armed"),
            Map.entry("RANGE_WAITING_EDGE", "Market sideways: waiting for price at the edge of the range"),
            Map.entry("SETUP_RANGE_LONG", "Price bounced off the bottom of the range: buy setup armed"),
            Map.entry("SETUP_RANGE_SHORT", "Price turned down at the top of the range: short setup armed"),
            Map.entry("RANGE_LONG", "Range buy"),
            Map.entry("RANGE_SHORT", "Range short"),
            Map.entry("SETUP_SHORT", "Short setup armed"),
            Map.entry("NO_SETUP", "No setup"),
            Map.entry("WAITING_FLOW", "Waiting for order flow to agree"),
            Map.entry("ORDER_FLOW_AGAINST", "Order flow against the trade: waiting"),
            Map.entry("MICRO_WARMUP", "Measuring order flow"),
            Map.entry("MARKET_DATA_STALE", "Market data delayed: no entries"),
            Map.entry("SPREAD_TOO_WIDE", "Spread too wide: no entries"),
            Map.entry("SETUP_EXPIRED", "Setup expired without entry"),
            Map.entry("ENTERED", "Entered the trade"),
            Map.entry("STOP_LOSS", "Stop loss"),
            Map.entry("TAKE_PROFIT", "Take profit"),
            Map.entry("TREND_EXIT", "Trend exit"),
            Map.entry("USER_FLATTEN", "Closed by you"),
            Map.entry("HYPE_TIGHTEN", "Stop tightened by the hype guard"),
            Map.entry("FUNDING", "Funding"),
            Map.entry("PULLBACK_LONG", "Pullback buy"),
            Map.entry("PULLBACK_SHORT", "Pullback short"),
            Map.entry("HYPE_EXTREME", "Extreme hype: no entries until the market calms down"),
            Map.entry("HYPE_CHASE_BLOCKED", "Hype: not chasing the spike"),
            Map.entry("HYPE_CROWDED_SIDE", "Hype: that side is crowded"),
            Map.entry("VOLUME_SPIKE", "Volume spike"),
            Map.entry("VOLUME_SPIKE_EXTREME", "Extreme volume spike"),
            Map.entry("PRICE_SPIKE_UP", "Fast price jump"),
            Map.entry("PRICE_SPIKE_DOWN", "Fast price drop"),
            Map.entry("PRICE_SPIKE_UP_EXTREME", "Euphoric price jump"),
            Map.entry("PRICE_SPIKE_DOWN_EXTREME", "Panic price drop"),
            Map.entry("CANDLE_RANGE_WIDE", "Unusually wide candle"),
            Map.entry("CANDLE_RANGE_EXTREME", "Extreme candle"),
            Map.entry("FUNDING_CROWDED_LONG", "Funding: too many buyers"),
            Map.entry("FUNDING_CROWDED_SHORT", "Funding: too many sellers"),
            Map.entry("FUNDING_CROWDED_LONG_EXTREME", "Funding: buyers extremely crowded"),
            Map.entry("FUNDING_CROWDED_SHORT_EXTREME", "Funding: sellers extremely crowded"),
            Map.entry("SPREAD_WIDE", "Spread widened"),
            Map.entry("COOLING_DOWN", "Waiting for the market to calm down"),
            Map.entry("PROTECTION_FAILED", "Protection failed"));

    public static String reason(String code) {
        return code == null || code.isBlank() ? "—" : REASONS.getOrDefault(code, code);
    }

    /** Selo do estado. */
    public static String state(BotLive b) {
        if (b == null) {
            return "UNAVAILABLE";
        }
        if (!b.running()) {
            return "STOPPED";
        }
        return switch (b.state()) {
            case "RUNNING" -> "RUNNING";
            case "WARMING_UP" -> "WARMING UP";
            case "DATA_STALE" -> "WAITING FOR DATA";
            default -> "STOPPED";
        };
    }

    /** "ok", "warn", "muted" para o selo do estado. */
    public static String stateTone(BotLive b) {
        if (b == null || !b.running()) {
            return "muted";
        }
        return "RUNNING".equals(b.state()) ? "ok" : "warn";
    }

    /** O que o bot está pensando agora (uma frase). */
    public static String thought(BotLive b) {
        if (b == null) {
            return "Bot unavailable";
        }
        if (!b.running()) {
            return "Stopped. Not trading.";
        }
        if ("WARMING_UP".equals(b.state())) {
            return "Loading market history";
        }
        if ("DATA_STALE".equals(b.state())) {
            return "Market data delayed: waiting";
        }
        BotLive.Position p = b.position();
        if (p != null) {
            return "LONG".equals(p.side()) ? "Holding a long position" : "Holding a short position";
        }
        if ("EXTREME".equals(b.hypeLevel())) {
            return reason("HYPE_EXTREME");
        }
        if (b.pendingSide() != null) {
            return reason(b.entryGate() == null || "ENTERED".equals(b.entryGate()) ? "WAITING_FLOW" : b.entryGate());
        }
        return reason(b.reason());
    }

    /** O próximo passo que o bot vai dar (uma frase). */
    public static String next(BotLive b) {
        if (b == null || !b.running()) {
            return "Nothing until it is started";
        }
        if (!"RUNNING".equals(b.state())) {
            return "Start analysing once data is ready";
        }
        if (b.position() != null) {
            return "Exit at the stop, the target or a trend break";
        }
        if ("EXTREME".equals(b.hypeLevel())) {
            return "Resume entries after 30 calm minutes";
        }
        if (b.pendingSide() != null) {
            return "LONG".equals(b.pendingSide()) ? "Buy as soon as order flow agrees" : "Sell short as soon as order flow agrees";
        }
        if ("RANGE_WAITING_EDGE".equals(b.reason())) {
            return "Buy near the bottom of the range or sell near the top";
        }
        if ("REGIME_RANGING".equals(b.reason()) || "REGIME_NOT_PERSISTENT".equals(b.reason())) {
            return "Wait for a trend to form";
        }
        return "Check again at the next 15 min close";
    }

    /** Rótulo curto do evento (coluna da esquerda). */
    public static String eventTag(BotLive.Event e) {
        return switch (e.kind()) {
            case "OPEN" -> "LONG".equals(e.side()) ? "BUY" : "SELL";
            case "CLOSE" -> "EXIT";
            case "SETUP" -> "SETUP";
            case "WAIT" -> "WAIT";
            case "HYPE" -> "HYPE";
            case "BAR" -> "CANDLE";
            default -> "BOT";
        };
    }

    /** "pos", "neg", "warn" ou null. */
    public static String eventTone(BotLive.Event e) {
        return switch (e.kind()) {
            case "OPEN", "SETUP" -> "pos";
            case "CLOSE" -> Double.isFinite(e.pnl()) ? (e.pnl() >= 0 ? "pos" : "neg") : null;
            case "HYPE" -> "CALM".equals(e.code()) ? null : "warn";
            default -> null;
        };
    }

    /** Frase do evento; valores (preço, resultado) vão depois de " · ". */
    public static String eventText(BotLive.Event e) {
        return switch (e.kind()) {
            case "STATE" -> switch (e.code()) {
                case "STARTED" -> "Bot started";
                case "STOPPED" -> "Bot stopped";
                case "RESET" -> "Demo reset to the starting balance";
                case "WARMING_UP" -> "Loading market history";
                case "RUNNING" -> "Watching the market";
                case "DATA_STALE" -> "Market data delayed: waiting";
                default -> e.code();
            };
            case "HYPE" -> switch (e.code()) {
                case "CALM" -> "Market calm again";
                case "ELEVATED" -> "Hype elevated: half size, no chasing";
                case "EXTREME" -> "Extreme hype: entries paused";
                default -> e.code();
            };
            case "OPEN" -> ("SPOT".equals(e.market()) ? "Entered on Spot" : "Entered on Futures") + money(e.price());
            case "CLOSE" -> reason(e.code()) + signed(e.pnl());
            case "BAR", "SETUP" -> reason(e.code()) + money(e.price());
            default -> reason(e.code());
        };
    }

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());

    public static String hm(long ms) {
        return ms <= 0 ? "--:--" : HM.format(Instant.ofEpochMilli(ms));
    }

    private static String money(double v) {
        return Double.isFinite(v) ? " · " + String.format(Locale.US, "%,.2f", v) : "";
    }

    private static String signed(double v) {
        return Double.isFinite(v) ? " · " + usdSigned(v) : "";
    }

    public static String usd(double v) {
        return Double.isFinite(v) ? String.format(Locale.US, "$%,.2f", v) : "—";
    }

    public static String usdSigned(double v) {
        return Double.isFinite(v) ? (v >= 0 ? "+" : "−") + String.format(Locale.US, "$%,.2f", Math.abs(v)) : "—";
    }

    public static String pct(double v) {
        return Double.isFinite(v) ? String.format(Locale.US, "%+.2f%%", v) : "—";
    }

    /** Quantidade de ETH (até 4 casas, sem zeros sobrando). */
    public static String qty(double v) {
        if (!Double.isFinite(v)) {
            return "—";
        }
        return java.math.BigDecimal.valueOf(v).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    public static String price(double v) {
        return Double.isFinite(v) ? String.format(Locale.US, "%,.2f", v) : "—";
    }
}
