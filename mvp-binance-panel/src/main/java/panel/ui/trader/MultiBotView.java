package panel.ui.trader;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import panel.ui.Ui;

/**
 * DEMO multimoedas na Uniswap da Arbitrum (simulação com preço real; nada é enviado): o card da lista de bots e a página de detalhe. Só lê o
 * {@code bot.multiStatus} do serviço; as ações são ligar, parar e zerar.
 */
final class MultiBotView {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault());
    static final String ABOUT = "Seven Arbitrum coins traded on Uniswap with the same trend strategy. Simulated money, real Uniswap prices.";

    private MultiBotView() {
    }

    /** Card da lista "Bots". */
    static Node card(JsonNode st, String error, Runnable open) {
        VBox card = new VBox(12);
        card.getStyleClass().addAll("card", "bot-card");
        card.setPrefWidth(400);
        card.setMaxWidth(400);
        HBox icons = new HBox(-6);
        for (String s : new String[] {"WBTC", "ARB", "LINK", "UNI"}) {
            icons.getChildren().add(TokenIcon.of(s, 22));
        }
        VBox id = new VBox(2, Ui.label("BYX Multi · DEX", "bot-card-name"), Ui.label("Trend + range · 15 min · 7 coins", "muted"));
        boolean on = st != null && st.path("running").asBoolean();
        HBox head = new HBox(12, icons, id, Ui.spacer(), Ui.badge(st == null ? "UNAVAILABLE" : on ? "ON" : "OFF", on ? "ok" : "muted"));
        head.setAlignment(Pos.CENTER_LEFT);
        card.getChildren().addAll(head, wrap(ABOUT, "muted"));
        if (st != null) {
            double pnl = st.path("pnl").asDouble();
            HBox res = new HBox(10, Ui.label("DEMO", "mono"), Ui.label(BotTexts.usdSigned(pnl) + "  " + BotTexts.pct(pnl / st.path("startBalance").asDouble(1) * 100),
                    "mono", pnl > 0 ? "metric-ok" : pnl < 0 ? "metric-bad" : "muted"), Ui.label(st.path("trades").asInt() + "", "mono", "muted"), Ui.label("trades", "muted"),
                    Ui.label(openCount(st) + "", "mono", "muted"), Ui.label("open", "muted"));
            res.setAlignment(Pos.CENTER_LEFT);
            card.getChildren().add(res);
        } else if (error != null) {
            card.getChildren().add(wrap(errorText(error), "muted"));
        }
        Button b = Ui.button("Open", "primary");
        b.setMinWidth(Region.USE_PREF_SIZE);
        b.setOnAction(e -> open.run());
        card.getChildren().add(b);
        card.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) {
                open.run();
            }
        });
        return card;
    }

    static int openCount(JsonNode st) {
        int n = 0;
        for (JsonNode c : st.path("coins")) {
            if (c.has("position")) {
                n++;
            }
        }
        return n;
    }

    /** Página de detalhe. {@code act} recebe a operação (bot.multiStart/Stop/Reset). */
    static void detail(VBox page, JsonNode st, String error, boolean busy, Runnable back, Consumer<String> act) {
        Button backBtn = Ui.button("← All bots", "ghost");
        backBtn.setMinWidth(Region.USE_PREF_SIZE);
        backBtn.setOnAction(e -> back.run());
        page.getChildren().addAll(backBtn, Ui.pageHeader("BYX Multi · DEX", "Trend + range · 15 min · 7 coins"));
        page.getChildren().add(wrap("Simulated money (US$ 100,000) with real public market data. Signals come from Binance candles; every buy and sell "
                + "is priced by Uniswap on Arbitrum, with pool fees, order size impact and gas. Nothing is sent.", "muted"));
        if (st == null) {
            page.getChildren().add(error != null ? Ui.card("Bot", wrap(errorText(error), "muted")) : Ui.emptyState("Loading the bot…"));
            return;
        }
        boolean on = st.path("running").asBoolean();
        double pnl = st.path("pnl").asDouble();
        GridPane kv = new GridPane();
        kv.setHgap(28);
        kv.setVgap(6);
        int r = 0;
        kv.addRow(r++, Ui.label("Status", "muted"), Ui.badge(on ? stateText(st.path("state").asText()) : "OFF", on && "RUNNING".equals(st.path("state").asText()) ? "ok" : "muted"));
        kv.addRow(r++, Ui.label("Equity", "muted"), Ui.label(BotTexts.usd(st.path("equity").asDouble()), "mono"));
        kv.addRow(r++, Ui.label("Result", "muted"), Ui.label(BotTexts.usdSigned(pnl) + "  " + BotTexts.pct(pnl / st.path("startBalance").asDouble(1) * 100), "mono",
                pnl > 0 ? "metric-ok" : pnl < 0 ? "metric-bad" : "muted"));
        kv.addRow(r++, Ui.label("Trades", "muted"), Ui.label(st.path("trades").asInt() + "", "mono"));
        kv.addRow(r++, Ui.label("Wins", "muted"), Ui.label(st.path("wins").asInt() + "", "mono"));
        kv.addRow(r++, Ui.label("Gas paid", "muted"), Ui.label(String.format(Locale.US, "$%.4f", st.path("gasUsd").asDouble()), "mono"));
        kv.addRow(r++, Ui.label("Max. per trade", "muted"), Ui.label(BotTexts.usd(st.path("maxTradeUsd").asDouble()), "mono"));
        kv.addRow(r, Ui.label("Max. coins open", "muted"), Ui.label(st.path("maxOpen").asInt() + "", "mono"));
        VBox summary = Ui.card("Summary", kv);

        Button start = Ui.button("Start bot", "primary");
        Button stop = Ui.button("Stop bot", "ghost");
        Button reset = Ui.button("Reset demo", "ghost");
        start.setDisable(busy || on);
        stop.setDisable(busy || !on);
        reset.setDisable(busy || on);
        start.setOnAction(e -> act.accept("bot.multiStart"));
        stop.setOnAction(e -> act.accept("bot.multiStop"));
        reset.setOnAction(e -> act.accept("bot.multiReset"));
        HBox btns = new HBox(8, start, stop, reset);
        VBox control = Ui.card("Control", btns, wrap("Trades and wins are counted when a position is sold.", "muted"));
        if (error != null) {
            control.getChildren().add(wrap(errorText(error), "muted"));
        }
        HBox top = new HBox(14, summary, control);
        page.getChildren().addAll(top, coins(st), fills(st));
    }

    private static Node coins(JsonNode st) {
        GridPane g = new GridPane();
        g.setHgap(18);
        g.setVgap(10);
        g.addRow(0, Ui.label("Coin", "muted"), Ui.label("Price", "muted"), Ui.label("Market", "muted"), Ui.label("Position", "muted"),
                Ui.label("Result", "muted"), Ui.label("Trades", "muted"), Ui.label("Now", "muted"));
        int r = 1;
        for (JsonNode c : st.path("coins")) {
            String sym = c.path("symbol").asText();
            HBox coin = new HBox(8, TokenIcon.of(sym, 20), Ui.label(sym, "bot-card-name"));
            coin.setAlignment(Pos.CENTER_LEFT);
            Label price = Ui.label(c.has("price") ? priceText(c.path("price").asDouble()) : "—", "mono");
            Label market = Ui.label(regimeText(c.path("regime").asText()), "muted");
            Node pos;
            if (c.has("position")) {
                JsonNode p = c.path("position");
                double u = p.path("unrealized").asDouble(Double.NaN);
                HBox h = new HBox(6, Ui.label(BotTexts.usd(p.path("entryUsd").asDouble()), "mono"), Ui.label(BotTexts.usdSigned(u), "mono", u > 0 ? "metric-ok" : u < 0 ? "metric-bad" : "muted"));
                h.setAlignment(Pos.CENTER_LEFT);
                pos = h;
            } else {
                pos = Ui.label("—", "muted");
            }
            double pnl = c.path("pnl").asDouble();
            Label res = Ui.label(c.path("trades").asInt() == 0 ? "—" : BotTexts.usdSigned(pnl), "mono", pnl > 0 ? "metric-ok" : pnl < 0 ? "metric-bad" : "muted");
            Label trades = Ui.label(c.path("trades").asInt() + "", "mono", "muted");
            Label now = Ui.label(reasonText(c.path("lastReason").asText()), "muted");
            g.addRow(r++, coin, price, market, pos, res, trades, now);
        }
        return Ui.card("Coins", g);
    }

    private static Node fills(JsonNode st) {
        GridPane g = new GridPane();
        g.setHgap(16);
        g.setVgap(8);
        int r = 0;
        for (JsonNode f : st.path("fills")) {
            String sym = f.path("coin").asText();
            boolean buy = "BUY".equals(f.path("action").asText());
            HBox coin = new HBox(6, TokenIcon.of(sym, 16), Ui.label(sym, "mono"));
            coin.setAlignment(Pos.CENTER_LEFT);
            double pnl = f.path("pnl").asDouble();
            g.addRow(r++, Ui.label(TIME.format(Instant.ofEpochMilli(f.path("timeMs").asLong())), "mono", "muted"),
                    Ui.badge(buy ? "Buy" : "Sell", buy ? "info" : "purple"), coin,
                    Ui.label(BotTexts.usd(f.path("usd").asDouble()), "mono"),
                    Ui.label(priceText(f.path("price").asDouble()), "mono", "muted"),
                    Ui.label(String.format(Locale.US, "%+.1f bps", f.path("diffBps").asDouble()), "mono", "muted"),
                    buy ? Ui.label("", "muted") : Ui.label(BotTexts.usdSigned(pnl), "mono", pnl > 0 ? "metric-ok" : pnl < 0 ? "metric-bad" : "muted"),
                    Ui.label(reasonText(f.path("reason").asText()), "muted"));
        }
        VBox box = new VBox(8, r == 0 ? Ui.label("No trades yet. The bot looks at each coin when a 15-min candle closes.", "muted") : g);
        if (r > 0) {
            box.getChildren().add(Ui.label("bps = Uniswap price versus Binance at the same moment.", "muted"));
        }
        return Ui.card("Trades", box);
    }

    static String priceText(double v) {
        if (!Double.isFinite(v)) {
            return "—";
        }
        return v >= 100 ? String.format(Locale.US, "%,.2f", v) : v >= 1 ? String.format(Locale.US, "%.4f", v) : String.format(Locale.US, "%.6f", v);
    }

    static String stateText(String s) {
        return switch (s) {
            case "RUNNING" -> "ON";
            case "DATA_STALE" -> "Waiting for prices";
            default -> s;
        };
    }

    static String regimeText(String r) {
        return switch (r) {
            case "TRENDING_UP" -> "Uptrend";
            case "TRENDING_DOWN" -> "Downtrend";
            case "RANGING" -> "Sideways";
            default -> "—";
        };
    }

    private static final Map<String, String> REASONS = Map.ofEntries(
            Map.entry("WAITING_BAR", "Waiting for the next 15-min candle"),
            Map.entry("WARMUP", "Warming up"),
            Map.entry("HOLDING", "Holding"),
            Map.entry("ENTERED", "Bought"),
            Map.entry("STOP", "Sold at the stop"),
            Map.entry("TARGET", "Sold at the target"),
            Map.entry("TREND_LOST", "Sold: trend lost"),
            Map.entry("SPOT_LONG_ONLY", "Down signal: spot only buys"),
            Map.entry("SETUP_EXPIRED", "Signal expired"),
            Map.entry("MAX_OPEN", "Three coins already open"),
            Map.entry("COOLDOWN", "Pause after a stop"),
            Map.entry("DAILY_LOSS_LIMIT", "Daily loss limit reached"),
            Map.entry("TOO_SMALL", "Trade too small"),
            Map.entry("DEX_NO_QUOTE", "Uniswap did not quote"),
            Map.entry("DEX_NO_QUOTE_EXIT", "Uniswap did not quote the sale; retrying"),
            Map.entry("HISTORY_UNAVAILABLE", "Candles unavailable"),
            Map.entry("PULLBACK_LONG", "Trend pullback"),
            Map.entry("RANGE_LONG", "Bottom of the range"));

    static String reasonText(String code) {
        if (code == null || code.isBlank()) {
            return "—";
        }
        if (code.startsWith("HISTORY_HTTP_")) {
            return "Candles unavailable";
        }
        String r = REASONS.get(code);
        return r != null ? r : BotTexts.reason(code);
    }

    static String errorText(String code) {
        return switch (code == null ? "" : code) {
            case "MULTI_UNAVAILABLE" -> "This build has no multi-coin bot.";
            case "STOP_FIRST" -> "Stop the bot before resetting.";
            case "AUTH_REQUIRED" -> "Sign in to see the bot.";
            case "FEATURE_DISABLED", "AUTHORITY_UNAVAILABLE" -> "The local service is not available.";
            default -> "Something went wrong (" + code + ").";
        };
    }

    private static Label wrap(String text, String style) {
        Label l = Ui.label(text, style);
        l.setWrapText(true);
        l.setMinHeight(Region.USE_PREF_SIZE);
        l.setMaxWidth(Double.MAX_VALUE);
        return l;
    }
}
