package panel.byxview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Labeled;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import panel.FakeAuthority;
import panel.app.AppContext;
import panel.localservice.AuthorityGateway;

/** Livro-razão (fase 1): a tela mostra só o que o serviço leu e pede apenas operações de lista; nada move dinheiro. */
class LedgerScreenTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String STATUS = """
            {"readOnly":true,"refreshedAt":1,"maxWatches":10,
             "networks":[{"id":"ETHEREUM","name":"Ethereum","state":"OK","at":1},{"id":"ARBITRUM","name":"Arbitrum","state":"RATE_LIMITED","at":1},
                         {"id":"BASE","name":"Base","state":"OK","at":1},{"id":"BYX","name":"BYX","state":"UNAVAILABLE","at":1}],
             "watches":[{"id":"ab12cd34","label":"Tesouraria","group":"TREASURY","kind":"EVM","address":"0x00000000000000000000000000000000000000a1",
                         "balances":[["ETHEREUM","ETH","1.25",3750.0],["ARBITRUM","USDC","1000",1000.0]],"usd":4750.0,"priced":true}],
             "totalUsd":4750.0,"groups":{"TREASURY":4750.0,"BOT":0,"TEAM":0},"prices":{"ETH":3000},
             "journal":{"entries":2,"integrity":"OK","head":"abcdef012345"}}""";
    static final String HISTORY = """
            {"entries":[{"seq":2,"at":1,"wallet":"Tesouraria","net":"ETHEREUM","asset":"ETH","kind":"CHANGE","delta":"-0.75","balance":"1.25"}],"integrity":"OK"}""";

    @TempDir
    Path home;
    private String oldHome;
    private AppContext ctx;

    @BeforeEach
    void sandbox() throws Exception {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Files.createDirectories(home.resolve(".mvp-binance-panel"));
        panel.FxSupportAccess.start();
    }

    @AfterEach
    void restore() {
        if (ctx != null) {
            try { ctx.market.stop(); ctx.localService.stop(); ctx.research.close(); ctx.captureMonitor.close(); ctx.byx.close(); ctx.byxBenefits.close(); } catch (RuntimeException ignored) { }
        }
        System.setProperty("user.home", oldHome);
    }

    private static <T> T fx(java.util.concurrent.Callable<T> c) throws Exception {
        AtomicReference<T> out = new AtomicReference<>();
        AtomicReference<Exception> err = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                out.set(c.call());
            } catch (Exception e) {
                err.set(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        if (err.get() != null) {
            throw err.get();
        }
        return out.get();
    }

    private static void texts(Node n, List<String> out) {
        if (n instanceof Labeled l && l.getText() != null) {
            out.add(l.getText());
        }
        if (n instanceof Parent p) {
            for (Node c : p.getChildrenUnmodifiable()) {
                texts(c, out);
            }
        }
    }

    private static String allText(LedgerScreen s) throws Exception {
        return fx(() -> {
            List<String> t = new ArrayList<>();
            texts(((javafx.scene.control.ScrollPane) s.node()).getContent(), t);
            return String.join(" | ", t);
        });
    }

    private static String waitFor(LedgerScreen s, String needle) throws Exception {
        String t = "";
        for (int i = 0; i < 100; i++) {
            t = allText(s);
            if (t.contains(needle)) {
                return t;
            }
            Thread.sleep(50);
        }
        return t;
    }

    @Test
    void showsWhatTheServiceReadAndOnlyAsksForListOperations() throws Exception {
        FakeAuthority authority = new FakeAuthority(java.time.Clock.systemUTC());
        List<String> ops = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> lastFields = new java.util.concurrent.CopyOnWriteArrayList<>();
        authority.ledger = (op, fields) -> {
            ops.add(op);
            try {
                if (op.equals("ledger.watchAdd")) {
                    lastFields.clear();
                    lastFields.addAll(List.of(fields));
                    return new AuthorityGateway.Reply(false, "BAD_ADDRESS", null);
                }
                JsonNode r = JSON.readTree(op.equals("ledger.history") ? HISTORY : STATUS);
                return new AuthorityGateway.Reply(true, "OK", r);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        ctx = AppContext.create(null, new AppContext.Providers(authority, "FAKE AUTHORITY (test only)"));
        LedgerScreen screen = fx(() -> {
            LedgerScreen s = new LedgerScreen(ctx);
            new javafx.scene.Scene(new javafx.scene.layout.StackPane(s.node()), 1400, 900);
            s.onShow();
            return s;
        });
        String text = waitFor(screen, "Tesouraria");
        assertTrue(text.contains("Tesouraria"), text);
        assertTrue(text.contains("US$ 4,750.00"), text);
        assertTrue(text.contains("Journal verified"), text);
        assertTrue(text.contains("Arbitrum · node busy, retrying"), text);
        assertTrue(text.contains("BYX · no BYX node in this build"), text);
        assertTrue(text.contains("-0.75"), "the journal lists the change: " + text);
        assertTrue(text.contains("cannot move money"), text);
        assertFalse(text.toLowerCase().contains("withdraw") || text.toLowerCase().contains("send"), "no money-moving control: " + text);

        fx(() -> {
            ((javafx.scene.control.TextField) ((javafx.scene.control.ScrollPane) screen.node()).getContent().lookup("#ledger-name")).setText("Ana");
            ((javafx.scene.control.TextField) ((javafx.scene.control.ScrollPane) screen.node()).getContent().lookup("#ledger-address")).setText("0x123");
            ((Button) ((javafx.scene.control.ScrollPane) screen.node()).getContent().lookup("#ledger-group-team")).fire();
            return null;
        });
        fx(() -> {
            ((Button) ((javafx.scene.control.ScrollPane) screen.node()).getContent().lookup("#ledger-add")).fire();
            return null;
        });
        text = waitFor(screen, "not a valid address");
        assertTrue(text.contains("not a valid address"), text);
        assertEquals(List.of("label", "Ana", "group", "TEAM", "address", "0x123"), lastFields);
        for (String op : ops) {
            assertTrue(op.startsWith("ledger."), op);
        }
        fx(() -> {
            screen.dispose();
            return null;
        });
    }

    @Test
    void textsCoverEveryStateTheServiceSends() {
        for (String s : List.of("OK", "IDLE", "WAITING", "UNAVAILABLE", "RATE_LIMITED", "NETWORK_MISMATCH", "NETWORK", "HTTP_500")) {
            assertFalse(LedgerScreen.networkText(s).isBlank());
        }
        assertEquals("0x000000…0000a1", LedgerScreen.shortAddress("0x00000000000000000000000000000000000000a1"));
        assertTrue(LedgerScreen.errorText("LIMIT").contains("10 wallets"));
        assertTrue(panel.i18n.Presentation.catalogued("Watch a wallet"));
        assertTrue(panel.i18n.Presentation.catalogued("Only the public address. Never paste a recovery phrase or private key here."));
    }
}
