package panel.tradeview;

import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import panel.design.ByxBadge;
import panel.design.ByxFonts;
import panel.model.TraderSnapshot;
import panel.motion.MotionService;
import panel.motion.MotionTokens;
import panel.util.Fmt;

/**
 * Adaptive Trader no Desk. STRIP (COMPACT): faixa com "Research · Live OFF". ROWS (STANDARD, flex no fim da coluna, e
 * aba Bot do COMPACT) e FULL (EXPANDED, painel próprio no topo da coluna de contexto): as quatro linhas da referência
 * (Mode, Live trading, Strategy, Signal) com o selo de estado. Só mostra os estados que o app declara (MONITORING,
 * IDLE, UNAVAILABLE, ERROR) e o live trading aparece sempre como texto, nunca como controle.
 */
final class BotPanel extends VBox {
    enum Variant { STRIP, ROWS, FULL }

    private final MotionService motion;
    private final Variant variant;
    private final Label state = ByxBadge.of("MONITORING", ByxBadge.Tone.WARNING);
    private final Circle dot = new Circle(4);
    private final Label stripText = Fx.label("Research · Live OFF", "byx-desk-secondary");
    private final KvRow mode = new KvRow("Mode");
    private final KvRow live = new KvRow("Live trading");
    private final KvRow strategy = new KvRow("Strategy");
    private final KvRow signal = new KvRow("Signal");
    // bot vivo (status do serviço local): substitui as quatro linhas de referência quando existe
    private final Label name;
    private final VBox liveBox = new VBox();
    private final Label liveMode = Fx.label("", "byx-desk-row-value", "mono");
    private final Label liveStrategy = Fx.label(panel.ui.trader.BotTexts.PILOT_STRATEGY, "byx-desk-row-value");
    private final Label liveNow = wrapped();
    private final Label liveNext = wrapped();
    private final Label liveResult = Fx.label("", "byx-desk-row-value", "mono");
    private final Label livePosition = Fx.label("", "byx-desk-row-value", "mono");
    private final HBox positionRow;
    private panel.model.BotLive liveBot;

    BotPanel(MotionService motion, Variant variant, boolean inline) {
        this.motion = motion;
        this.variant = variant;
        getStyleClass().add("byx-desk-bot");
        setId(variant == Variant.STRIP ? "desk-bot-strip" : "desk-bot");
        Label k = ByxFonts.upper(Fx.label("Bot", "byx-label"));
        name = Fx.label("Adaptive Trader", variant == Variant.STRIP ? "byx-desk-bot-name" : "byx-section-title-sm");
        positionRow = pair("Position", livePosition);
        liveBox.getChildren().addAll(pair("Mode", liveMode), pair("Strategy", liveStrategy), stack("Now", liveNow), stack("Next", liveNext),
                pair("Result", liveResult), positionRow);
        liveBox.setId("desk-bot-live");
        Fx.shown(liveBox, false);
        VBox id = new VBox(k, name);
        dot.getStyleClass().add("byx-desk-bot-dot");
        state.setGraphic(dot);
        state.setGraphicTextGap(6);
        if (variant == Variant.STRIP) {
            getStyleClass().add("strip");
            HBox row = new HBox(id, Fx.spacer(), stripText);
            row.setAlignment(Pos.CENTER_LEFT);
            getChildren().add(row);
            return;
        }
        HBox head = new HBox(id, Fx.spacer(), state);
        head.setAlignment(Pos.CENTER_LEFT);
        head.getStyleClass().add("byx-desk-bot-head");
        getChildren().addAll(head, mode, live, strategy, signal, liveBox);
        setInline(inline);
    }

    private static Label wrapped() {
        Label l = Fx.label("", "byx-desk-row-value");
        l.setWrapText(true);
        l.setMinHeight(Region.USE_PREF_SIZE);
        return l;
    }

    /** Linha curta: rótulo à esquerda, valor à direita (sem quebra). */
    private static HBox pair(String key, Label value) {
        Label k = Fx.label(key, "byx-desk-row-key");
        k.setMinWidth(Region.USE_PREF_SIZE);
        value.setMinWidth(Region.USE_PREF_SIZE);
        HBox row = new HBox(12, k, Fx.spacer(), value);
        row.getStyleClass().add("byx-desk-row");
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    /** Frase: rótulo em cima, frase inteira embaixo (quebra em vez de cortar). */
    private static VBox stack(String key, Label value) {
        VBox box = new VBox(2, Fx.label(key, "byx-desk-row-key"), value);
        box.getStyleClass().add("byx-desk-row");
        return box;
    }

    /** Status do bot vindo do serviço (null: volta às linhas de referência do snapshot). */
    void applyBot(panel.model.BotLive b) {
        liveBot = b;
        boolean on = b != null;
        if (variant == Variant.STRIP) {
            Fx.text(name, on ? b.name() : "Adaptive Trader");
            if (on) {
                Fx.text(stripText, b.mode() + " · " + panel.ui.trader.BotTexts.thought(b));
            }
            return;
        }
        Fx.text(name, on ? b.name() : "Adaptive Trader");
        for (KvRow r : new KvRow[] {mode, live, strategy, signal}) {
            Fx.shown(r, !on);
        }
        Fx.shown(liveBox, on);
        if (!on) {
            return;
        }
        Fx.text(state, panel.ui.trader.BotTexts.state(b));
        String tone = panel.ui.trader.BotTexts.stateTone(b);
        Fx.tone(state, tone.equals("ok") ? "tone-pos" : tone.equals("warn") ? "tone-wrn" : "tone-inf", "tone-wrn", "tone-inf", "tone-neg", "tone-pos");
        boolean running = b.running();
        Fx.cls(dot, "on", running);
        motion.reference.setBreathing(dot, running, MotionTokens.LIVE, MotionTokens.CSS_EASE_IN_OUT);
        Fx.visible(dot, running);
        Fx.text(liveMode, b.mode());
        Fx.text(liveStrategy, panel.ui.trader.BotTexts.strategy(b));
        Fx.text(liveNow, panel.ui.trader.BotTexts.thought(b));
        Fx.text(liveNext, panel.ui.trader.BotTexts.next(b));
        Fx.text(liveResult, panel.ui.trader.BotTexts.usdSigned(b.pnl()) + "  " + panel.ui.trader.BotTexts.pct(b.pnlPct()));
        Fx.tone(liveResult, !Double.isFinite(b.pnl()) || b.pnl() == 0 ? null : b.pnl() > 0 ? "pos" : "neg", "pos", "neg");
        panel.model.BotLive.Position p = b.position();
        Fx.shown(positionRow, p != null);
        if (p != null) {
            Fx.text(livePosition, p.side() + " " + panel.ui.trader.BotTexts.price(p.entry()));
        }
    }

    void setInline(boolean inline) {
        if (variant != Variant.STRIP) {
            Fx.cls(this, "byx-panel", !inline);
            Fx.cls(this, "byx-desk-inline", inline);
        }
    }

    Variant variant() {
        return variant;
    }

    Label stateBadge() {
        return state;
    }

    Label stripText() {
        return stripText;
    }

    Circle dot() {
        return dot;
    }

    int rowCount() {
        return (int) getChildren().stream().filter(n -> n instanceof KvRow).count();
    }

    KvRow modeRow() {
        return mode;
    }

    KvRow liveRow() {
        return live;
    }

    void apply(TraderSnapshot t) {
        if (liveBot != null) {
            return; // o bot vivo manda nestes campos
        }
        DeskModel.Bot bot = DeskModel.bot(t);
        if (variant == Variant.STRIP) {
            Fx.text(stripText, DeskModel.botStrip(t));
            return;
        }
        Fx.text(state, bot.label);
        Fx.tone(state, switch (bot) {
            case MONITORING -> "tone-wrn";
            case IDLE -> "tone-inf";
            case ERROR -> "tone-neg";
            case UNAVAILABLE -> null;
        }, "tone-wrn", "tone-inf", "tone-neg");
        Fx.cls(dot, "on", bot == DeskModel.Bot.MONITORING);
        // a marca de vida respira só em FULL e só enquanto o bot monitora; o texto do estado sempre acompanha
        motion.reference.setBreathing(dot, bot == DeskModel.Bot.MONITORING, MotionTokens.LIVE, MotionTokens.CSS_EASE_IN_OUT);
        Fx.visible(dot, bot == DeskModel.Bot.MONITORING);
        mode.set(DeskModel.botMode(t), false, null);
        live.set(DeskModel.liveTrading(t), false, null);
        strategy.set(Fmt.text(t.strategy), false, null);
        boolean noSignal = t.signal == null || t.signal.isBlank();
        signal.set(Fmt.text(t.signal), noSignal, null);
    }
}
