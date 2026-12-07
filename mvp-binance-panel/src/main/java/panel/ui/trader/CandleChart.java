package panel.ui.trader;

import java.util.ArrayList;
import java.util.List;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.TextAlignment;
import panel.model.TraderSnapshot.Candle;

/**
 * Gráfico de candles em Canvas, só com dados recebidos (velas de 1 min do feed público; 5m/15m são montadas a partir delas).
 * Ao vivo: a última vela segue o último preço negociado, com linha de preço, etiqueta no eixo e contagem até o fechamento.
 * Zoom (roda/pinça/botões), arrastar para ver o passado, duplo clique volta ao vivo. Eixo de horário, volume e crosshair com
 * etiquetas. A sobreposição do bot (entradas, saídas, entrada/stop/alvo da posição) é só desenho.
 */
public class CandleChart extends Pane {
    private static final Font AXIS_FONT = Font.font("JetBrains Mono Medium", 11);
    private static final Font TAG_FONT = Font.font("JetBrains Mono Medium", 11);
    private static final double PAD_R = 76;
    private static final double PAD_B = 22;
    private static final double PAD_T = 26;
    private static final int MIN_VISIBLE = 12;
    private static final int DEFAULT_VISIBLE = 90;
    private static final java.time.format.DateTimeFormatter HM = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            .withZone(java.time.ZoneId.systemDefault());
    private static final java.time.format.DateTimeFormatter DHM = java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm")
            .withZone(java.time.ZoneId.systemDefault());

    private final Canvas canvas = new Canvas();
    private List<Candle> candles;
    private List<Candle> bars = List.of();
    private int interval = 1;
    private double livePrice = Double.NaN;

    /** Marcas do bot: entradas (triângulo) e saídas (anel) no candle em que aconteceram. */
    public record Mark(long timeMs, double price, boolean buy, boolean exit) {
    }

    private List<Mark> marks = List.of();
    private double entry = Double.NaN, stop = Double.NaN, target = Double.NaN;
    private String entryTag = "";
    // janela: quantas velas cabem e quantas velas o fim da janela está antes da última (0 = ao vivo)
    private double visible = DEFAULT_VISIBLE;
    private double back = 0;
    private double pointerX = Double.NaN, pointerY = Double.NaN;
    private double dragX = Double.NaN, dragBack;
    private final javafx.scene.control.Tooltip candleTooltip = new javafx.scene.control.Tooltip();
    private final List<String> timeLabels = new ArrayList<>();
    private String legend = "";
    private Runnable onViewChanged = () -> { };
    private final java.util.function.LongSupplier clock;
    private final Timeline second = new Timeline(new KeyFrame(javafx.util.Duration.seconds(1), e -> requestLayout()));
    private final javafx.scene.layout.Region grid = ink("chart-grid-ink");
    private final javafx.scene.layout.Region text = ink("chart-text-ink");
    private final javafx.scene.layout.Region up = ink("chart-up-ink");
    private final javafx.scene.layout.Region down = ink("chart-down-ink");

    private static javafx.scene.layout.Region ink(String style) {
        var region = new javafx.scene.layout.Region(); region.getStyleClass().add(style); region.setManaged(false); region.setVisible(false);
        return region;
    }
    private static javafx.scene.paint.Paint paint(javafx.scene.layout.Region ink) {
        return ink.getBackground() == null ? Color.TRANSPARENT : ink.getBackground().getFills().getFirst().getFill();
    }

    public CandleChart(List<Candle> candles) {
        this(candles, System::currentTimeMillis);
    }

    public CandleChart(List<Candle> candles, java.util.function.LongSupplier clock) {
        this.candles = candles;
        this.clock = clock;
        rebuild();
        clampView();
        panel.design.ByxTheme.observe(this, this::requestLayout);
        javafx.beans.value.ChangeListener<panel.i18n.Strings.Lang> locale = (o,a,b) -> { updateTooltip(); requestLayout(); };
        getProperties().put("byx.i18n.localeDelegate", locale);
        javafx.beans.value.WeakChangeListener<panel.i18n.Strings.Lang> weakLocale = new javafx.beans.value.WeakChangeListener<>(locale);
        second.setCycleCount(Animation.INDEFINITE);
        sceneProperty().addListener((o,a,b) -> {
            if (a != null) panel.i18n.Strings.languageProperty().removeListener(weakLocale);
            if (b != null) { requestLayout(); panel.i18n.Strings.languageProperty().addListener(weakLocale); }
            syncClock();
        });
        visibleProperty().addListener((o, a, b) -> syncClock());
        setOnMouseMoved(e -> {
            pointerX = e.getX(); pointerY = e.getY();
            updateTooltip(); requestLayout();
        });
        setOnMouseExited(e -> { pointerX = Double.NaN; pointerY = Double.NaN; updateTooltip(); requestLayout(); });
        setOnMousePressed(e -> { dragX = e.getX(); dragBack = back; });
        setOnMouseDragged(e -> {
            if (Double.isFinite(dragX)) {
                pan(dragBack + (e.getX() - dragX) / step(), true);
                pointerX = e.getX(); pointerY = e.getY();
            }
        });
        setOnMouseReleased(e -> dragX = Double.NaN);
        setOnMouseClicked(e -> { if (e.getClickCount() == 2) resetView(); });
        setOnScroll(e -> {
            if (Math.abs(e.getDeltaX()) > Math.abs(e.getDeltaY())) {
                pan(back + e.getDeltaX() / step(), true);
            } else if (e.getDeltaY() != 0) {
                zoomAt(e.getDeltaY() > 0 ? 1 / 1.15 : 1.15, e.getX());
            }
            e.consume();
        });
        setOnZoom(e -> { zoomAt(1 / e.getZoomFactor(), e.getX()); e.consume(); });
        setCursor(javafx.scene.Cursor.CROSSHAIR);
        canvas.setManaged(false);
        setMinHeight(0);
        setPrefHeight(340);
        getChildren().addAll(canvas, grid, text, up, down);
        setAccessibleRole(javafx.scene.AccessibleRole.IMAGE_VIEW);
    }

    private void syncClock() {
        boolean want = getScene() != null && isVisible();
        if (want && second.getStatus() != Animation.Status.RUNNING) {
            second.play();
        } else if (!want) {
            second.stop();
        }
    }

    // ------------------------------------------------------------------ dados

    /** Redesenha no lugar com os novos candles (o V2 não recria o gráfico a cada atualização). */
    public void setCandles(List<Candle> next) {
        if (!java.util.Objects.equals(candles, next)) {
            int before = bars.size();
            candles = next;
            rebuild();
            if (back > 0 && bars.size() > before) {
                back += bars.size() - before; // olhando o passado: a janela não anda sozinha
            }
            clampView();
            updateTooltip();
            requestLayout();
        }
    }

    /** Último preço negociado: a vela em andamento acompanha cada negociação (NaN = só a vela do feed). */
    public void setLivePrice(double price) {
        if (Double.compare(price, livePrice) != 0) {
            livePrice = price;
            requestLayout();
        }
    }

    /** 1, 5 ou 15 minutos (montados a partir das velas de 1 min). */
    public void setInterval(int minutes) {
        if (minutes != interval && (minutes == 1 || minutes == 5 || minutes == 15)) {
            interval = minutes;
            rebuild();
            back = 0;
            visible = Math.min(DEFAULT_VISIBLE, Math.max(MIN_VISIBLE, bars.size() + 4));
            clampView();
            updateTooltip();
            requestLayout();
            onViewChanged.run();
        }
    }

    public int interval() {
        return interval;
    }

    private void rebuild() {
        if (interval == 1 || candles.isEmpty() || candles.getFirst().openTimeMs() <= 0) {
            bars = candles;
            return;
        }
        long span = interval * 60_000L;
        List<Candle> out = new ArrayList<>();
        long open = Long.MIN_VALUE;
        double o = 0, h = 0, l = 0, c = 0, v = 0;
        for (Candle k : candles) {
            long start = Math.floorDiv(k.openTimeMs(), span) * span;
            if (start != open) {
                if (open != Long.MIN_VALUE) {
                    out.add(new Candle(o, h, l, c, open, v));
                }
                open = start;
                o = k.open(); h = k.high(); l = k.low(); v = 0;
            }
            h = Math.max(h, k.high());
            l = Math.min(l, k.low());
            c = k.close();
            v += k.volume();
        }
        out.add(new Candle(o, h, l, c, open, v));
        bars = List.copyOf(out);
    }

    /** Sobreposição do bot (marcas e níveis da posição aberta; NaN = sem nível). Só desenho: nenhum dado sai daqui. */
    public void setBotOverlay(List<Mark> next, double entry, double stop, double target) {
        setBotOverlay(next, entry, stop, target, "");
    }

    /** entryTag: texto da etiqueta da linha de entrada (ex.: "SHORT 1.5 · +$12.30"). */
    public void setBotOverlay(List<Mark> next, double entry, double stop, double target, String entryTag) {
        List<Mark> m = next == null ? List.of() : List.copyOf(next);
        String tag = entryTag == null ? "" : entryTag;
        if (!m.equals(marks) || !same(entry, this.entry) || !same(stop, this.stop) || !same(target, this.target) || !tag.equals(this.entryTag)) {
            marks = m;
            this.entry = entry;
            this.stop = stop;
            this.target = target;
            this.entryTag = tag;
            requestLayout();
        }
    }

    private static boolean same(double a, double b) {
        return Double.compare(a, b) == 0;
    }

    public List<Mark> marks() {
        return marks;
    }

    // ------------------------------------------------------------------ janela (zoom e arraste)

    public void setOnViewChanged(Runnable r) {
        onViewChanged = r == null ? () -> { } : r;
    }

    public void zoomIn() {
        zoomAt(1 / 1.4, plotWidth());
    }

    public void zoomOut() {
        zoomAt(1.4, plotWidth());
    }

    /** Volta ao vivo: a última vela à direita, zoom padrão. */
    public void resetView() {
        visible = DEFAULT_VISIBLE;
        back = 0;
        clampView();
        requestLayout();
        onViewChanged.run();
    }

    /** true quando a última vela está à vista (a janela segue o mercado). */
    public boolean following() {
        return back <= 0.5;
    }

    public int visibleBars() {
        return (int) Math.round(Math.min(visible, bars.size()));
    }

    private void zoomAt(double factor, double x) {
        double w = plotWidth();
        double before = visible;
        visible = Math.max(MIN_VISIBLE, Math.min(maxVisible(), visible * factor));
        if (w > 0 && before != visible) {
            // a vela sob o ponteiro fica no lugar
            double fromRight = (w - Math.max(0, Math.min(w, x))) / w;
            back = back + fromRight * (before - visible);
        }
        clampView();
        requestLayout();
        onViewChanged.run();
    }

    private void pan(double nextBack, boolean notify) {
        back = nextBack;
        clampView();
        requestLayout();
        if (notify) {
            onViewChanged.run();
        }
    }

    private double maxVisible() {
        return Math.max(MIN_VISIBLE, bars.size() + 8);
    }

    private void clampView() {
        visible = Math.max(MIN_VISIBLE, Math.min(maxVisible(), visible));
        back = Math.max(-visible * 0.4, Math.min(Math.max(0, bars.size() - MIN_VISIBLE), back));
    }

    private double plotWidth() {
        return Math.max(0, getWidth() - PAD_R);
    }

    private double step() {
        double w = plotWidth();
        return w <= 0 ? 1 : w / visible;
    }

    /** Posição x do centro da vela i (índice em bars). Ao vivo sobra um respiro de ~3 velas à direita. */
    private double xOf(int i, double step) {
        double right = bars.size() - 1 + 3 - back; // índice que fica na borda direita
        return plotWidth() - (right - i) * step - step / 2;
    }

    private int indexAt(double x, double step) {
        double right = bars.size() - 1 + 3 - back;
        return (int) Math.round(right - (plotWidth() - x - step / 2) / step);
    }

    // ------------------------------------------------------------------ desenho

    @Override
    protected void layoutChildren() {
        canvas.setWidth(getWidth());
        canvas.setHeight(getHeight());
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.clearRect(0, 0, getWidth(), getHeight());
        timeLabels.clear();
        if (bars.isEmpty()) {
            return;
        }
        double w = plotWidth(), h = getHeight() - PAD_B - PAD_T;
        if (h <= 20 || w <= 20) return;
        double step = step();
        List<Candle> shown = shownBars();
        int first = Math.max(0, indexAt(0, step));
        int last = Math.min(bars.size() - 1, indexAt(w, step));
        if (first > last) {
            first = Math.max(0, Math.min(bars.size() - 1, last));
        }
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY, vmax = 0;
        for (int i = first; i <= last; i++) {
            Candle c = shown.get(i);
            hi = Math.max(hi, c.high());
            lo = Math.min(lo, c.low());
            vmax = Math.max(vmax, c.volume());
        }
        if (hi == lo) { double scalePad = Math.max(.01, Math.abs(hi) * .001); hi += scalePad; lo -= scalePad; }
        // níveis da posição entram na escala se não esmagarem os candles; fora disso ficam presos na borda
        double span = hi - lo;
        for (double level : new double[] {entry, stop, target}) {
            if (Double.isFinite(level) && level > lo - span / 2 && level < hi + span / 2) {
                hi = Math.max(hi, level);
                lo = Math.min(lo, level);
            }
        }
        double pad = (hi - lo) * 0.06;
        hi += pad;
        lo -= pad;
        final double top = PAD_T;
        javafx.scene.paint.Paint gridInk = paint(grid), textInk = paint(text), upInk = paint(up), downInk = paint(down);
        g.setLineWidth(1);
        g.setFont(AXIS_FONT);
        // grade e eixo de preço (passos "redondos")
        double tick = niceStep((hi - lo) / 5);
        g.setStroke(gridInk);
        g.setFill(textInk);
        g.setTextAlign(TextAlignment.LEFT);
        for (double v = Math.ceil(lo / tick) * tick; v <= hi; v += tick) {
            double y = y(v, hi, lo, h, top);
            g.strokeLine(0, snap(y), w, snap(y));
            g.fillText(axis(v, tick), w + 8, y + 4);
        }
        // eixo de horário: um rótulo a cada N velas, em horários redondos
        int every = labelEvery(step);
        long barMs = interval * 60_000L;
        boolean timed = bars.getFirst().openTimeMs() > 0;
        double axisY = top + h + 15;
        g.setTextAlign(TextAlignment.CENTER);
        if (timed) {
            for (int i = first; i <= last; i++) {
                long t = bars.get(i).openTimeMs();
                if ((t / barMs) % every != 0) {
                    continue;
                }
                double x = xOf(i, step);
                g.setStroke(gridInk);
                g.strokeLine(snap(x), top, snap(x), top + h);
                String label = HM.format(java.time.Instant.ofEpochMilli(t));
                timeLabels.add(label);
                if (x > 20 && x < w - 20) {
                    g.setFill(textInk);
                    g.fillText(label, x, axisY);
                }
            }
        }
        g.setTextAlign(TextAlignment.LEFT);
        // volume (faixa de baixo, 18% da altura)
        double volH = h * 0.18;
        if (vmax > 0) {
            g.setGlobalAlpha(0.28);
            for (int i = first; i <= last; i++) {
                Candle c = shown.get(i);
                double vh = volH * c.volume() / vmax;
                g.setFill(c.close() >= c.open() ? upInk : downInk);
                double x = xOf(i, step);
                g.fillRect(x - step * 0.35, top + h - vh, Math.max(1, step * 0.7), vh);
            }
            g.setGlobalAlpha(1);
        }
        // velas
        for (int i = first; i <= last; i++) {
            Candle c = shown.get(i);
            javafx.scene.paint.Paint col = c.close() >= c.open() ? upInk : downInk;
            g.setStroke(col);
            g.setFill(col);
            double x = xOf(i, step);
            g.strokeLine(snap(x), y(c.high(), hi, lo, h, top), snap(x), y(c.low(), hi, lo, h, top));
            double bodyTop = y(Math.max(c.open(), c.close()), hi, lo, h, top);
            double bw = Math.max(1, step * 0.66);
            g.fillRect(x - bw / 2, bodyTop, bw, Math.max(1, y(Math.min(c.open(), c.close()), hi, lo, h, top) - bodyTop));
        }
        drawBot(g, shown, hi, lo, h, top, w, step);
        drawLive(g, shown, hi, lo, h, top, w);
        drawLegend(g, shown, step, textInk, upInk, downInk);
        // crosshair com etiquetas de preço e horário
        if (Double.isFinite(pointerX) && pointerX >= 0 && pointerX <= w && pointerY >= top && pointerY <= top + h) {
            g.setStroke(panel.design.ByxTheme.color(panel.design.ThemeToken.CHART_CROSSHAIR));
            g.setLineDashes(3, 3);
            g.strokeLine(pointerX, top, pointerX, top + h);
            g.strokeLine(0, pointerY, w, pointerY);
            g.setLineDashes();
            double price = hi - (pointerY - top) / h * (hi - lo);
            tag(g, w, pointerY, axis(price, tick / 10), Color.web("#3a4458"), Color.WHITE);
            int i = indexAt(pointerX, step);
            if (timed && i >= 0 && i < bars.size()) {
                String t = DHM.format(java.time.Instant.ofEpochMilli(bars.get(i).openTimeMs()));
                g.setFont(TAG_FONT);
                double tw = textWidth(t) + 12;
                double tx = Math.max(0, Math.min(w - tw, xOf(i, step) - tw / 2));
                g.setFill(Color.web("#3a4458"));
                g.fillRoundRect(tx, top + h + 3, tw, 17, 4, 4);
                g.setFill(Color.WHITE);
                g.fillText(t, tx + 6, top + h + 15);
            }
        }
    }

    /** As barras com a vela em andamento seguindo o último preço negociado. */
    private List<Candle> shownBars() {
        if (!Double.isFinite(livePrice) || bars.isEmpty()) {
            return bars;
        }
        Candle t = bars.getLast();
        // só segue o preço se for plausível (dentro de 2% do fechamento do feed): nunca inventa uma vela
        if (Math.abs(livePrice - t.close()) > Math.abs(t.close()) * 0.02) {
            return bars;
        }
        List<Candle> out = new ArrayList<>(bars);
        out.set(out.size() - 1, new Candle(t.open(), Math.max(t.high(), livePrice), Math.min(t.low(), livePrice), livePrice, t.openTimeMs(), t.volume()));
        return out;
    }

    private void drawLive(GraphicsContext g, List<Candle> shown, double hi, double lo, double h, double top, double w) {
        Candle t = shown.getLast();
        double price = t.close();
        double y = Math.max(top, Math.min(top + h, y(price, hi, lo, h, top)));
        boolean upBar = t.close() >= t.open();
        javafx.scene.paint.Paint ink = upBar ? paint(up) : paint(down);
        g.setStroke(ink);
        g.setLineDashes(2, 3);
        g.strokeLine(0, snap(y), w, snap(y));
        g.setLineDashes();
        String countdown = "";
        if (t.openTimeMs() > 0) {
            long left = t.openTimeMs() + interval * 60_000L - clock.getAsLong();
            if (left >= 0 && left <= interval * 60_000L) {
                long s = left / 1000;
                countdown = s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%02d:%02d", s / 60, s % 60);
            }
        }
        Color fill = ink instanceof Color c ? c : Color.web("#2ebd85");
        g.setFont(TAG_FONT);
        double tw = PAD_R - 4;
        double boxH = countdown.isEmpty() ? 18 : 32;
        double by = Math.max(top - 9, Math.min(top + h - boxH + 9, y - 9));
        g.setFill(fill);
        g.fillRoundRect(w + 2, by, tw, boxH, 4, 4);
        g.setFill(Color.WHITE);
        g.fillText(String.format(panel.i18n.Strings.locale(), "%,.2f", price), w + 7, by + 13);
        if (!countdown.isEmpty()) {
            g.setGlobalAlpha(0.85);
            g.fillText(countdown, w + 7, by + 27);
            g.setGlobalAlpha(1);
        }
    }

    private void drawLegend(GraphicsContext g, List<Candle> shown, double step, javafx.scene.paint.Paint textInk, javafx.scene.paint.Paint upInk,
            javafx.scene.paint.Paint downInk) {
        int i = Double.isFinite(pointerX) ? indexAt(pointerX, step) : shown.size() - 1;
        if (i < 0 || i >= shown.size()) {
            i = shown.size() - 1;
        }
        Candle c = shown.get(i);
        String[] codes = {"O", "H", "L", "C"};
        double[] values = {c.open(), c.high(), c.low(), c.close()};
        g.setFont(AXIS_FONT);
        double x = 10;
        double y = 16;
        javafx.scene.paint.Paint tone = c.close() >= c.open() ? upInk : downInk;
        StringBuilder all = new StringBuilder();
        for (int k = 0; k < 4; k++) {
            g.setFill(textInk);
            g.fillText(codes[k], x, y);
            x += textWidth(codes[k]) + 4;
            String v = String.format(panel.i18n.Strings.locale(), "%,.2f", values[k]);
            g.setFill(tone);
            g.fillText(v, x, y);
            x += textWidth(v) + 12;
            all.append(codes[k]).append(' ').append(v).append("  ");
        }
        if (c.open() > 0) {
            String chg = String.format(panel.i18n.Strings.locale(), "%+.2f%%", (c.close() - c.open()) / c.open() * 100);
            g.setFill(tone);
            g.fillText(chg, x, y);
            x += textWidth(chg) + 12;
        }
        if (c.volume() > 0) {
            String vol = "V " + compact(c.volume());
            g.setFill(textInk);
            g.fillText(vol, x, y);
        }
        legend = all.toString().trim();
    }

    private void drawBot(GraphicsContext g, List<Candle> shown, double hi, double lo, double h, double top, double w, double step) {
        javafx.scene.paint.Paint upInk = paint(up), downInk = paint(down), textInk = paint(text);
        String[] names = {entryTag.isBlank() ? "Entry" : entryTag, "Stop", "Target"};
        double[] levels = {entry, stop, target};
        javafx.scene.paint.Paint[] inks = {textInk, downInk, upInk};
        g.setLineWidth(1);
        g.setFont(TAG_FONT);
        for (int i = 0; i < levels.length; i++) {
            if (!Double.isFinite(levels[i])) {
                continue;
            }
            double y = Math.max(top, Math.min(top + h, y(levels[i], hi, lo, h, top)));
            g.setStroke(inks[i]);
            g.setLineDashes(6, 4);
            g.strokeLine(0, snap(y), w, snap(y));
            g.setLineDashes();
            // etiqueta encostada no eixo (como nas corretoras): nome à esquerda do eixo, preço no eixo
            String label = i == 0 ? names[0] : panel.i18n.Presentation.text(names[i]);
            double lw = textWidth(label) + 12;
            double lx = w - lw - 4;
            Color c = inks[i] instanceof Color k ? k : Color.GRAY;
            g.setFill(Color.color(c.getRed(), c.getGreen(), c.getBlue(), 0.18));
            g.fillRoundRect(lx, y - 9, lw, 18, 4, 4);
            g.setStroke(c);
            g.strokeRoundRect(lx, y - 9, lw, 18, 4, 4);
            g.setFill(c);
            g.fillText(label, lx + 6, y + 4);
            tag(g, w, y, String.format(panel.i18n.Strings.locale(), "%,.2f", levels[i]), c, Color.WHITE);
        }
        if (marks.isEmpty() || bars.getFirst().openTimeMs() <= 0) {
            return;
        }
        long first = bars.getFirst().openTimeMs();
        long bar = interval * 60_000L;
        for (Mark m : marks) {
            int i = (int) Math.floorDiv(m.timeMs() - first, bar);
            if (i < 0 || i >= shown.size() || !Double.isFinite(m.price())) {
                continue;
            }
            double x = xOf(i, step);
            if (x < 0 || x > w) {
                continue;
            }
            double y = y(Math.max(lo, Math.min(hi, m.price())), hi, lo, h, top);
            double s = Math.max(5, Math.min(9, step * .6));
            g.setFill(m.buy() ? upInk : downInk);
            g.setStroke(m.buy() ? upInk : downInk);
            if (m.exit()) {
                g.setLineWidth(2);
                g.strokeOval(x - s, y - s, s * 2, s * 2);
                g.setLineWidth(1);
            } else if (m.buy()) {
                g.fillPolygon(new double[] {x, x - s, x + s}, new double[] {y + 3, y + 3 + s * 1.6, y + 3 + s * 1.6}, 3);
            } else {
                g.fillPolygon(new double[] {x, x - s, x + s}, new double[] {y - 3, y - 3 - s * 1.6, y - 3 - s * 1.6}, 3);
            }
        }
    }

    /** Etiqueta no eixo de preço. */
    private void tag(GraphicsContext g, double w, double y, String value, javafx.scene.paint.Paint bg, javafx.scene.paint.Paint fg) {
        g.setFont(TAG_FONT);
        g.setFill(bg);
        g.fillRoundRect(w + 2, y - 9, PAD_R - 4, 18, 4, 4);
        g.setFill(fg);
        g.fillText(value, w + 7, y + 4);
    }

    private static double textWidth(String s) {
        javafx.scene.text.Text t = new javafx.scene.text.Text(s);
        t.setFont(TAG_FONT);
        return t.getLayoutBounds().getWidth();
    }

    private int labelEvery(double step) {
        // pelo menos ~90 px entre rótulos, em múltiplos "redondos" de vela
        int[] options = interval == 1 ? new int[] {1, 2, 5, 10, 15, 30, 60, 120, 240} : interval == 5 ? new int[] {1, 2, 3, 6, 12, 24, 48}
                : new int[] {1, 2, 4, 8, 16, 32};
        for (int o : options) {
            if (o * step >= 90) {
                return o;
            }
        }
        return options[options.length - 1];
    }

    private static double niceStep(double raw) {
        if (raw <= 0 || !Double.isFinite(raw)) {
            return 1;
        }
        double p = Math.pow(10, Math.floor(Math.log10(raw)));
        double f = raw / p;
        double nice = f < 1.5 ? 1 : f < 3 ? 2 : f < 7 ? 5 : 10;
        return nice * p;
    }

    private static double snap(double v) {
        return Math.floor(v) + 0.5;
    }

    private static String compact(double v) {
        return v >= 1e6 ? String.format(panel.i18n.Strings.locale(), "%.2fM", v / 1e6)
                : v >= 1e3 ? String.format(panel.i18n.Strings.locale(), "%.2fK", v / 1e3) : String.format(panel.i18n.Strings.locale(), "%.2f", v);
    }

    private void updateTooltip() {
        double width = plotWidth();
        if (bars.isEmpty() || width <= 0 || !(pointerX >= 0) || pointerX > width) { candleTooltip.setText(""); return; }
        int i = Math.max(0, Math.min(bars.size() - 1, indexAt(pointerX, step())));
        Candle c = bars.get(i);
        // OHLC codes are technical identifiers; only their displayed numeric values use the session locale.
        String[] codes = {"O", "H", "L", "C"};
        double[] values = {c.open(), c.high(), c.low(), c.close()};
        var lines = new java.util.StringJoiner(" · ");
        for (int k = 0; k < codes.length; k++) lines.add(codes[k] + ": " + panel.i18n.DisplayFormats.exact(java.math.BigDecimal.valueOf(values[k])));
        candleTooltip.setText(lines.toString());
        setAccessibleText(lines.toString());
    }

    // ------------------------------------------------------------------ inspeção (testes)

    /** Rótulos do eixo de horário desenhados no último quadro. */
    public List<String> timeLabels() {
        return List.copyOf(timeLabels);
    }

    /** Legenda OHLC desenhada (vela sob o ponteiro, ou a última). */
    public String legendText() {
        return legend;
    }

    /** Rótulo do eixo de preço: casas decimais conforme o passo da grade; localizadas apenas na apresentação. */
    private static String axis(double v, double tick) {
        int decimals = tick >= 1 ? 0 : tick >= 0.1 ? 1 : tick >= 0.01 ? 2 : 4;
        return String.format(panel.i18n.Strings.locale(), "%,." + decimals + "f", v);
    }

    private static double y(double v, double hi, double lo, double h, double top) {
        return top + h * (hi - v) / (hi - lo);
    }
}
