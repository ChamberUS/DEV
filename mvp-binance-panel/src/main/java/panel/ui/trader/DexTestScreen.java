package panel.ui.trader;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import panel.app.AppContext;
import panel.localservice.AuthorityGateway;
import panel.model.Snapshot;
import panel.ui.PageView;
import panel.ui.Ui;

/**
 * Carteira do bot na DEX: rede de TESTE (fase 4a) ou rede REAL (fase 4b-1, operação manual), cada uma com a sua carteira. Criar, embrulhar, comprar e
 * vender WETH/USDC na Uniswap, testar e devolver tudo. Cada ação é do administrador, uma por vez; a tela só passa o nome da rede ("test"/"real"), lado
 * e valor (nunca contrato, dados de chamada ou nó). A chave fica no serviço; na rede real o endereço de devolução pede Touch ID.
 */
public final class DexTestScreen extends PageView {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss").withZone(ZoneId.systemDefault());
    static final String BOX = "-fx-background-color: rgba(255,255,255,0.035); -fx-background-radius: 12; -fx-border-color: rgba(255,255,255,0.08); -fx-border-radius: 12; ";
    static final String EXPLORER = "https://sepolia.arbiscan.io/tx/";
    static final String EXPLORER_REAL = "https://arbiscan.io/tx/";

    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "byx-dex-screen");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> polling;
    private volatile JsonNode status;
    private volatile String loadError;
    private boolean busy;
    private boolean shown;
    private boolean confirmReturn;
    private String formError;
    private boolean returnError; // o erro veio do cartão de devolução: mostra lá, não no de negociação
    private final TextField wrap = field("dex-wrap", "0.002");
    private final TextField swapAmt = field("dex-swap-amount", "1");
    private Label estimateOut; // o "você recebe" atual (a tela é refeita a cada leitura)
    private Label wrapOut;
    private double pool;
    private String net = "test"; // "test" ou "real": a única escolha de rede que a tela manda
    private boolean buyWeth = true; // direção da troca: USDC → WETH (comprar) ou WETH → USDC (vender)
    private final TextField back = field("dex-return", "0x…");

    public DexTestScreen(AppContext ctx) {
        super(ctx);
        back.setPrefColumnCount(34);
        swapAmt.textProperty().addListener((o, a, n) -> {
            if (estimateOut != null) {
                estimateOut.setText(estimate(n, pool));
            }
        });
        wrap.textProperty().addListener((o, a, n) -> {
            if (wrapOut != null) {
                wrapOut.setText(n.isBlank() ? "0" : n.strip());
            }
        });
    }

    private static TextField field(String id, String prompt) {
        TextField f = new TextField();
        f.setId(id);
        f.setPromptText(prompt);
        f.setPrefColumnCount(8);
        return f;
    }

    @Override
    public void onShow() {
        shown = true;
        schedule(true);
    }

    @Override
    public void onHide() {
        shown = false;
        if (polling != null) {
            polling.cancel(false);
        }
    }

    @Override
    public void dispose() {
        poller.shutdownNow();
    }

    @Override
    public void onSnapshot(Snapshot s) {
        if (body.getChildren().isEmpty()) {
            rebuild(s);
        }
    }

    private boolean working() {
        JsonNode s = status;
        return s != null && s.has("job");
    }

    private void schedule(boolean now) {
        if (polling != null) {
            polling.cancel(false);
        }
        if (shown) {
            polling = poller.scheduleWithFixedDelay(this::load, now ? 0 : 2, working() ? 2 : 15, TimeUnit.SECONDS);
        }
    }

    private void load() {
        String n = net;
        AuthorityGateway.Reply r = call("dex.status");
        Platform.runLater(() -> {
            if (n.equals(net)) {
                apply(r);
            }
        });
    }

    private boolean real() {
        return "real".equals(net);
    }

    private void switchNet(String n) {
        if (n.equals(net) || busy) {
            return;
        }
        net = n;
        status = null;
        loadError = null;
        formError = null;
        confirmReturn = false;
        back.clear();
        swapAmt.clear();
        wrap.clear();
        refresh(true);
        schedule(true);
    }

    private void apply(AuthorityGateway.Reply r) {
        boolean was = working();
        if (r.ok()) {
            status = r.result();
            loadError = null;
        } else {
            loadError = r.code();
        }
        refresh();
        if (was != working()) {
            schedule(false);
        }
    }

    private AuthorityGateway.Reply call(String op, String... fields) {
        String[] all = new String[fields.length + 2];
        all[0] = "net";
        all[1] = net;
        System.arraycopy(fields, 0, all, 2, fields.length);
        try {
            return ctx.authority.dexCall(op, all);
        } catch (RuntimeException e) {
            return new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
        }
    }

    private void act(String op, String... fields) {
        if (busy) {
            return;
        }
        busy = true;
        formError = null;
        returnError = op.equals("dex.setReturn") || op.equals("dex.returnAll") || op.equals("dex.testReturn");
        confirmReturn = false;
        refresh();
        poller.execute(() -> {
            AuthorityGateway.Reply r = call(op, fields);
            Platform.runLater(() -> {
                busy = false;
                if (r.ok()) {
                    apply(r);
                } else {
                    formError = r.code();
                    refresh();
                }
                schedule(false);
            });
        });
    }

    private void refresh() {
        refresh(false);
    }

    /** force: o próprio clique pediu (virar a troca, confirmar a devolução), mesmo com um campo em foco. */
    private void refresh(boolean force) {
        boolean typing = wrap.isFocused() || swapAmt.isFocused() || back.isFocused();
        if (!shown || !force && typing && !busy && !working()) {
            return;
        }
        double v = scroll.getVvalue();
        rebuild(null);
        Platform.runLater(() -> scroll.setVvalue(v));
    }

    // ---- tela -------------------------------------------------------------------------------------------------------

    @Override
    protected void build(Snapshot s, VBox page) {
        Label badge = real() ? Ui.badge("Arbitrum One · REAL MONEY", "bad") : Ui.badge("Arbitrum Sepolia · TEST network", "warn");
        badge.setId("dex-network");
        page.getChildren().add(Ui.pageHeader("DEX wallet", real()
                ? "The bot's own wallet on Uniswap, on the real Arbitrum network. Real money: small amounts, limits enforced by the service."
                : "The bot's own wallet on Uniswap. Test tokens only: prices on the test network have nothing to do with the market.", badge));
        page.getChildren().add(netSwitch());
        JsonNode st = status;
        if (st == null) {
            page.getChildren().add(Ui.emptyState(loadError == null ? "Loading the DEX wallet…" : errorText(loadError)));
            return;
        }
        if (st.has("keyError")) {
            page.getChildren().add(Ui.label(errorText(st.path("keyError").asText()), "warn"));
        }
        if (!st.path("created").asBoolean()) {
            Button create = Ui.button("Create the bot wallet", "primary");
            create.setId("dex-create");
            create.setDisable(busy);
            create.setOnAction(e -> act("dex.create"));
            VBox box = new VBox(10,
                    Ui.label("The key is created on this Mac and stays in the service's Keychain. The panel only sees the address.", "muted"),
                    create);
            addError(box);
            page.getChildren().add(Ui.card("Bot wallet", box));
            return;
        }
        page.getChildren().add(walletCard(st));
        page.getChildren().add(tradeCard(st));
        page.getChildren().add(returnCard(st));
        page.getChildren().add(journalCard(st));
    }

    /** Teste | Arbitrum (REAL): duas carteiras separadas; trocar aqui só muda qual delas a tela mostra. */
    private Node netSwitch() {
        Button t = Ui.button("Test network", real() ? "ghost" : "primary");
        t.setId("dex-net-test");
        t.setOnAction(e -> switchNet("test"));
        Button r = Ui.button("Arbitrum (REAL)", real() ? "danger" : "ghost");
        r.setId("dex-net-real");
        r.setOnAction(e -> switchNet("real"));
        t.setDisable(busy);
        r.setDisable(busy);
        HBox h = new HBox(8, Ui.label("Network:", "muted"), t, r);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private Node walletCard(JsonNode st) {
        JsonNode b = st.path("balances");
        Label addr = Ui.label(st.path("address").asText(), "mono");
        addr.setId("dex-address");
        HBox tokens = new HBox(12, tokenTile("ETH", b.path("eth").asText(null), "Network fee (gas)"),
                tokenTile("WETH", b.path("weth").asText(null), "ETH as a token, 1 : 1"),
                tokenTile("USDC", b.path("usdc").asText(null), real() ? "Digital dollar (USDC)" : "Test dollar"));
        tokens.setId("dex-balances");
        VBox box = new VBox(12, new HBox(10, panel.design.ByxIcon.of("wallet", 18, null), Ui.label("Address", "muted"), addr, copyButton("dex-copy", st.path("address").asText())), tokens);
        ((HBox) box.getChildren().get(0)).setAlignment(Pos.CENTER_LEFT);
        if (b.has("poolUsdcPerWeth")) {
            HBox price = new HBox(8, Ui.label(real() ? "Uniswap pool price:" : "Test pool price:", "muted"), TokenIcon.amount("1", "WETH", 16), Ui.label("=", "muted"),
                    TokenIcon.amount(short2(b.path("poolUsdcPerWeth").asText()), "USDC", 16));
            price.setAlignment(Pos.CENTER_LEFT);
            box.getChildren().add(price);
        }
        if (real()) {
            JsonNode lim = st.path("limits");
            box.getChildren().add(Ui.label("To fund it, withdraw from your Binance account to this address choosing the Arbitrum One network. Start small: "
                    + "a little ETH for gas plus a few USDC.", "muted"));
            HBox caps = new HBox(8, Ui.label("Limits enforced by the service:", "muted"), Ui.label("US$ " + lim.path("usdPerAction").asText(), "mono"),
                    Ui.label("per action", "muted"), Ui.label("·", "muted"), Ui.label("US$ " + lim.path("walletUsd").asText(), "mono"), Ui.label("max. in the wallet", "muted"));
            caps.setId("dex-real-limits");
            caps.setAlignment(Pos.CENTER_LEFT);
            box.getChildren().add(caps);
        } else {
            box.getChildren().add(Ui.label("To fund it, send test ETH to this address (for example from the Safe screen). Then wrap part of it into WETH.", "muted"));
        }
        if (st.has("balanceError")) {
            HBox err = new HBox(6, Ui.label("Could not read the network. Retrying.", "warn"), Ui.label(st.path("balanceError").asText(), "mono", "muted"));
            box.getChildren().add(err);
        }
        return Ui.card("Bot wallet", box);
    }

    /** Um saldo: ícone, símbolo, valor curto (o exato no tooltip) e uma linha do que é. */
    private static Node tokenTile(String symbol, String value, String what) {
        Label v = Ui.label(value == null ? "—" : short6(value), "metric", "metric-sm", "metric-muted");
        v.setWrapText(false);
        if (value != null) {
            javafx.scene.control.Tooltip.install(v, new javafx.scene.control.Tooltip(value + " " + symbol));
        }
        HBox head = new HBox(8, TokenIcon.of(symbol, 22), Ui.label(symbol, "bot-card-name"));
        head.setAlignment(Pos.CENTER_LEFT);
        VBox t = new VBox(4, head, v, Ui.label(what, "muted"));
        t.setStyle(BOX + "-fx-padding: 12; -fx-min-width: 190;");
        return t;
    }

    private Node tradeCard(JsonNode st) {
        JsonNode lim = st.path("limits");
        boolean free = !busy && !st.has("job");
        pool = st.path("balances").path("poolUsdcPerWeth").asDouble(0);
        String from = buyWeth ? "USDC" : "WETH";
        String to = buyWeth ? "WETH" : "USDC";

        // ---- trocar (Uniswap)
        Label estimate = Ui.label("", "metric", "metric-sm", "metric-muted");
        estimate.setId("dex-estimate");
        estimate.setWrapText(false);
        estimate.setText(estimate(swapAmt.getText(), pool));
        estimateOut = estimate;
        Button flip = Ui.button("⇅", "ghost");
        flip.setId("dex-flip");
        flip.setOnAction(e -> {
            buyWeth = !buyWeth;
            swapAmt.clear();
            refresh(true);
        });
        javafx.scene.control.Tooltip.install(flip, new javafx.scene.control.Tooltip("Swap direction"));
        Button go = Ui.button(buyWeth ? "Buy WETH" : "Sell WETH", "primary");
        go.setId("dex-do-swap");
        go.setDisable(!free);
        go.setOnAction(e -> act("dex.trade", "side", buyWeth ? "BUY" : "SELL", "amount", swapAmt.getText().strip()));
        swapAmt.setPromptText(buyWeth ? "1" : "0.0005");
        VBox swap = new VBox(8,
                Ui.label("Swap on Uniswap", "bot-card-name"),
                Ui.label("You pay", "muted"), side(TokenIcon.of(from, 26), from, swapAmt, (buyWeth ? lim.path("usdc").asText() : lim.path("weth").asText()) + " " + from),
                flip,
                Ui.label("You receive (estimate)", "muted"), side(TokenIcon.of(to, 26), to, estimate, null),
                go,
                Ui.label(real() ? "The exact quote is taken just before sending. The network refuses the trade if it would get less than the quote minus 0.3%."
                        : "The exact quote is taken just before sending. The network refuses the trade if it would get less than the quote minus 1%.", "muted"));
        swap.setAlignment(Pos.TOP_LEFT);
        swap.setStyle(BOX + "-fx-padding: 16; -fx-min-width: 380; -fx-max-width: 460;");

        // ---- embrulhar (ETH → WETH, 1 : 1)
        Label same = Ui.label("", "metric", "metric-sm", "metric-muted");
        same.setWrapText(false);
        same.setText(wrap.getText().isBlank() ? "0" : wrap.getText().strip());
        wrapOut = same;
        Button w = Ui.button("Wrap", "ghost");
        w.setId("dex-do-wrap");
        w.setDisable(!free);
        w.setOnAction(e -> act("dex.wrap", "amount", wrap.getText().strip()));
        VBox wrapBox = new VBox(8,
                Ui.label("Wrap ETH into WETH", "bot-card-name"),
                Ui.label("Uniswap trades WETH, the token form of ETH. 1 ETH always becomes 1 WETH; only the gas is spent.", "muted"),
                side(TokenIcon.of("ETH", 26), "ETH", wrap, lim.path("wrapEth").asText() + " ETH"),
                arrowDown(),
                side(TokenIcon.of("WETH", 26), "WETH", same, null),
                w);
        wrapBox.setStyle(BOX + "-fx-padding: 16; -fx-min-width: 300; -fx-max-width: 380;");

        HBox row = new HBox(16, swap, wrapBox);
        row.setAlignment(Pos.TOP_LEFT);
        VBox box = new VBox(12, row);
        if (st.has("job")) {
            Label j = st.path("job").asText().equals("SET_RETURN") && real() ? Ui.badge("Waiting for Touch ID on this Mac…", "warn")
                    : Ui.badge("Working: " + jobText(st.path("job").asText()) + "… waiting for the network", "warn");
            j.setId("dex-job");
            box.getChildren().add(0, j);
        }
        if (!returnError) {
            addError(box);
        }
        for (Node n : swap.getChildren()) {
            if (n instanceof Label l && l != estimate) {
                l.setWrapText(true);
            }
        }
        return Ui.card("Trade on Uniswap", box);
    }

    /** Uma linha do cartão de troca: ícone, símbolo, campo (ou estimativa) e o limite. */
    private static HBox side(Node icon, String symbol, Node value, String hint) {
        Label sym = Ui.label(symbol, "bot-card-name");
        sym.setMinWidth(54);
        HBox h = new HBox(10, icon, sym, value);
        if (hint != null) {
            h.getChildren().addAll(Ui.label("max.", "muted"), Ui.label(hint, "mono", "muted"));
        }
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private static Node arrowDown() {
        Label a = Ui.label("↓", "muted");
        a.setStyle("-fx-font-size: 18px; -fx-padding: 0 0 0 6;");
        return a;
    }

    /** Estimativa pelo preço da pool, só para orientar (a cotação real vem do Quoter antes de enviar). */
    String estimate(String typed, double pool) {
        try {
            double v = Double.parseDouble(typed.strip().replace(',', '.'));
            if (v <= 0 || pool <= 0) {
                return "—";
            }
            return "≈ " + short6(String.valueOf(buyWeth ? v / pool : v * pool));
        } catch (NumberFormatException e) {
            return "—";
        }
    }

    private Node returnCard(JsonNode st) {
        String to = st.path("returnAddress").asText(null);
        boolean tested = st.path("returnTested").asBoolean(false);
        boolean free = !busy && !st.has("job");
        Button save = Ui.button(real() ? "Save address (Touch ID)" : "Save address", "ghost");
        save.setId("dex-save-return");
        save.setDisable(!free);
        save.setOnAction(e -> act("dex.setReturn", "address", back.getText().strip()));
        Button all = Ui.button(confirmReturn ? "Confirm: send everything back" : "Return everything", confirmReturn ? "danger" : "primary");
        all.setId("dex-return-all");
        all.setDisable(!free || to == null || real() && !tested);
        Button test = Ui.button("Send 1 USDC test", "ghost");
        test.setId("dex-test-return");
        test.setDisable(!free || to == null);
        test.setOnAction(e -> act("dex.testReturn"));
        all.setOnAction(e -> {
            if (confirmReturn) {
                act("dex.returnAll");
            } else {
                confirmReturn = true;
                refresh(true);
            }
        });
        HBox flow = new HBox(10, panel.design.ByxIcon.of("wallet", 18, null), Ui.label("Bot wallet", "bot-card-name"), Ui.label("→", "muted"),
                panel.design.ByxIcon.of("shield", 18, null), Ui.label(to == null ? "No return address yet" : shortAddr(to), to == null ? "warn" : "mono"));
        flow.setAlignment(Pos.CENTER_LEFT);
        HBox coins = new HBox(6, TokenIcon.of("USDC", 18), TokenIcon.of("ETH", 18),
                Ui.label("The WETH is turned back into ETH first; then all USDC and the ETH left after gas are sent.", "muted"));
        coins.setAlignment(Pos.CENTER_LEFT);
        VBox box = new VBox(10, flow, coins,
                Ui.label(real() ? "It is the only place this wallet can send money to. Use your Binance deposit address for the Arbitrum One network. "
                        + "Changing it asks for Touch ID." : "It is the only place this wallet can send money to.", "muted"),
                new HBox(10, back, save));
        if (to != null) {
            Label state = real() && !tested ? Ui.label("Send the 1 USDC test first and check on Binance that it arrived. Return everything unlocks after it.", "warn")
                    : Ui.label(tested ? "The 1 USDC test was sent to this address." : "Optional: send 1 USDC first to check the address.", "muted");
            state.setId("dex-return-state");
            state.setWrapText(true);
            box.getChildren().addAll(state, new HBox(10, test, all));
        } else {
            box.getChildren().add(all);
        }
        if (returnError) {
            addError(box);
        }
        return Ui.card("Return", box);
    }

    private Node journalCard(JsonNode st) {
        GridPane g = new GridPane();
        g.setHgap(14);
        g.setVgap(8);
        g.setId("dex-journal");
        int r = 0;
        for (JsonNode e : st.path("journal")) {
            String kind = e.path("kind").asText();
            Node what;
            if (e.has("error")) {
                what = Ui.label(errorText(e.path("error").asText()), "warn");
            } else if (e.has("in")) {
                HBox h = new HBox(8, amountNode(e.path("in").asText()), Ui.label("→", "muted"), amountNode(e.path("out").asText()));
                h.setAlignment(Pos.CENTER_LEFT);
                what = h;
            } else if (e.has("out")) {
                HBox h = new HBox(8, panel.design.ByxIcon.of("shield", 18, null), Ui.label(shortAddr(e.path("out").asText()), "mono"));
                h.setAlignment(Pos.CENTER_LEFT);
                what = h;
            } else {
                what = Ui.label("", "muted");
            }
            String tx = e.path("tx").asText("");
            Label txl = Ui.label(tx.length() > 14 ? tx.substring(0, 10) + "…" + tx.substring(tx.length() - 4) : tx, "mono", "muted");
            if (!tx.isEmpty()) {
                javafx.scene.control.Tooltip.install(txl, new javafx.scene.control.Tooltip((real() ? EXPLORER_REAL : EXPLORER) + tx));
            }
            Label k = Ui.label(jobText(kind), e.has("error") ? "muted" : "mono");
            k.setWrapText(false);
            g.addRow(r++, Ui.label(TIME.format(Instant.ofEpochMilli(e.path("at").asLong())), "mono", "muted"), k, what, txl);
        }
        Node body = r == 0 ? Ui.label("Nothing yet.", "muted") : g;
        return Ui.card("Journal", new VBox(8, body));
    }

    private static String shortAddr(String a) {
        return a.length() > 16 ? a.substring(0, 8) + "…" + a.substring(a.length() - 6) : a;
    }

    /** "2 USDC" → ícone USDC + "2 USDC" curto; qualquer outra coisa vira texto. */
    private static Node amountNode(String text) {
        String[] p = text.strip().split(" ");
        if (p.length == 2 && List.of("ETH", "WETH", "USDC").contains(p[1])) {
            return TokenIcon.amount(short6(p[0]), p[1], 16);
        }
        return Ui.label(text, "mono");
    }

    /** Até 6 casas, sem zeros sobrando: 0.008998837818980 → 0.008999. */
    public static String short6(String v) {
        try {
            java.math.BigDecimal d = new java.math.BigDecimal(v);
            java.math.BigDecimal r = d.setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
            if (r.signum() == 0 && d.signum() != 0) {
                return "< 0.000001";
            }
            return r.signum() == 0 ? "0" : r.toPlainString();
        } catch (NumberFormatException e) {
            return v;
        }
    }

    static String short2(String v) {
        try {
            return new java.math.BigDecimal(v).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
        } catch (NumberFormatException e) {
            return v;
        }
    }

    /** Botão "Copiar" para um endereço: o texto vai para a área de transferência e o botão mostra ✓ por 2 s. */
    public static Button copyButton(String id, String text) {
        Button b = Ui.button("Copy", "ghost");
        b.setId(id);
        b.setDisable(text == null || text.isBlank());
        b.setOnAction(e -> {
            javafx.scene.input.ClipboardContent c = new javafx.scene.input.ClipboardContent();
            c.putString(text);
            javafx.scene.input.Clipboard.getSystemClipboard().setContent(c);
            String was = b.getText();
            b.setText("✓");
            javafx.animation.PauseTransition t = new javafx.animation.PauseTransition(javafx.util.Duration.seconds(2));
            t.setOnFinished(x -> b.setText(was));
            t.play();
        });
        return b;
    }

    private void addError(VBox box) {
        if (formError != null) {
            Label err = Ui.label(errorText(formError), "warn");
            err.setId("dex-error");
            err.setWrapText(true);
            box.getChildren().add(err);
        }
    }

    static String jobText(String kind) {
        return switch (kind) {
            case "WRAP" -> "Wrap";
            case "BUY" -> "Buy";
            case "SELL" -> "Sell";
            case "RETURN" -> "Return";
            case "CREATE" -> "Wallet created";
            case "SET_RETURN" -> "Return address";
            case "TEST_RETURN" -> "Test send";
            default -> kind;
        };
    }

    static String errorText(String code) {
        return switch (code == null ? "" : code) {
            case "BAD_AMOUNT" -> "Type a positive amount, for example 0.5.";
            case "OVER_LIMIT" -> "Above the per-action limit.";
            case "OVER_LIMIT_USD" -> "Above US$ 10 for one action at the pool price now. Nothing was sent.";
            case "OVER_BUDGET" -> "The bot wallet holds more than US$ 55. Return the excess before trading. Nothing was sent.";
            case "RETURN_NOT_TESTED" -> "Send the 1 USDC test to this address first.";
            case "TOUCH_ID_REFUSED" -> "Touch ID was cancelled or refused. The return address did not change.";
            case "TOUCH_ID_TIMEOUT" -> "Touch ID was not confirmed within 2 minutes. The return address did not change.";
            case "NO_MAC_KEY" -> "This Mac's signing key (from the Safe setup) was not found, so Touch ID cannot confirm.";
            case "TOOLS_MISSING" -> "The Touch ID tool is missing from this app build.";
            case "NETWORK_OFF" -> "This network is not available in this build.";
            case "BAD_SIDE" -> "Choose buy or sell.";
            case "BUSY" -> "Another action is still waiting for the network.";
            case "NO_WALLET" -> "Create the bot wallet first.";
            case "ALREADY_CREATED" -> "The bot wallet already exists.";
            case "KEYCHAIN_UNAVAILABLE" -> "The Mac Keychain is locked or unavailable. Unlock the Mac and try again.";
            case "BAD_RETURN_ADDRESS" -> "That return address is not valid (0x + 40 characters, not the bot wallet itself).";
            case "NO_RETURN_ADDRESS" -> "Save a return address first.";
            case "NOT_ENOUGH_USDC" -> "Not enough USDC in the bot wallet.";
            case "NOT_ENOUGH_WETH" -> "Not enough WETH in the bot wallet. Wrap some ETH first.";
            case "NO_LIQUIDITY" -> "The pool has no liquidity for this amount.";
            case "WOULD_REVERT" -> "The network would refuse this (price moved beyond the limit, or not enough gas). Nothing was sent.";
            case "REVERTED" -> "The network refused the transaction. Only the gas was spent.";
            case "INSUFFICIENT_GAS_FUNDS" -> "Not enough ETH for gas. Send a little ETH to the bot wallet.";
            case "NOT_CONFIRMED" -> "Sent, but not confirmed within 90 seconds. Check the journal again in a moment.";
            case "NETWORK_MISMATCH" -> "The node answered for another network. Nothing was sent.";
            case "RATE_LIMITED", "NETWORK", "RPC_ERROR" -> "The network node did not answer. Try again.";
            case "ADMIN_REQUIRED" -> "Only an administrator can use the bot wallet.";
            case "AUTH_REQUIRED" -> "Sign in to use the DEX wallet.";
            case "FEATURE_DISABLED", "AUTHORITY_UNAVAILABLE" -> "The local service is not available.";
            default -> "Something went wrong (" + code + ").";
        };
    }
}
