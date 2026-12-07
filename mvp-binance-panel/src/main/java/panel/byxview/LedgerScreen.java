package panel.byxview;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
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
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import panel.app.AppContext;
import panel.localservice.AuthorityGateway;
import panel.model.Snapshot;
import panel.ui.PageView;
import panel.ui.Ui;

/**
 * Livro-razão, fase 1: carteiras SÓ LEITURA. Mostra o que o serviço leu nas cadeias (Ethereum, Arbitrum, Base e BYX), por carteira e por grupo, e o
 * diário de mudanças. Nada aqui move dinheiro: a tela só pede ao serviço para observar ou deixar de observar um endereço.
 */
public final class LedgerScreen extends PageView {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault());

    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "byx-ledger-screen");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> polling;
    private volatile JsonNode status;
    private volatile JsonNode history;
    private volatile String loadError;
    private volatile boolean busy;
    private String formError;
    private String notice;
    private String group = "TREASURY";
    private String confirmRemove;
    private boolean shown;
    private final TextField name = new TextField();
    private final TextField address = new TextField();

    public LedgerScreen(AppContext ctx) {
        super(ctx);
        name.setPromptText("e.g. Treasury, Bot, Ana");
        address.setPromptText("0x… or byx1…");
        name.setId("ledger-name");
        address.setId("ledger-address");
    }

    @Override
    public void onShow() {
        shown = true;
        if (polling == null || polling.isDone()) {
            polling = poller.scheduleWithFixedDelay(this::load, 0, 20, TimeUnit.SECONDS);
        }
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

    private void load() {
        AuthorityGateway.Reply st = call("ledger.status");
        AuthorityGateway.Reply hi = st.ok() ? call("ledger.history") : null;
        Platform.runLater(() -> {
            if (st.ok()) {
                status = st.result();
                loadError = null;
            } else {
                loadError = st.code();
            }
            if (hi != null && hi.ok()) {
                history = hi.result();
            }
            refresh();
        });
    }

    private AuthorityGateway.Reply call(String op, String... fields) {
        try {
            return ctx.authority.ledgerCall(op, fields);
        } catch (RuntimeException e) {
            return new AuthorityGateway.Reply(false, "AUTHORITY_UNAVAILABLE", null);
        }
    }

    /** Reconstrói mantendo a rolagem; nunca enquanto o usuário digita. */
    private void refresh() {
        if (!shown || name.isFocused() && name.getScene() != null || address.isFocused() && address.getScene() != null) {
            return;
        }
        double v = scroll.getVvalue();
        rebuild(null);
        Platform.runLater(() -> scroll.setVvalue(v));
    }

    private void act(String op, String... fields) {
        if (busy) {
            return;
        }
        busy = true;
        formError = null;
        notice = null;
        refresh();
        poller.execute(() -> {
            AuthorityGateway.Reply r = call(op, fields);
            AuthorityGateway.Reply hi = r.ok() ? call("ledger.history") : null;
            Platform.runLater(() -> {
                busy = false;
                if (r.ok()) {
                    status = r.result();
                    if (hi != null && hi.ok()) {
                        history = hi.result();
                    }
                    switch (op) {
                        case "ledger.watchAdd" -> {
                            name.clear();
                            address.clear();
                            notice = "Wallet added. Balances appear after the next read.";
                        }
                        case "ledger.watchRemove" -> notice = "Wallet removed from the list. Its history stays in the journal.";
                        case "ledger.refresh" -> notice = "Reading the chains now.";
                        default -> {
                        }
                    }
                } else {
                    formError = r.code();
                }
                confirmRemove = null;
                refresh();
            });
        });
    }

    // ---- tela -------------------------------------------------------------------------------------------------------

    @Override
    protected void build(Snapshot s, VBox page) {
        Button refreshNow = Ui.button("Read now", "ghost");
        refreshNow.setId("ledger-refresh");
        refreshNow.setDisable(busy);
        refreshNow.setOnAction(e -> act("ledger.refresh"));
        page.getChildren().add(Ui.pageHeader("Ledger", "Read-only wallets on Ethereum, Arbitrum, Base and the BYX chain. This screen cannot move money.", refreshNow));
        JsonNode st = status;
        if (st == null) {
            page.getChildren().add(Ui.emptyState(loadError == null ? "Loading the ledger…" : errorText(loadError)));
            page.getChildren().add(addCard());
            return;
        }
        page.getChildren().add(summary(st));
        page.getChildren().add(networks(st));
        if (st.path("truncated").asBoolean()) {
            page.getChildren().add(Ui.label("Many assets with balance: showing totals only.", "muted"));
        }
        FlowPane cards = new FlowPane(14, 14);
        for (JsonNode w : st.path("watches")) {
            cards.getChildren().add(walletCard(w));
        }
        if (cards.getChildren().isEmpty()) {
            page.getChildren().add(Ui.emptyState("No wallets yet. Add an address below: the app only reads it."));
        } else {
            page.getChildren().add(cards);
        }
        page.getChildren().add(addCard());
        page.getChildren().add(journalCard(st));
    }

    private Node summary(JsonNode st) {
        JsonNode g = st.path("groups");
        HBox row = new HBox(14,
                Ui.metric("Total (est.)", usd(st.path("totalUsd").asDouble()), "ok"),
                Ui.metric("Treasury", usd(g.path("TREASURY").asDouble()), "muted"),
                Ui.metric("Bots", usd(g.path("BOT").asDouble()), "muted"),
                Ui.metric("Team", usd(g.path("TEAM").asDouble()), "muted"));
        row.setId("ledger-summary");
        boolean ok = "OK".equals(st.path("journal").path("integrity").asText());
        Label integrity = Ui.badge(ok ? "Journal verified" : "Journal broken", ok ? "ok" : "bad");
        integrity.setId("ledger-integrity");
        Label entries = Ui.label(st.path("journal").path("entries").asInt() + " entries · " + st.path("journal").path("head").asText(), "muted", "mono");
        HBox j = new HBox(10, integrity, entries);
        j.setAlignment(Pos.CENTER_LEFT);
        Label est = Ui.label("Dollar values are estimates: stablecoins at US$ 1, ETH and BTC at the Binance public price. BYX has no market price yet.", "muted");
        est.setWrapText(true);
        return new VBox(10, row, j, est);
    }

    private Node networks(JsonNode st) {
        FlowPane row = new FlowPane(8, 8);
        row.setId("ledger-networks");
        for (JsonNode n : st.path("networks")) {
            String state = n.path("state").asText();
            String when = n.path("at").asLong() > 0 && "OK".equals(state) ? " · " + TIME.format(Instant.ofEpochMilli(n.path("at").asLong())) : "";
            row.getChildren().add(Ui.badge(n.path("name").asText() + " · " + networkText(state) + when, networkTone(state)));
        }
        return row;
    }

    static String networkText(String state) {
        return switch (state) {
            case "OK" -> "read";
            case "IDLE" -> "no wallets";
            case "WAITING" -> "waiting";
            case "UNAVAILABLE" -> "no BYX node in this build";
            case "RATE_LIMITED" -> "node busy, retrying";
            case "NETWORK_MISMATCH" -> "wrong network, ignored";
            case "NETWORK" -> "offline";
            default -> "read failed";
        };
    }

    static String networkTone(String state) {
        return switch (state) {
            case "OK" -> "ok";
            case "IDLE", "WAITING", "UNAVAILABLE" -> "muted";
            default -> "warn";
        };
    }

    private Node walletCard(JsonNode w) {
        VBox card = new VBox(10);
        card.getStyleClass().addAll("card");
        card.setPrefWidth(420);
        card.setMaxWidth(420);
        Label title = Ui.label(w.path("label").asText(), "bot-card-name");
        Label addr = Ui.label(shortAddress(w.path("address").asText()), "muted", "mono");
        addr.setId("ledger-address-" + w.path("id").asText());
        javafx.scene.control.Tooltip.install(addr, new javafx.scene.control.Tooltip(w.path("address").asText()));
        VBox id = new VBox(2, title, addr);
        String priced = w.path("priced").asBoolean(true) ? "" : " +";
        HBox head = new HBox(12, id, Ui.spacer(), Ui.badge(groupText(w.path("group").asText()), "muted"), Ui.label(usd(w.path("usd").asDouble()) + priced, "mono"));
        head.setAlignment(Pos.CENTER_LEFT);
        card.getChildren().add(head);
        GridPane rows = new GridPane();
        rows.setHgap(14);
        rows.setVgap(4);
        int r = 0;
        for (JsonNode b : w.path("balances")) {
            Label net = Ui.label(netName(b.get(0).asText()), "muted");
            Label asset = Ui.label(b.get(1).asText(), "mono");
            Label amount = Ui.label(b.get(2).asText(), "mono");
            Label value = Ui.label(b.get(3).isNull() ? "—" : usd(b.get(3).asDouble()), "muted", "mono");
            for (Label l : List.of(net, asset, amount, value)) {
                l.setMinWidth(Region.USE_PREF_SIZE);
            }
            rows.addRow(r++, net, asset, amount, value);
        }
        card.getChildren().add(r == 0 ? Ui.label("No balance found on the networks read.", "muted") : rows);
        String wid = w.path("id").asText();
        Button remove = Ui.button(wid.equals(confirmRemove) ? "Confirm remove" : "Remove", wid.equals(confirmRemove) ? "danger" : "ghost");
        remove.setId("ledger-remove-" + wid);
        remove.setDisable(busy);
        remove.setOnAction(e -> {
            if (wid.equals(confirmRemove)) {
                act("ledger.watchRemove", "watchId", wid);
            } else {
                confirmRemove = wid;
                refresh();
            }
        });
        HBox foot = new HBox(remove);
        foot.setAlignment(Pos.CENTER_RIGHT);
        card.getChildren().add(foot);
        return card;
    }

    private Node addCard() {
        Button treasury = groupButton("Treasury", "TREASURY");
        Button bot = groupButton("Bot", "BOT");
        Button team = groupButton("Team", "TEAM");
        HBox groups = new HBox(6, treasury, bot, team);
        Button add = Ui.button("Add wallet", "primary");
        add.setId("ledger-add");
        add.setDisable(busy);
        add.setOnAction(e -> act("ledger.watchAdd", "label", name.getText().strip(), "group", group, "address", address.getText().strip()));
        name.setPrefColumnCount(18);
        address.setPrefColumnCount(34);
        VBox form = new VBox(10,
                Ui.label("Only the public address. Never paste a recovery phrase or private key here.", "muted"),
                new HBox(10, new VBox(4, Ui.label("Name", "muted"), name), new VBox(4, Ui.label("Group", "muted"), groups)),
                new VBox(4, Ui.label("Address", "muted"), address),
                add);
        if (formError != null) {
            Label err = Ui.label(errorText(formError), "warn");
            err.setId("ledger-error");
            err.setWrapText(true);
            form.getChildren().add(err);
        }
        if (notice != null) {
            Label n = Ui.label(notice, "muted");
            n.setId("ledger-notice");
            form.getChildren().add(n);
        }
        return Ui.card("Watch a wallet", form);
    }

    private Button groupButton(String text, String value) {
        Button b = Ui.button(text, group.equals(value) ? "primary" : "ghost");
        b.setId("ledger-group-" + value.toLowerCase(Locale.ROOT));
        b.setOnAction(e -> {
            group = value;
            refresh();
        });
        return b;
    }

    private Node journalCard(JsonNode st) {
        VBox box = new VBox(6);
        JsonNode h = history;
        GridPane g = new GridPane();
        g.setHgap(14);
        g.setVgap(4);
        g.setId("ledger-history");
        int r = 0;
        if (h != null) {
            for (String head : List.of("Time", "Wallet", "Network", "Asset", "Change", "Balance")) {
                g.add(Ui.label(head, "muted"), g.getColumnCount(), 0);
            }
            r = 1;
            for (JsonNode e : h.path("entries")) {
                boolean opening = "OPENING".equals(e.path("kind").asText());
                String delta = e.path("delta").asText();
                Label change = Ui.label(opening ? "Opening " + delta : (delta.startsWith("-") ? delta : "+" + delta), "mono",
                        opening ? "muted" : delta.startsWith("-") ? "metric-bad" : "metric-ok");
                g.addRow(r++, Ui.label(DAY_TIME.format(Instant.ofEpochMilli(e.path("at").asLong())), "mono", "muted"), Ui.label(e.path("wallet").asText()),
                        Ui.label(netName(e.path("net").asText()), "muted"), Ui.label(e.path("asset").asText(), "mono"), change, Ui.label(e.path("balance").asText(), "mono"));
            }
        }
        if (r <= 1) {
            box.getChildren().add(Ui.label("No movements yet. Each balance change seen on a chain is written here and chained by hash.", "muted"));
        } else {
            box.getChildren().add(g);
        }
        return Ui.card("Journal", box);
    }

    // ---- textos -----------------------------------------------------------------------------------------------------

    static String usd(double v) {
        return String.format(Locale.US, "US$ %,.2f", v);
    }

    static String shortAddress(String a) {
        return a.length() <= 16 ? a : a.substring(0, 8) + "…" + a.substring(a.length() - 6);
    }

    static String netName(String id) {
        return switch (id) {
            case "ETHEREUM" -> "Ethereum";
            case "ARBITRUM" -> "Arbitrum";
            case "BASE" -> "Base";
            case "BYX" -> "BYX";
            default -> id;
        };
    }

    static String groupText(String g) {
        return switch (g) {
            case "TREASURY" -> "Treasury";
            case "BOT" -> "Bot";
            case "TEAM" -> "Team";
            default -> g;
        };
    }

    static String errorText(String code) {
        return switch (code == null ? "" : code) {
            case "BAD_ADDRESS" -> "That is not a valid address. Use 0x followed by 40 characters, or a byx1 address.";
            case "BAD_LABEL" -> "Give the wallet a short name (up to 40 letters or numbers).";
            case "DUPLICATE" -> "This address is already on the list.";
            case "LIMIT" -> "The list is full (10 wallets). Remove one first.";
            case "ADMIN_REQUIRED" -> "Only an administrator can change the list.";
            case "AUTH_REQUIRED" -> "Sign in to see the ledger.";
            case "FEATURE_DISABLED", "AUTHORITY_UNAVAILABLE" -> "The local service is not available.";
            default -> "Something went wrong (" + code + "). Try again.";
        };
    }
}
