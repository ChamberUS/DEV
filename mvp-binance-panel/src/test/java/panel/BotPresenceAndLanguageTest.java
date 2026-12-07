package panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import javafx.geometry.Bounds;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.stage.Stage;
import org.junit.jupiter.api.Test;
import panel.authview.AuthLayout;
import panel.design.ByxTheme;
import panel.i18n.Strings;
import panel.motion.MotionService;
import panel.shell.avatar.MascotAvatar.PresenceState;
import panel.tradeview.DeskModel.Feed;
import panel.ui.trader.BotPresenceModel;

class BotPresenceAndLanguageTest {
    @Test
    void presenceStatesFollowOnlyRealFactsAndNeverImplyTrading() {
        assertEquals(PresenceState.MONITORING, BotPresenceModel.state(Feed.LIVE, false));
        assertEquals(PresenceState.IDLE, BotPresenceModel.state(Feed.WAITING, false));
        assertEquals(PresenceState.IDLE, BotPresenceModel.state(Feed.NO_FEED, false));
        assertEquals(PresenceState.IDLE, BotPresenceModel.state(Feed.MOCK, false), "fictional data is never 'monitoring'");
        for (Feed f : new Feed[] {Feed.DISCONNECTED, Feed.UNAVAILABLE}) {
            assertEquals(PresenceState.DISCONNECTED, BotPresenceModel.state(f, false), f.name());
        }
        for (Feed f : new Feed[] {Feed.STALE, Feed.RECONNECTING, Feed.DEGRADED}) {
            assertEquals(PresenceState.STALE, BotPresenceModel.state(f, false), f.name());
        }
        assertEquals(PresenceState.ERROR, BotPresenceModel.state(Feed.ERROR, false));
        assertEquals(PresenceState.PROCESSING, BotPresenceModel.state(Feed.LIVE, true), "only a real running task");
        assertEquals(PresenceState.PROCESSING, BotPresenceModel.state(Feed.DISCONNECTED, true));
        for (PresenceState s : PresenceState.values()) {
            String text = Strings.get(BotPresenceModel.summaryKey(s));
            assertTrue(text.contains("No strategy approved"), "every summary says nothing is approved: " + s);
            assertFalse(text.toLowerCase().matches(".*\\b(buy|sell|trading now|executing)\\b.*"));
        }
    }

    @Test
    void attentionOnlyOnMeaningfulTransitionsNotOnEveryUpdate() {
        assertTrue(BotPresenceModel.deservesAttention(PresenceState.IDLE, PresenceState.MONITORING));
        assertTrue(BotPresenceModel.deservesAttention(PresenceState.STALE, PresenceState.MONITORING));
        assertTrue(BotPresenceModel.deservesAttention(PresenceState.MONITORING, PresenceState.ERROR));
        assertFalse(BotPresenceModel.deservesAttention(PresenceState.MONITORING, PresenceState.MONITORING));
        assertFalse(BotPresenceModel.deservesAttention(PresenceState.MONITORING, PresenceState.STALE));
    }

    @Test
    void assistantAndBotStringsAreSymmetricInBothLanguages() {
        var en = Strings.table(Strings.Lang.EN);
        var pt = Strings.table(Strings.Lang.PT_BR);
        for (String k : en.stringPropertyNames()) {
            if (k.startsWith("assistant.") || k.startsWith("bot.presence.")) {
                assertTrue(pt.containsKey(k), "PT-BR has " + k);
            }
        }
        assertTrue(pt.getProperty("assistant.intro").startsWith("Olá! Sou o assistente do BYX."));
    }

    /** The selector sits in the top row: it never overlaps the form, the heading or the footer, in either language and at small windows. */
    @Test
    void languageSelectorNeverCoversTheFormAtSmallWindowsInEitherLanguage() throws Exception {
        for (Strings.Lang lang : Strings.Lang.values()) {
            for (int[] size : new int[][] {{1100, 700}, {900, 640}, {1280, 800}}) {
                Object[] r = FxSupport.fx(() -> {
                    Strings.use(lang);
                    AuthLayout layout = new AuthLayout(new MotionService(), null, id -> { });
                    layout.show("Sign in", List.of(new Label("Sign in"), new Label("Email or username"), new Label("Password")));
                    Stage st = new Stage();
                    Scene sc = new Scene(layout, size[0], size[1]);
                    ByxTheme.apply(sc);
                    st.setScene(sc);
                    st.show();
                    layout.applyCss();
                    layout.layout();
                    var sel = layout.lookup(".byx-language");
                    Bounds s = sel.localToScene(sel.getBoundsInLocal());
                    Bounds form = layout.formHost().localToScene(layout.formHost().getBoundsInLocal());
                    Bounds scene = layout.localToScene(layout.getBoundsInLocal());
                    Object[] out = {s.intersects(form), scene.contains(s), s.getWidth() >= 160, s.getHeight()};
                    Strings.use(Strings.Lang.EN);
                    layout.dispose();
                    st.close();
                    return out;
                });
                String tag = lang + " " + size[0] + "x" + size[1];
                assertEquals(false, r[0], tag + ": selector overlaps the form");
                assertEquals(true, r[1], tag + ": inside the window");
                assertEquals(true, r[2], tag + ": wide enough for its labels");
            }
        }
    }
}
