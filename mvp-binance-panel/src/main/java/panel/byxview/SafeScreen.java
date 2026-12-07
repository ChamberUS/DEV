package panel.byxview;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import panel.app.AppContext;
import panel.localservice.AuthorityGateway;
import panel.model.Snapshot;
import panel.ui.PageView;
import panel.ui.Ui;

/**
 * Safe 2 de 3 (fase 2d-1, SÓ REDE DE TESTE): saldo, donos e o envio guiado — Touch ID no Mac, QR na tela para o iPhone, câmera do Mac lê a resposta,
 * o serviço simula e envia. A tela só passa destino e valor; Touch ID, câmera, assinaturas e rede ficam no serviço e nas ferramentas do app.
 */
public final class SafeScreen extends PageView {
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "byx-safe-screen");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> polling;
    private volatile JsonNode status;
    private volatile String loadError;
    private volatile boolean busy;
    private String formError;
    private String lastStep = "";
    private boolean shown;
    private boolean confirmSwap;
    private final TextField to = new TextField();
    private final TextField amount = new TextField();

    public SafeScreen(AppContext ctx) {
        super(ctx);
        to.setPromptText("0x… (destination)");
        amount.setPromptText("0.005");
        to.setId("safe-to");
        amount.setId("safe-amount");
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

    private boolean active() {
        JsonNode s = status;
        String step = s == null ? "IDLE" : s.path("job").path("step").asText("IDLE");
        return !step.equals("IDLE") && !step.equals("DONE") && !step.equals("FAILED");
    }

    /** 1 s enquanto há pedido em andamento (Touch ID, câmera, envio); 20 s parado. */
    private void schedule(boolean now) {
        if (polling != null) {
            polling.cancel(false);
        }
        if (shown) {
            polling = poller.scheduleWithFixedDelay(this::load, now ? 0 : 1, active() ? 1 : 20, TimeUnit.SECONDS);
        }
    }

    private void load() {
        AuthorityGateway.Reply st = call("safe.status");
        Platform.runLater(() -> apply(st));
    }

    private void apply(AuthorityGateway.Reply r) {
        boolean wasActive = active();
        if (r.ok()) {
            status = r.result();
            loadError = null;
        } else {
            loadError = r.code();
        }
        String step = status == null ? "" : status.path("job").path("step").asText();
        if (!step.equals(lastStep)) {
            lastStep = step;
            if (step.equals("DONE")) {
                to.clear();
                amount.clear();
            }
        }
        refresh();
        if (wasActive != active()) {
            schedule(false);
        }
    }

    private AuthorityGateway.Reply call(String op, String... fields) {
        try {
            return ctx.authority.safeCall(op, fields);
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
        confirmSwap = false;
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
        if (!shown || to.isFocused() && to.getScene() != null || amount.isFocused() && amount.getScene() != null) {
            if (shown && active()) {
                // durante um pedido os campos estão travados: redesenha mesmo assim
            } else {
                return;
            }
        }
        double v = scroll.getVvalue();
        rebuild(null);
        Platform.runLater(() -> scroll.setVvalue(v));
    }

    // ---- tela -------------------------------------------------------------------------------------------------------

    @Override
    protected void build(Snapshot s, VBox page) {
        Label net = Ui.badge("Arbitrum Sepolia · TEST network", "warn");
        net.setId("safe-network");
        page.getChildren().add(Ui.pageHeader("Safe", "2-of-3 wallet: Mac Touch ID + iPhone Face ID, with the paper as backup. Test ETH only: no real money.", net));
        JsonNode st = status;
        if (st == null) {
            page.getChildren().add(Ui.emptyState(loadError == null ? "Loading the Safe…" : errorText(loadError)));
            return;
        }
        if (!st.path("available").asBoolean()) {
            page.getChildren().add(Ui.emptyState("The Safe tools are not in this build of the app."));
            return;
        }
        page.getChildren().add(summary(st));
        page.getChildren().add(jobCard(st));
        page.getChildren().add(ownersCard(st));
    }

    private Node summary(JsonNode st) {
        JsonNode c = st.path("chain");
        if (c.isMissingNode()) {
            String e = st.path("chainError").asText(null);
            return Ui.label(e == null ? "Reading the test network…" : "Could not read the test network (" + e + "). Retrying.", e == null ? "muted" : "warn");
        }
        HBox row = new HBox(14,
                withEth(Ui.metric("Balance", c.path("balanceEth").asText("—") + " ETH", "ok")),
                Ui.metric("Signatures required", c.path("threshold").asText("?") + " of " + c.path("owners").size(), "muted"),
                Ui.metric("Operations done", c.path("nonce").asText("—"), "muted"),
                withEth(Ui.metric("Gas wallet", panel.ui.trader.DexTestScreen.short6(c.path("gasEth").asText("—")) + " ETH", "muted")));
        row.setId("safe-summary");
        Label addr = Ui.label("Safe " + c.path("safe").asText(), "muted", "mono");
        addr.setId("safe-address");
        VBox box = new VBox(10, row, new HBox(10, addr, panel.ui.trader.DexTestScreen.copyButton("safe-copy", c.path("safe").asText())));
        if (st.has("chainError")) {
            box.getChildren().add(Ui.label("Last read failed (" + st.path("chainError").asText() + "). Showing the previous values.", "warn"));
        }
        return box;
    }

    private Node jobCard(JsonNode st) {
        JsonNode job = st.path("job");
        String step = job.path("step").asText("IDLE");
        boolean swap = "swap".equals(job.path("kind").asText());
        VBox box = new VBox(12);
        box.setId("safe-job");
        Button cancel = Ui.button("Cancel", "ghost");
        cancel.setId("safe-cancel");
        cancel.setDisable(busy);
        cancel.setOnAction(e -> act("safe.cancel"));
        switch (step) {
            case "PAIR_SCAN" -> box.getChildren().addAll(
                    steps(swap, 0),
                    Ui.label("On the NEW iPhone, open BYX Signer and show its pairing QR to the Mac camera.", "bot-card-name"),
                    Ui.label("The Mac camera is on. It turns off by itself after two minutes.", "muted"), cancel);
            case "TOUCH_ID" -> box.getChildren().addAll(
                    steps(swap, 1),
                    Ui.label("Confirm with Touch ID on the Mac.", "bot-card-name"),
                    Ui.label("The Mac signs only this request. The iPhone or the paper must still sign it.", "muted"), cancel);
            case "SHOW_QR", "RESPONSE_SCAN" -> {
                box.getChildren().add(steps(swap, step.equals("SHOW_QR") ? 2 : 3));
                box.getChildren().add(requestLines(job));
                Canvas qr = qr(job.path("qr"));
                Button read = Ui.button(step.equals("SHOW_QR") ? "The iPhone shows its QR: read it" : "Reading with the Mac camera…", "primary");
                read.setId("safe-read");
                read.setDisable(busy || !step.equals("SHOW_QR"));
                read.setOnAction(e -> act("safe.scan"));
                VBox how = new VBox(8,
                        Ui.label("1. On the iPhone, open BYX Signer and scan this QR.", "muted"),
                        Ui.label("2. Check that the amount and the code match this screen.", "muted"),
                        Ui.label(swap ? "3. Tap the orange button to sign with the PAPER (24 words)." : "3. Sign with Face ID, or with the orange PAPER button if the iPhone key is lost.", "muted"),
                        Ui.label("4. Click the button below and show the iPhone's QR to the Mac camera.", "muted"),
                        read, cancel);
                for (Node n : how.getChildren()) {
                    if (n instanceof Label l) {
                        l.setWrapText(true);
                    }
                }
                if (job.has("error")) {
                    Label err = Ui.label(errorText(job.path("error").asText()), "warn");
                    err.setId("safe-retry");
                    err.setWrapText(true);
                    how.getChildren().add(0, err);
                }
                how.setMaxWidth(440);
                HBox row = new HBox(24, qr, how);
                row.setAlignment(Pos.TOP_LEFT);
                box.getChildren().add(row);
            }
            case "SENDING" -> box.getChildren().addAll(steps(swap, 4), requestLines(job),
                    Ui.label("Both signatures are here. Simulating, then sending to the test network…", "bot-card-name"));
            default -> {
                if (step.equals("DONE")) {
                    Label ok = Ui.badge(swap ? "iPhone replaced" : "Sent", "ok");
                    Label tx = Ui.label(job.path("tx").asText(""), "mono", "muted");
                    tx.setId("safe-tx");
                    HBox done = new HBox(10, ok, Ui.label("Transaction", "muted"), tx);
                    done.setAlignment(Pos.CENTER_LEFT);
                    box.getChildren().add(done);
                } else if (step.equals("FAILED")) {
                    Label err = Ui.label(errorText(job.path("error").asText()), "warn");
                    err.setId("safe-failed");
                    err.setWrapText(true);
                    box.getChildren().add(err);
                }
                box.getChildren().add(sendForm());
            }
        }
        return Ui.card(swap ? "Replace the iPhone" : "Send test ETH", box);
    }

    private Node sendForm() {
        to.setPrefColumnCount(36);
        amount.setPrefColumnCount(10);
        Button send = Ui.button("Send with Touch ID", "primary");
        send.setId("safe-send");
        send.setDisable(busy);
        send.setOnAction(e -> act("safe.send", "to", to.getText().strip(), "valueEth", amount.getText().strip()));
        Button swap = Ui.button(confirmSwap ? "Start: read the new iPhone" : "Replace the iPhone…", confirmSwap ? "danger" : "ghost");
        swap.setId("safe-swap");
        swap.setDisable(busy);
        swap.setOnAction(e -> {
            if (confirmSwap) {
                act("safe.swapIphone");
            } else {
                confirmSwap = true;
                refresh();
            }
        });
        VBox form = new VBox(10,
                new HBox(10, new VBox(4, Ui.label("To", "muted"), to), new VBox(4, Ui.label("Amount (ETH)", "muted"), amount)),
                Ui.label("Up to 0.1 test ETH per send. The Mac asks for Touch ID, then the iPhone signs.", "muted"),
                send);
        if (formError != null) {
            Label err = Ui.label(errorText(formError), "warn");
            err.setId("safe-error");
            err.setWrapText(true);
            form.getChildren().add(err);
        }
        VBox swapBox = new VBox(6, Ui.label("Lost or new iPhone: the Mac and the paper (typed on the new iPhone) replace the iPhone owner.", "muted"), swap);
        if (confirmSwap) {
            swapBox.getChildren().add(1, Ui.label("Have the new iPhone with BYX Signer installed, and the paper, at hand.", "warn"));
        }
        form.getChildren().add(swapBox);
        return form;
    }

    private static Node steps(boolean swap, int current) {
        String[] names = swap ? new String[] {"New iPhone", "Touch ID", "Paper on iPhone", "Mac camera", "Send"}
                : new String[] {"", "Touch ID", "iPhone signs", "Mac camera", "Send"};
        HBox row = new HBox(6);
        row.setAlignment(Pos.CENTER_LEFT);
        for (int i = swap ? 0 : 1; i < names.length; i++) {
            row.getChildren().add(Ui.badge(names[i], i < current ? "ok" : i == current ? "warn" : "muted"));
        }
        return row;
    }

    private static Node requestLines(JsonNode job) {
        String hash = job.path("hash").asText("");
        String code = hash.length() >= 10 ? hash.substring(0, 6) + "…" + hash.substring(hash.length() - 4) : hash;
        String what = "swap".equals(job.path("kind").asText()) ? "Replace the iPhone owner"
                : "Send " + eth(job.path("valueWei").asText("0")) + " ETH to " + LedgerScreen.shortAddress(job.path("to").asText());
        GridPane g = new GridPane();
        g.setHgap(14);
        g.setVgap(4);
        g.addRow(0, Ui.label("Request", "muted"), Ui.label(what, "mono"));
        g.addRow(1, Ui.label("Code", "muted"), Ui.label(code, "mono"));
        g.addRow(2, Ui.label("Safe nonce", "muted"), Ui.label(job.path("nonce").asText(), "mono"));
        g.setId("safe-request");
        return g;
    }

    /** Métrica com o ícone do ETH ao lado, alinhado ao número. */
    private static Node withEth(VBox metric) {
        HBox h = new HBox(10, panel.ui.trader.TokenIcon.of("ETH", 26), metric);
        h.setAlignment(Pos.BOTTOM_LEFT);
        return h;
    }

    static String eth(String wei) {
        try {
            return new BigDecimal(wei).movePointLeft(18).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return "?";
        }
    }

    /** QR desenhado a partir da matriz de módulos que o serviço mandou (1 = escuro), sempre preto no branco para a câmera do iPhone. */
    static Canvas qr(JsonNode q) {
        int n = q.path("n").asInt();
        byte[] bits;
        try {
            bits = HexFormat.of().parseHex(q.path("bits").asText(""));
        } catch (IllegalArgumentException e) {
            bits = new byte[0];
        }
        int module = n > 0 ? Math.max(3, 300 / n) : 3;
        int quiet = module * 2;
        Canvas c = new Canvas(n * module + 2 * quiet, n * module + 2 * quiet);
        c.setId("safe-qr");
        GraphicsContext g = c.getGraphicsContext2D();
        g.setFill(Color.WHITE);
        g.fillRect(0, 0, c.getWidth(), c.getHeight());
        g.setFill(Color.BLACK);
        for (int i = 0; i < n * n && i / 8 < bits.length; i++) {
            if ((bits[i / 8] & (0x80 >> (i % 8))) != 0) {
                g.fillRect(quiet + (i % n) * module, quiet + (i / n) * module, module, module);
            }
        }
        return c;
    }

    private Node ownersCard(JsonNode st) {
        JsonNode c = st.path("chain");
        GridPane g = new GridPane();
        g.setHgap(14);
        g.setVgap(6);
        g.setId("safe-owners");
        java.util.Set<String> owners = new java.util.HashSet<>();
        for (JsonNode o : c.path("owners")) {
            owners.add(o.asText().toLowerCase(java.util.Locale.ROOT));
        }
        int r = 0;
        r = owner(g, r, "Mac (Touch ID)", c.path("signerA").asText(""), owners, null);
        r = owner(g, r, "iPhone (Face ID)", c.path("signerB").asText(""), owners, c.path("iphonePaired").asBoolean() ? null : "not paired with this Mac");
        owner(g, r, "Paper (24 words)", c.path("paper").asText(""), owners, null);
        VBox box = new VBox(8, g, Ui.label("Any 2 of the 3 sign. The paper stays offline; it is only typed on the iPhone, never on the Mac.", "muted"));
        return Ui.card("Owners", box);
    }

    private static int owner(GridPane g, int r, String name, String address, java.util.Set<String> owners, String warn) {
        boolean in = !address.isEmpty() && owners.contains(address.toLowerCase(java.util.Locale.ROOT));
        Label a = Ui.label(address.isEmpty() ? "—" : LedgerScreen.shortAddress(address), "mono", "muted");
        javafx.scene.control.Tooltip.install(a, new javafx.scene.control.Tooltip(address));
        Label state = warn != null ? Ui.badge(warn, "warn") : Ui.badge(in ? "owner" : "not an owner", in ? "ok" : "warn");
        g.addRow(r, Ui.label(name), a, state);
        return r + 1;
    }

    // ---- textos -----------------------------------------------------------------------------------------------------

    static String errorText(String code) {
        return switch (code == null ? "" : code) {
            case "BAD_ADDRESS" -> "That is not a valid address. Use 0x followed by 40 characters.";
            case "BAD_AMOUNT" -> "Type an amount in ETH, for example 0.005.";
            case "OVER_LIMIT" -> "Up to 0.1 test ETH per send.";
            case "OVER_BALANCE" -> "The Safe does not have that much. Send at most the balance shown above.";
            case "REQUEST_QR_NOT_SIGNATURE" -> "The camera read this Mac's own request QR (probably on the iPhone screen). On the iPhone: scan, approve with Face ID, then show the NEW QR that appears.";
            case "OWNERS_QR_NOT_SIGNATURE" -> "That was the iPhone's owners QR. Show the QR that appears after signing with Face ID.";
            case "BUSY" -> "Another request is in progress. Finish or cancel it first.";
            case "NOTHING_TO_SCAN" -> "There is no request waiting for the iPhone.";
            case "TOOLS_MISSING" -> "The Safe tools are not in this build of the app.";
            case "ADMIN_REQUIRED" -> "Only an administrator can move the Safe.";
            case "AUTH_REQUIRED" -> "Sign in to use the Safe.";
            case "PAIRING_QR_NOT_SIGNATURE" -> "That was the iPhone's PAIRING QR. Scan this request on the iPhone, sign it, then show the QR that appears after signing.";
            case "NOT_A_SIGNATURE_QR" -> "That QR is not a BYX Signer signature. Show the QR that appears after signing.";
            case "OTHER_REQUEST" -> "That signature is for another request. Scan this QR on the iPhone and sign again.";
            case "SCAN_TIMEOUT" -> "The camera saw no QR in time. Click the button and try again.";
            case "SIGNATURE_QR_NOT_PAIRING" -> "That was a signature QR. On the new iPhone, show the pairing QR instead.";
            case "NOT_A_PAIRING_QR" -> "That QR is not a BYX Signer pairing code.";
            case "CAMERA_DENIED" -> "The Mac camera is blocked for BYX. Allow it in System Settings › Privacy & Security › Camera.";
            case "NO_CAMERA" -> "No camera found on this Mac.";
            case "TOUCH_ID_TIMEOUT" -> "Touch ID was not confirmed in time. Try again.";
            case "SIMULATION_FAILED" -> "The Safe would refuse this transaction, so nothing was sent. Check the balance and the destination.";
            case "BAD_IPHONE_SIGNATURE" -> "The iPhone signature did not verify. Is this the iPhone paired with this Mac?";
            case "NOT_THE_PAPER_OWNER" -> "Those words belong to another paper, not to the owner of this Safe.";
            case "OLD_IPHONE_NOT_OWNER" -> "The iPhone on record is not an owner of this Safe anymore.";
            case "BAD_CODE" -> "That pairing code is not valid.";
            case "NO_PENDING" -> "The request expired. Start again.";
            case "FEATURE_DISABLED", "AUTHORITY_UNAVAILABLE" -> "The local service is not available.";
            default -> "Something went wrong (" + code + "). Nothing was sent unless a transaction appears above.";
        };
    }
}
