package panel.ui.trader;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import panel.app.AppContext;
import panel.design.ByxBadge;
import panel.i18n.Strings;
import panel.model.TraderSnapshot;
import panel.shell.avatar.AvatarMotion;
import panel.shell.avatar.MascotAvatar;
import panel.shell.avatar.MascotAvatar.PresenceState;
import panel.tradeview.DeskModel;
import panel.tradeview.Fx;
import panel.v2.Kit;

/**
 * The Bot page's presence panel: the SAME mascot in its calm BOT presentation plus the bot's real state. Everything shown is derived from
 * live application state; a missing value is shown as unavailable, never invented. Built once per Bot page and reused across rebuilds; its
 * only timer runs while the page is visible. Nothing here starts, stops or authorizes trading.
 */
public final class BotPresence {
    private static final double SIZE = 160;

    private final AppContext ctx;
    private final MascotAvatar mascot;
    private final HBox root = new HBox(28);
    private final VBox facts = new VBox(10);
    private final Timeline refresh = new Timeline(new KeyFrame(Duration.seconds(1), e -> update()));
    private PresenceState last;
    private String key = "";
    private boolean disposed;

    public BotPresence(AppContext ctx) {
        this.ctx = ctx;
        this.mascot = MascotAvatar.standalone(AvatarMotion.Variant.BOT, SIZE, ctx.motion);
        mascot.setOnActivate(() -> ctx.openAssistant.accept(mascot));
        StackPane stage = new StackPane(mascot.view());
        stage.setMinSize(SIZE + 24, SIZE + 24);
        stage.setPrefSize(SIZE + 24, SIZE + 24);
        stage.setMaxSize(SIZE + 24, SIZE + 24);
        stage.getStyleClass().add("byx-bot-stage");
        facts.setMinWidth(0);
        HBox.setHgrow(facts, Priority.ALWAYS);
        root.getChildren().addAll(stage, facts);
        root.setAlignment(Pos.CENTER_LEFT);
        root.setPadding(new Insets(18, 22, 18, 18));
        root.getStyleClass().addAll("byx-panel", "byx-bot-presence");
        root.setId("bot-presence");
        refresh.setCycleCount(Animation.INDEFINITE);
        update();
    }

    public Node node() {
        return root;
    }

    public MascotAvatar mascot() {
        return mascot;
    }

    public PresenceState state() {
        return last;
    }

    public void start() {
        if (!disposed) {
            refresh.play();
            update();
        }
    }

    public void stop() {
        refresh.stop();
    }

    public void dispose() {
        disposed = true;
        refresh.stop();
        mascot.dispose();
    }

    /** Re-reads the live state; rebuilds the labels only when something visible changed. */
    public void update() {
        if (disposed) {
            return;
        }
        TraderSnapshot t = ctx.trading.snapshot.get();
        DeskModel.Feed feed = DeskModel.feed(t, Instant.now());
        boolean task = ctx.jobs.jobs.stream().anyMatch(j -> j.state.get() == panel.model.JobState.RUNNING);
        PresenceState s = BotPresenceModel.state(feed, task);
        boolean admin = ctx.sessions.user().map(u -> u.user().admin()).orElse(false);
        String hyp = admin ? hypotheses() : null;
        String market = t.symbol == null || t.symbol.isBlank() ? null : t.symbol + (t.market == null ? "" : " · " + t.market);
        boolean execOff = !"ENABLED".equalsIgnoreCase(t.trading);
        boolean noStrategy = t.strategy == null || t.strategy.isBlank() || t.strategy.toUpperCase(Locale.ROOT).contains("NONE") || t.strategy.toUpperCase(Locale.ROOT).contains("NENHUMA");
        String k = s + "|" + market + "|" + hyp + "|" + execOff + "|" + noStrategy + "|" + Strings.language() + "|" + t.botState + "|" + t.strategy;
        if (BotPresenceModel.deservesAttention(last, s) && last != null) {
            mascot.attention(); // a real, relevant transition (never every market packet); rate-limited by the avatar
        }
        if (s != last) {
            mascot.setPresence(s);
        }
        last = s;
        if (k.equals(key)) {
            return;
        }
        key = k;
        Label name = Fx.label("Adaptive Trader", "byx-section-title");
        ByxBadge.Tone tone = switch (s) {
            case MONITORING -> ByxBadge.Tone.POSITIVE;
            case PROCESSING -> ByxBadge.Tone.INFO;
            case STALE, DISCONNECTED -> ByxBadge.Tone.WARNING;
            case ERROR -> ByxBadge.Tone.NEGATIVE;
            case IDLE -> ByxBadge.Tone.NEUTRAL;
        };
        String stateText = Strings.get(BotPresenceModel.stateKey(s));
        Label pill = ByxBadge.of((t.botState == null ? stateText : t.botState).toUpperCase(Locale.ROOT), ByxBadge.Tone.WARNING);
        Label live = ByxBadge.of(stateText.toUpperCase(Locale.ROOT), tone);
        HBox badges = new HBox(8, pill, live);
        badges.setAlignment(Pos.CENTER_LEFT);
        Label summary = Kit.muted(Strings.get(BotPresenceModel.summaryKey(s)));
        facts.getChildren().setAll(name, badges, summary,
                Kit.row(Strings.get("bot.presence.market"), market == null ? Strings.get("bot.presence.notAvailable") : market, true),
                Kit.row(Strings.get("bot.presence.hypotheses"), hyp == null ? Strings.get("bot.presence.notAvailable") : hyp, true),
                Kit.row(Strings.get("bot.presence.strategy"), noStrategy ? Strings.get("bot.presence.none") : t.strategy, false),
                Kit.row(Strings.get("bot.presence.execution"), execOff ? Strings.get("bot.presence.unavailable") : t.trading, false));
        mascot.setAccessibleName(Strings.get("bot.presence.open") + ". " + stateText);
    }

    /** Real hypothesis ids from the research snapshot (admin sessions only); null when none are known. */
    private String hypotheses() {
        List<panel.model.HypothesisInfo> hs = ctx.research.snapshot.get().hypotheses;
        if (hs == null || hs.isEmpty()) {
            return null;
        }
        return hs.stream().limit(6).map(panel.model.HypothesisInfo::id).reduce((a, b) -> a + " / " + b).orElse(null);
    }
}
