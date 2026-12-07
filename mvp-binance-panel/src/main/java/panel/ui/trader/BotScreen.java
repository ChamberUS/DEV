package panel.ui.trader;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Locale;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.control.TitledPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import panel.app.AppContext;
import panel.localservice.AuthorityGateway;
import panel.model.BotLive;
import panel.model.Snapshot;
import panel.ui.PageView;
import panel.ui.Ui;

/**
 * Área de Bots. A lista mostra um card por bot (o que ele é, o que está fazendo e quanto rendeu); o card abre o detalhe do bot, com DEMO e
 * REAL. O status vem do {@link BotHub} (o mesmo que o Desk usa); a tela só pede operações tipadas ao serviço, nenhuma regra de negociação
 * mora aqui.
 */
public final class BotScreen extends PageView {
    private static final String PILOT = "byx-pilot";
    private static final String MULTI = "byx-multi";

    private String openBot; // null: lista de bots
    private boolean realTab;
    private boolean howOpen;
    private volatile boolean busy;
    private String error;
    private String realError;
    private String realNotice;
    private boolean armConfirm;
    private String codeChallenge;
    private boolean shown;
    // campos persistem entre reconstruções (a tela se atualiza a cada 2 s)
    private final TextField accessKey = new TextField();
    private final PasswordField accessSecret = new PasswordField();
    private final TextField budget = new TextField();
    private final TextField emailCode = new TextField();
    private final TextField tradeAmount = new TextField();
    private String paceChoice; // escolha não salva ainda (null = a do bot)
    private String venueChoice; // DEMO: BINANCE ou ARBITRUM_DEX, ainda não salvo (null = o do bot)
    private String settingsNotice;
    // o bot é o mascote do app: o mesmo personagem no cartão (pequeno) e no detalhe (grande); reaproveitado entre reconstruções
    private final panel.shell.avatar.MascotAvatar cardMascot;
    private final panel.shell.avatar.MascotAvatar detailMascot;
    private int lastTrades = -1;

    public BotScreen(AppContext ctx) {
        super(ctx);
        accessKey.setPromptText("Paste the API key");
        accessSecret.setPromptText("Paste the secret key");
        budget.setPromptText("Budget in USDT, e.g. 100");
        emailCode.setPromptText("6-digit code");
        tradeAmount.setPromptText("Automatic");
        cardMascot = panel.shell.avatar.MascotAvatar.standalone(panel.shell.avatar.AvatarMotion.Variant.BOT, 44, ctx.motion);
        detailMascot = panel.shell.avatar.MascotAvatar.standalone(panel.shell.avatar.AvatarMotion.Variant.BOT, 72, ctx.motion);
        cardMascot.setAccessibleName("BYX Pilot");
        detailMascot.setAccessibleName("BYX Pilot");
        cardMascot.setOnActivate(() -> {
            openBot = PILOT;
            refresh();
        });
        detailMascot.setOnActivate(() -> ctx.openAssistant.accept(detailMascot));
        ctx.bots.listen("bots-screen", () -> {
            react(ctx.bots.featured());
            if (shown) {
                refresh();
            }
        });
    }

    /** O mascote reflete o estado real do bot e dá uma olhada quando ele entra ou sai de uma operação. */
    private void react(BotLive b) {
        if (b == null) {
            return;
        }
        var state = !b.running() ? panel.shell.avatar.MascotAvatar.PresenceState.IDLE
                : "DATA_STALE".equals(b.state()) ? panel.shell.avatar.MascotAvatar.PresenceState.STALE
                : b.position() != null || b.pendingSide() != null ? panel.shell.avatar.MascotAvatar.PresenceState.PROCESSING
                : panel.shell.avatar.MascotAvatar.PresenceState.MONITORING;
        cardMascot.setPresence(state);
        detailMascot.setPresence(state);
        int trades = (int) b.fills().stream().filter(f -> !"FUNDING".equals(f.action())).count();
        if (lastTrades >= 0 && trades != lastTrades) {
            cardMascot.attention();
            detailMascot.attention();
        }
        lastTrades = trades;
    }

    @Override
    public void dispose() {
        cardMascot.dispose();
        detailMascot.dispose();
    }

    @Override
    public void onShow() {
        shown = true;
        ctx.bots.refreshNow();
        refresh();
    }

    @Override
    public void onHide() {
        shown = false;
    }

    @Override
    public void onSnapshot(Snapshot s) {
        if (body.getChildren().isEmpty()) {
            rebuild(s);
        }
    }

    /** Reconstrói mantendo a rolagem; nunca enquanto o usuário digita num campo. */
    private void refresh() {
        for (TextField f : List.of(accessKey, accessSecret, budget, emailCode, tradeAmount)) {
            if (f.isFocused() && f.getScene() != null) {
                return;
            }
        }
        double v = scroll.getVvalue();
        rebuild(null);
        Platform.runLater(() -> scroll.setVvalue(v));
    }

    // ---- ações ------------------------------------------------------------------------------------------------------

    private void demoAction(String op) {
        if (busy) {
            return;
        }
        busy = true;
        refresh();
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r;
            try {
                r = ctx.authority.bot(op, BotHub.DEMO);
            } catch (RuntimeException e) {
                r = new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
            }
            AuthorityGateway.Reply reply = r;
            Platform.runLater(() -> {
                busy = false;
                error = reply.ok() ? null : reply.code();
            });
            ctx.bots.accept(BotHub.DEMO, reply);
        });
    }

    private void multiAction(String op) {
        if (busy) {
            return;
        }
        busy = true;
        refresh();
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r;
            try {
                r = ctx.authority.botCall(op);
            } catch (RuntimeException e) {
                r = new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
            }
            AuthorityGateway.Reply reply = r;
            Platform.runLater(() -> {
                busy = false;
                error = reply.ok() ? null : reply.code();
            });
            ctx.bots.acceptMulti(reply);
        });
    }

    private void realAction(String op, String... fields) {
        if (busy) {
            return;
        }
        busy = true;
        realNotice = null;
        refresh();
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r;
            try {
                r = op.equals("bot.stop") ? ctx.authority.botCall(op, "mode", BotHub.REAL) : ctx.authority.botCall(op, fields);
            } catch (RuntimeException e) {
                r = new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
            }
            AuthorityGateway.Reply reply = r;
            Platform.runLater(() -> {
                busy = false;
                if (reply.ok()) {
                    realError = null;
                    switch (op) {
                        case "bot.realConnect" -> {
                            accessKey.clear();
                            accessSecret.clear();
                            realNotice = "Binance account connected. Keys are stored only in this Mac's Keychain.";
                        }
                        case "bot.realArm" -> realNotice = "Bot armed with real money.";
                        case "bot.realKill" -> realNotice = "Bot stopped and positions closed.";
                        default -> {
                        }
                    }
                } else {
                    realError = reply.code();
                }
            });
            ctx.bots.accept(BotHub.REAL, reply);
        });
    }

    private void sendCode() {
        if (busy) {
            return;
        }
        busy = true;
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r = ctx.authority.beginSecondFactor();
            Platform.runLater(() -> {
                busy = false;
                if (r.ok()) {
                    codeChallenge = r.result().path("challenge").asText();
                    realNotice = "Code sent to your email.";
                    realError = null;
                } else {
                    realError = r.code();
                }
                refresh();
            });
        });
    }

    private void verifyCode() {
        String challenge = codeChallenge;
        String code = emailCode.getText().trim();
        if (busy || challenge == null || code.isEmpty()) {
            return;
        }
        busy = true;
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r = ctx.authority.verifySecondFactor(challenge, code);
            Platform.runLater(() -> {
                busy = false;
                emailCode.clear();
                if (r.ok()) {
                    codeChallenge = null;
                    realNotice = "Email confirmed. You have 10 minutes to connect or arm.";
                    realError = null;
                } else {
                    realError = r.code();
                }
                refresh();
            });
        });
    }

    // ---- telas ------------------------------------------------------------------------------------------------------

    @Override
    protected void build(Snapshot s, VBox page) {
        if (openBot == null) {
            buildList(page);
        } else {
            buildDetail(page);
        }
    }

    /** Lista: um card por bot. O espaço é de todos os bots; cada card só resume o que o bot é, faz e rendeu. */
    private void buildList(VBox page) {
        page.getChildren().add(Ui.pageHeader("Bots", "Each bot trades on its own. Open one to see what it is doing."));
        BotLive demo = ctx.bots.demo();
        BotLive real = ctx.bots.real();
        FlowPane cards = new FlowPane(14, 14);
        cards.getChildren().add(pilotCard(demo, real));
        cards.getChildren().add(MultiBotView.card(ctx.bots.multiRaw(), ctx.bots.multiError(), () -> {
            openBot = MULTI;
            error = null;
            refresh();
        }));
        page.getChildren().add(cards);
        if (demo == null && ctx.bots.demoError() != null) {
            page.getChildren().add(Ui.label(errorText(ctx.bots.demoError()), "muted"));
        }
    }

    private Node pilotCard(BotLive demo, BotLive real) {
        VBox card = new VBox(12);
        card.getStyleClass().addAll("card", "bot-card");
        card.setPrefWidth(400);
        card.setMaxWidth(400);
        BotLive featured = real != null && (real.running() || real.position() != null) ? real : demo;
        Label title = Ui.label("BYX Pilot", "bot-card-name");
        Label strategy = Ui.label(BotTexts.strategy(featured) + " · ETHUSDT", "muted");
        VBox id = new VBox(2, title, strategy);
        HBox head = new HBox(12, cardMascot.view(), id, Ui.spacer(), Ui.badge(BotTexts.state(featured), BotTexts.stateTone(featured)));
        head.setAlignment(Pos.CENTER_LEFT);
        Label about = wrap(BotTexts.PILOT_ABOUT, "muted");
        GridPane results = new GridPane();
        results.setHgap(14);
        results.setVgap(6);
        resultRow(results, 0, "DEMO", demo);
        resultRow(results, 1, "REAL", real);
        VBox now = new VBox(2, Ui.label("Now", "muted"), wrap(BotTexts.thought(featured), "bot-now"));
        Button open = Ui.button("Open", "primary");
        open.setMinWidth(Region.USE_PREF_SIZE);
        open.setOnAction(e -> {
            openBot = PILOT;
            realTab = featured != null && featured == real;
            refresh();
        });
        card.getChildren().addAll(head, about, results, now, open);
        card.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) {
                open.fire();
            }
        });
        return card;
    }

    private static void resultRow(GridPane g, int row, String mode, BotLive b) {
        Label m = Ui.label(mode, "mono");
        Label state = Ui.badge(b == null ? "UNAVAILABLE" : b.running() ? "ON" : "OFF", b != null && b.running() ? "ok" : "muted");
        Label pnl = Ui.label(b == null ? "—" : BotTexts.usdSigned(b.pnl()) + "  " + BotTexts.pct(b.pnlPct()), "mono", textTone(b == null ? Double.NaN : b.pnl()));
        Label trades = Ui.label(b == null ? "" : tradesText(b), "muted");
        for (Label l : List.of(m, state, pnl, trades)) {
            l.setMinWidth(Region.USE_PREF_SIZE);
        }
        g.addRow(row, m, state, pnl, trades);
    }

    private static String tradesText(BotLive b) {
        return b.trades() == 0 ? "No trades yet" : b.trades() + " trades · " + Math.round(b.winRate()) + "% wins";
    }

    private void buildDetail(VBox page) {
        if (MULTI.equals(openBot)) {
            MultiBotView.detail(page, ctx.bots.multiRaw(), error != null ? error : ctx.bots.multiRaw() == null ? ctx.bots.multiError() : null, busy, () -> {
                openBot = null;
                error = null;
                refresh();
            }, this::multiAction);
            return;
        }
        Button back = Ui.button("← All bots", "ghost");
        back.setMinWidth(Region.USE_PREF_SIZE);
        back.setOnAction(e -> {
            openBot = null;
            armConfirm = false;
            refresh();
        });
        Button demo = Ui.button("DEMO", realTab ? "ghost" : "primary");
        Button real = Ui.button("REAL", realTab ? "primary" : "ghost");
        demo.setMinWidth(Region.USE_PREF_SIZE);
        real.setMinWidth(Region.USE_PREF_SIZE);
        demo.setOnAction(e -> {
            realTab = false;
            armConfirm = false;
            refresh();
        });
        real.setOnAction(e -> {
            realTab = true;
            refresh();
        });
        page.getChildren().addAll(back, Ui.pageHeader("BYX Pilot", BotTexts.strategy(realTab ? ctx.bots.real() : ctx.bots.demo()) + " · ETHUSDT", demo, real));
        page.getChildren().add(wrap(realTab
                ? "Real money on your Binance Spot account. The bot only buys ETH with the budget you set and sells what it bought."
                : "Simulated money with real public market data. No order is sent to the exchange.", "muted"));
        if (realTab) {
            buildReal(page);
        } else {
            buildDemo(page);
        }
    }

    private void buildDemo(VBox page) {
        BotLive b = ctx.bots.demo();
        if (b == null) {
            String err = ctx.bots.demoError();
            page.getChildren().add(err != null ? Ui.card("Bot", wrap(errorText(err), "muted")) : Ui.emptyState("Loading the bot…"));
            return;
        }
        page.getChildren().add(summary(b));
        Button start = Ui.button("Start bot", "primary");
        Button stop = Ui.button("Stop bot", "ghost");
        Button flatten = Ui.button("Close positions", "ghost");
        Button reset = Ui.button("Reset demo", "ghost");
        start.setDisable(busy || b.running());
        stop.setDisable(busy || !b.running());
        flatten.setDisable(busy || b.position() == null);
        reset.setDisable(busy || b.running());
        start.setOnAction(e -> demoAction("bot.start"));
        stop.setOnAction(e -> demoAction("bot.stop"));
        flatten.setOnAction(e -> demoAction("bot.flatten"));
        reset.setOnAction(e -> demoAction("bot.reset"));
        VBox control = Ui.card("Control", buttons(start, stop, flatten, reset));
        if (error != null) {
            control.getChildren().add(wrap(errorText(error), "muted"));
        }
        page.getChildren().add(row(rightNow(b), control));
        page.getChildren().add(settings(b));
        page.getChildren().add(row(activity(b), trades(b)));
        page.getChildren().add(howItTrades(ctx.bots.demoRaw(), false));
    }

    /** DEMO: quanto colocar em cada operação e o ritmo (Ativo opera também em mercado lateral; Seletivo só em tendência). */
    private Node settings(BotLive b) {
        JsonNode raw = ctx.bots.demoRaw();
        boolean dexAvailable = raw != null && raw.path("dexAvailable").asBoolean(false);
        String savedVenue = raw == null ? "BINANCE" : raw.path("venue").asText("BINANCE");
        String venue = venueChoice != null ? venueChoice : savedVenue;
        if (!tradeAmount.isFocused() && paceChoice == null && venueChoice == null) {
            tradeAmount.setText(b.tradeUsd() > 0 ? String.format(Locale.US, "%.0f", b.tradeUsd()) : "");
        }
        String pace = paceChoice != null ? paceChoice : b.active() ? "ACTIVE" : "SELECTIVE";
        Button active = Ui.button("Active", "ACTIVE".equals(pace) ? "primary" : "ghost");
        Button selective = Ui.button("Selective", "SELECTIVE".equals(pace) ? "primary" : "ghost");
        active.setMinWidth(Region.USE_PREF_SIZE);
        selective.setMinWidth(Region.USE_PREF_SIZE);
        active.setOnAction(e -> {
            paceChoice = "ACTIVE";
            refresh();
        });
        selective.setOnAction(e -> {
            paceChoice = "SELECTIVE";
            refresh();
        });
        Label paceText = wrap("ACTIVE".equals(pace)
                ? "Trades trends and sideways markets: about 4 trades a day. Good to watch the bot work; in tests it was not more profitable than Selective."
                : "Trades only clear trends: about 1 trade a day. The pace used with real money.", "muted");
        tradeAmount.setPrefColumnCount(10);
        tradeAmount.setMaxWidth(180);
        Label amountText = wrap("US$ per trade, out of the US$ 500,000 demo balance. Empty = automatic (0.5% of the balance at risk per trade).", "muted");
        Button save = Ui.button("Save", "primary");
        save.setMinWidth(Region.USE_PREF_SIZE);
        save.setDisable(busy);
        save.setOnAction(e -> saveSettings(pace, venue));
        Button binance = Ui.button("Binance prices", "BINANCE".equals(venue) ? "primary" : "ghost");
        Button arbitrum = Ui.button("Arbitrum DEX", "ARBITRUM_DEX".equals(venue) ? "primary" : "ghost");
        binance.setMinWidth(Region.USE_PREF_SIZE);
        arbitrum.setMinWidth(Region.USE_PREF_SIZE);
        arbitrum.setDisable(!dexAvailable);
        binance.setOnAction(e -> {
            venueChoice = "BINANCE";
            refresh();
        });
        arbitrum.setOnAction(e -> {
            venueChoice = "ARBITRUM_DEX";
            refresh();
        });
        Label venueText = wrap(!dexAvailable ? "Arbitrum DEX is not available in this version of the local service."
                : "ARBITRUM_DEX".equals(venue)
                        ? "Spot buys and sells at the real Uniswap price on Arbitrum (WETH/USDC, 0.05% pool), including network fees. Simulation only: nothing is signed or sent. Futures stay simulated on Binance prices."
                        : "Spot and Futures are simulated on Binance prices.", "muted");
        VBox card = Ui.card("Settings", Ui.label("Amount per trade", "card-title"), tradeAmount, amountText, Ui.label("Pace", "card-title"),
                buttons(active, selective), paceText, Ui.label("Spot execution", "card-title"), buttons(binance, arbitrum), venueText);
        JsonNode dex = raw == null ? null : raw.path("dex");
        if (dex != null && dex.isObject()) {
            card.getChildren().add(dexStats(dex));
        }
        card.getChildren().add(buttons(save));
        if (settingsNotice != null) {
            card.getChildren().add(wrap(settingsNotice, "muted"));
        }
        return card;
    }

    /** Fase 3: execuções simuladas na DEX contra o preço da Binance no mesmo instante. Positivo = a DEX saiu pior. */
    private static Node dexStats(JsonNode dex) {
        int fills = dex.path("fills").asInt();
        VBox box = new VBox(4);
        if (fills == 0) {
            box.getChildren().add(wrap("No trades on the DEX yet.", "muted"));
        } else {
            box.getChildren().add(Ui.kv("Trades on the DEX", String.valueOf(fills)));
            box.getChildren().add(Ui.kv("Average vs Binance", bps(dex.path("avgDiffBps").asDouble())));
            box.getChildren().add(Ui.kv("Network fees paid", String.format(Locale.US, "US$ %.4f", dex.path("gasUsd").asDouble())));
            JsonNode last = dex.path("last");
            if (last.isObject()) {
                box.getChildren().add(Ui.kv("BUY".equals(last.path("side").asText()) ? "Last buy: DEX / Binance" : "Last sell: DEX / Binance",
                        String.format(Locale.US, "%.2f / %.2f (%s)", last.path("dexPrice").asDouble(), last.path("binancePrice").asDouble(), bps(last.path("diffBps").asDouble()))));
            }
            box.getChildren().add(wrap("bps: hundredths of a percent. Positive = the DEX was worse than Binance.", "muted"));
        }
        if (dex.path("fallbacks").asInt() > 0) {
            box.getChildren().add(Ui.kv("Exits on Binance prices", String.valueOf(dex.path("fallbacks").asInt())));
        }
        if (dex.has("lastError")) {
            box.getChildren().add(wrap("The DEX did not answer the last quote. Entries wait; exits use Binance prices.", "muted"));
        }
        return box;
    }

    private static String bps(double v) {
        return String.format(Locale.US, "%+.1f bps", v);
    }

    private void saveSettings(String pace, String venue) {
        String raw = tradeAmount.getText().trim().replace("$", "").replace(" ", "").replace(",", "");
        double usd;
        try {
            usd = raw.isEmpty() ? 0 : Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            usd = -1;
        }
        if (!(usd == 0 || usd >= 10 && usd <= 500_000)) {
            settingsNotice = "Enter an amount between US$ 10 and US$ 500,000, or leave it empty for automatic.";
            refresh();
            return;
        }
        if (busy) {
            return;
        }
        busy = true;
        settingsNotice = null;
        String amount = String.format(Locale.US, "%.2f", usd);
        refresh();
        ctx.bots.execute(() -> {
            AuthorityGateway.Reply r;
            try {
                r = ctx.authority.botCall("bot.demoSettings", "mode", BotHub.DEMO, "tradeUsd", amount, "pace", pace, "venue", venue);
            } catch (RuntimeException ex) {
                r = new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
            }
            AuthorityGateway.Reply reply = r;
            Platform.runLater(() -> {
                busy = false;
                if (reply.ok()) {
                    paceChoice = null;
                    venueChoice = null;
                    settingsNotice = "Saved. It applies from the next trade.";
                } else {
                    settingsNotice = errorText(reply.code());
                }
            });
            ctx.bots.accept(BotHub.DEMO, reply);
        });
    }

    private void buildReal(VBox page) {
        JsonNode st = ctx.bots.realRaw();
        BotLive b = ctx.bots.real();
        VBox messages = new VBox(4);
        if (realNotice != null) {
            messages.getChildren().add(wrap(realNotice, "muted"));
        }
        if (realError != null) {
            messages.getChildren().add(wrap(realText(realError), "muted"));
        }
        if (st != null && st.path("real").has("lastError")) {
            messages.getChildren().add(wrap(realText(st.path("real").path("lastError").asText()), "muted"));
        }
        if (!messages.getChildren().isEmpty()) {
            page.getChildren().add(messages);
        }
        if (st == null || b == null) {
            String err = ctx.bots.realError();
            page.getChildren().add(err != null ? Ui.card("Real account", wrap(realText(err), "muted")) : Ui.emptyState("Loading the bot…"));
            return;
        }
        JsonNode acc = st.path("account");
        boolean connected = acc.path("connected").asBoolean();
        if (!connected) {
            VBox connect = Ui.card("Connect Binance account",
                    wrap("Create the key at binance.com → Account → API Management. Enable reading and Spot trading only. Withdrawals, transfers and margin must stay off.", "muted"),
                    accessKey, accessSecret);
            if (acc.has("checkError")) {
                connect.getChildren().add(wrap(realText(acc.path("checkError").asText()), "muted"));
            }
            Button go = Ui.button("Connect Binance account", "primary");
            go.setMinWidth(Region.USE_PREF_SIZE);
            go.setDisable(busy);
            go.setOnAction(e -> realAction("bot.realConnect", "accessKey", accessKey.getText().trim(), "accessSecret", accessSecret.getText().trim()));
            connect.getChildren().add(go);
            page.getChildren().add(row(connect, security()));
            page.getChildren().add(howItTrades(st, true));
            return;
        }
        page.getChildren().add(summary(b));
        boolean running = b.running();
        VBox control = Ui.card("Control", Ui.kv("Budget", BotTexts.usd(st.path("real").path("budget").asDouble(Double.NaN))));
        if (!running) {
            budget.setMaxWidth(220);
            Button arm = Ui.button(armConfirm ? "Confirm: trade real money" : "Arm bot", "primary");
            arm.setDisable(busy);
            arm.setOnAction(e -> {
                if (!armConfirm) {
                    armConfirm = true;
                    refresh();
                    return;
                }
                armConfirm = false;
                realAction("bot.realArm", "budgetUsd", budget.getText().trim().replace(",", "."));
            });
            control.getChildren().addAll(wrap("The budget is the most the bot may use. Losses are limited per trade and per day, but real money can be lost.", "muted"),
                    budget, buttons(arm, kill(b)));
        } else {
            Button stop = Ui.button("Stop bot", "ghost");
            stop.setDisable(busy);
            stop.setOnAction(e -> realAction("bot.stop"));
            control.getChildren().addAll(buttons(stop, kill(b)), wrap("Stopping keeps open positions protected by the stop order on Binance.", "muted"));
        }
        page.getChildren().add(row(rightNow(b), control));
        VBox account = Ui.card("Binance account", Ui.kv("Key ending", "…" + acc.path("keyEnding").asText("")),
                Ui.kv("USDT available", BotTexts.price(acc.path("usdtFree").asDouble(Double.NaN))),
                Ui.kv("ETH available", String.format(Locale.US, "%.4f", acc.path("ethFree").asDouble(0))),
                checks(acc));
        if (!acc.path("ipRestricted").asBoolean()) {
            account.getChildren().add(wrap("Without IP restriction Binance disables trading on the key after a while. Restrict it to this computer's IP when you can.", "muted"));
        }
        if (acc.has("checkError")) {
            account.getChildren().add(wrap(realText(acc.path("checkError").asText()), "muted"));
        }
        Button disconnect = Ui.button("Disconnect account", "ghost");
        disconnect.setMinWidth(Region.USE_PREF_SIZE);
        disconnect.setDisable(busy || running);
        disconnect.setOnAction(e -> realAction("bot.realDisconnect"));
        account.getChildren().add(disconnect);
        page.getChildren().add(running ? row(activity(b), trades(b)) : row(account, security()));
        if (running) {
            page.getChildren().add(row(account));
        } else {
            page.getChildren().add(row(activity(b), trades(b)));
        }
        page.getChildren().add(howItTrades(st, true));
    }

    private Button kill(BotLive b) {
        Button kill = Ui.button("Stop and close everything", "danger");
        kill.setDisable(busy || !b.running() && b.position() == null);
        kill.setOnAction(e -> realAction("bot.realKill"));
        return kill;
    }

    private static Node checks(JsonNode acc) {
        FlowPane f = new FlowPane(6, 6,
                Ui.badge(acc.path("spotTrading").asBoolean() ? "Spot trading ON" : "Spot trading OFF", acc.path("spotTrading").asBoolean() ? "ok" : "bad"),
                Ui.badge(acc.path("withdrawalsDisabled").asBoolean() ? "Withdrawals OFF" : "Withdrawals ON", acc.path("withdrawalsDisabled").asBoolean() ? "ok" : "bad"),
                Ui.badge(acc.path("ipRestricted").asBoolean() ? "IP restricted" : "No IP restriction", acc.path("ipRestricted").asBoolean() ? "ok" : "warn"));
        return f;
    }

    private VBox security() {
        VBox security = Ui.card("Security check", wrap("Connecting the account and arming the bot need an administrator session and a fresh email code.", "muted"));
        Button send = Ui.button("Send email code", "ghost");
        send.setDisable(busy);
        send.setOnAction(e -> sendCode());
        Button verify = Ui.button("Confirm code", "ghost");
        verify.setDisable(busy || codeChallenge == null);
        verify.setOnAction(e -> verifyCode());
        emailCode.setMaxWidth(160);
        security.getChildren().add(buttons(send, emailCode, verify));
        return security;
    }

    // ---- blocos ------------------------------------------------------------------------------------------------------

    /** Faixa de resultado: quanto rendeu, saldo, operações, pior queda. */
    private static Node summary(BotLive b) {
        HBox box = new HBox(36,
                Ui.metric("Result", BotTexts.usdSigned(b.pnl()) + "  " + BotTexts.pct(b.pnlPct()), tone(b.pnl()).equals("muted") ? "muted" : tone(b.pnl())),
                Ui.metric("Balance", BotTexts.usd(b.equity()), "muted"),
                Ui.metric("Trades", b.trades() == 0 ? "0" : b.trades() + " · " + Math.round(b.winRate()) + "%", "muted"),
                Ui.metric("Max drawdown", String.format(Locale.US, "%.2f%%", b.maxDrawdownPct()), "muted"));
        box.getStyleClass().add("card");
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    /** O que o bot está pensando, o próximo passo e a posição aberta. */
    private VBox rightNow(BotLive b) {
        // o mascote "fala": o que pensa (em destaque) e o próximo passo
        Label thought = wrap(BotTexts.thought(b), "bot-speech-thought");
        Label next = wrap(BotTexts.next(b), "muted");
        VBox speech = new VBox(4, Ui.badge(BotTexts.state(b), BotTexts.stateTone(b)), thought, next);
        speech.getStyleClass().add("bot-speech");
        speech.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(speech, javafx.scene.layout.Priority.ALWAYS);
        HBox talk = new HBox(14, detailMascot.view(), speech);
        talk.setAlignment(Pos.CENTER_LEFT);
        VBox card = Ui.card("Right now", talk);
        BotLive.Position p = b.position();
        if (p != null) {
            card.getChildren().addAll(Ui.kv("Position", p.side() + " " + String.format(Locale.US, "%.4f", p.qty()) + " ETH @ " + BotTexts.price(p.entry())
                            + " · " + ("SPOT".equals(p.market()) ? "Spot" : "Futures")),
                    Ui.kv("Stop / target", BotTexts.price(p.stop()) + " / " + BotTexts.price(p.target())),
                    Ui.kv("Open result", BotTexts.usdSigned(p.unrealized())));
        }
        String hype = b.hypeLevel();
        card.getChildren().add(Ui.kvNode("Hype guard", Ui.badge(hype, "CALM".equals(hype) ? "ok" : "ELEVATED".equals(hype) ? "warn" : "bad")));
        return card;
    }

    private static VBox activity(BotLive b) {
        VBox card = Ui.card("Activity");
        if (b.events().isEmpty()) {
            card.getChildren().add(wrap(b.running() ? "The bot is starting. Its decisions appear here." : "Start the bot to see its decisions here.", "muted"));
            return card;
        }
        GridPane g = new GridPane();
        g.setHgap(10);
        g.setVgap(6);
        int r = 0;
        for (BotLive.Event e : b.events()) {
            if (r == 14) {
                break;
            }
            Label t = Ui.label(BotTexts.hm(e.timeMs()), "mono", "muted");
            String tone = BotTexts.eventTone(e);
            Label tag = Ui.badge(BotTexts.eventTag(e), tone == null ? "muted" : tone.equals("pos") ? "ok" : tone.equals("neg") ? "bad" : "warn");
            Label text = wrap(BotTexts.eventText(e), null);
            t.setMinWidth(Region.USE_PREF_SIZE);
            tag.setMinWidth(Region.USE_PREF_SIZE);
            GridPane.setHgrow(text, Priority.ALWAYS);
            g.addRow(r++, t, tag, text);
        }
        card.getChildren().add(g);
        return card;
    }

    private static VBox trades(BotLive b) {
        VBox card = Ui.card("Trades");
        List<BotLive.Fill> fills = b.fills().stream().filter(f -> !f.action().equals("FUNDING")).limit(12).toList();
        if (fills.isEmpty()) {
            card.getChildren().add(wrap("No trades yet. The bot waits for a trend, a pullback and agreeing order flow.", "muted"));
            return card;
        }
        GridPane g = new GridPane();
        g.setHgap(12);
        g.setVgap(6);
        int r = 0;
        for (BotLive.Fill f : fills) {
            boolean open = f.action().equals("OPEN");
            String what = open ? (f.side().equals("LONG") ? "BUY" : "SELL") : "EXIT";
            Label t = Ui.label(BotTexts.hm(f.timeMs()), "mono", "muted");
            Label a = Ui.badge(what, open ? "ok" : "muted");
            Label m = Ui.label("SPOT".equals(f.market()) ? "Spot" : "Futures", "muted");
            Label px = Ui.label(BotTexts.price(f.price()), "mono");
            Label res = Ui.label(open ? BotTexts.reason(f.reason()) : BotTexts.usdSigned(f.pnl()), open ? "muted" : "mono", open ? "muted" : textTone(f.pnl()));
            for (Label l : List.of(t, a, m, px, res)) {
                l.setMinWidth(Region.USE_PREF_SIZE);
            }
            g.addRow(r++, t, a, m, px, res);
        }
        card.getChildren().add(g);
        return card;
    }

    /** Como o bot opera: fechado por padrão (a lista e o detalhe mostram o resultado, não a teoria). */
    private Node howItTrades(JsonNode st, boolean real) {
        VBox content = new VBox(8,
                wrap("1. Every 15 minutes it checks if ETH is trending (fast vs slow average) and on the right side of the 200 average.", null),
                wrap("2. In a trend it waits for a pullback to the fast average and for the trend to resume.", null),
                wrap("3. It enters only when the order book flow agrees, with a stop at 2 × ATR and a target at 2 R.", null),
                wrap("4. The hype guard halves the size in euphoria or panic and pauses entries when it is extreme.", null));
        BotLive shown = real ? ctx.bots.real() : ctx.bots.demo();
        if (!real && shown != null && shown.active()) {
            content.getChildren().add(wrap("5. Active pace: in a sideways market it buys when price bounces off the bottom of the range and sells short when it turns down at the top, with a stop at 1 × ATR and a target at 1.5 R.", null));
        }
        content.getChildren().addAll(
                Ui.kv("Risk per trade", real ? "0.5% of the budget" : shown != null && shown.tradeUsd() > 0 ? BotTexts.usd(shown.tradeUsd()) + " per trade" : "0.5%"), Ui.kv("Max daily loss", "2%, then the bot stops for the day"),
                Ui.kv("Max entries per day", "6"));
        if (real) {
            content.getChildren().addAll(Ui.kv("Stop loss", "Placed on Binance, works even with the app closed"),
                    Ui.kv("Never", "Withdraws, transfers, borrows or trades other coins"));
        }
        if (st != null) {
            JsonNode sig = st.path("signal");
            JsonNode m = st.path("micro");
            content.getChildren().addAll(Ui.label("Technical details", "card-title"),
                    Ui.kv("Regime", sig.path("regime").asText("UNKNOWN")),
                    Ui.kv("Fast average (20)", num(sig.path("emaFast"), 2)), Ui.kv("Slow average (50)", num(sig.path("emaSlow"), 2)),
                    Ui.kv("Long average (200)", num(sig.path("smaMacro"), 2)), Ui.kv("ATR (14)", num(sig.path("atr"), 2)),
                    Ui.kv("OFI 3s", num(m.path("ofi3s"), 2)), Ui.kv("Spread", num(m.path("spreadBps"), 3) + " bps"));
        }
        TitledPane how = new TitledPane("How it trades", content);
        how.setExpanded(howOpen);
        how.expandedProperty().addListener((o, a, v) -> howOpen = v);
        how.getStyleClass().add("bot-how");
        return how;
    }

    // ---- utilidades -------------------------------------------------------------------------------------------------

    private static Node row(Node... cards) {
        HBox box = new HBox(14, cards);
        for (Node c : cards) {
            HBox.setHgrow(c, Priority.ALWAYS);
            if (c instanceof Region r) {
                r.setMinWidth(0);
                r.setPrefWidth(1);
                r.setMaxWidth(Double.MAX_VALUE);
            }
        }
        box.setFillHeight(true);
        return box;
    }

    private static Node buttons(Node... nodes) {
        FlowPane f = new FlowPane(8, 8, nodes);
        for (Node n : nodes) {
            if (n instanceof Button b) {
                b.setMinWidth(Region.USE_PREF_SIZE);
            }
        }
        f.setAlignment(Pos.CENTER_LEFT);
        return f;
    }

    private static Node stacked(String key, String value) {
        VBox v = new VBox(2, Ui.label(key, "muted"), wrap(value, "bot-now"));
        return v;
    }

    private static Label wrap(String text, String style) {
        Label l = style == null ? Ui.label(text) : Ui.label(text, style);
        l.setWrapText(true);
        l.setMinHeight(Region.USE_PREF_SIZE);
        l.setMaxWidth(Double.MAX_VALUE);
        return l;
    }

    private static String tone(double v) {
        return !Double.isFinite(v) || v == 0 ? "muted" : v > 0 ? "ok" : "bad";
    }

    private static String textTone(double v) {
        return !Double.isFinite(v) || v == 0 ? "muted" : v > 0 ? "metric-ok" : "metric-bad";
    }

    private static String num(JsonNode n, int decimals) {
        return n != null && n.isNumber() && Double.isFinite(n.asDouble()) ? String.format(Locale.US, "%,." + decimals + "f", n.asDouble()) : "—";
    }

    private static String realText(String code) {
        return switch (code) {
            case "MFA_REQUIRED" -> "Confirm with the email code first (administrator only).";
            case "ADMIN_REQUIRED" -> "Only an administrator can do this.";
            case "BAD_CREDENTIALS_FORMAT" -> "The key or the secret is incomplete. Paste both again.";
            case "WITHDRAWALS_ENABLED" -> "Refused: this key can withdraw. Create a key with withdrawals off.";
            case "TRANSFERS_ENABLED" -> "Refused: this key can transfer funds. Turn transfers off.";
            case "MARGIN_ENABLED" -> "Refused: this key can borrow on margin. Turn margin loans off.";
            case "SPOT_TRADING_DISABLED", "TRADING_NOT_ALLOWED" -> "Spot trading is not enabled on this key or account.";
            case "BINANCE_-2014", "BINANCE_-2015", "BINANCE_-1022" -> "Binance rejected the key (invalid key, IP or permissions).";
            case "BINANCE_-2010" -> "Binance rejected the order (balance or filter).";
            case "BELOW_MIN_NOTIONAL" -> "The trade would be below Binance's minimum order. Raise the budget.";
            case "BUDGET_ABOVE_BALANCE" -> "The budget is larger than the USDT available.";
            case "BAD_BUDGET" -> "Enter a budget of at least 20 USDT.";
            case "REAL_NOT_CONNECTED" -> "Connect the Binance account first.";
            case "STOP_FIRST" -> "Stop the bot first.";
            case "KEYCHAIN_UNAVAILABLE" -> "The Keychain did not answer. Nothing was saved.";
            case "NETWORK", "RATE_LIMITED" -> "Binance did not answer. Try again in a moment.";
            case "CHALLENGE_INVALID" -> "That code is not valid. Check the email and try again.";
            case "CHALLENGE_EXPIRED" -> "That code expired. Request a new code.";
            case "TOO_MANY_ATTEMPTS", "COOLDOWN", "TOO_MANY_SENDS" -> "Too many requests. Wait a moment and try again.";
            default -> errorText(code);
        };
    }

    private static String errorText(String code) {
        return switch (code) {
            case "AUTH_REQUIRED" -> "Your session ended. Sign in again to use the bot.";
            case "STOP_FIRST" -> "Stop the bot before resetting the demo.";
            case "DEX_UNAVAILABLE" -> "Arbitrum DEX is not available in this version of the local service.";
            case "BAD_AMOUNT" -> "Enter an amount between US$ 10 and US$ 500,000, or leave it empty for automatic.";
            case "FEATURE_DISABLED", "unsupported_operation" -> "This version of the local service has no bot.";
            default -> "The local service did not answer. Trying again.";
        };
    }
}
