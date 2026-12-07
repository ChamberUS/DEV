package panel.ui.trader;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import panel.localservice.AuthorityGateway;
import panel.model.BotLive;

/**
 * Um único acompanhamento dos bots para o app inteiro: pede {@code bot.status} (DEMO e REAL) ao serviço local a cada 2 s enquanto há sessão e
 * avisa quem escuta (Desk, área de Bots) na thread da interface. Nenhuma regra de negociação mora aqui; ações continuam nas telas.
 */
public final class BotHub implements AutoCloseable {
    public static final String DEMO = "DEMO";
    public static final String REAL = "REAL";

    private final AuthorityGateway authority;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "byx-bot-hub");
        t.setDaemon(true);
        return t;
    });
    private final java.util.Map<String, Runnable> listeners = new java.util.concurrent.ConcurrentHashMap<>();
    private ScheduledFuture<?> polling;
    private volatile JsonNode demoRaw;
    private volatile JsonNode realRaw;
    private volatile BotLive demo;
    private volatile BotLive real;
    private volatile String demoError;
    private volatile String realError;
    private volatile JsonNode multiRaw;
    private volatile String multiError;

    public BotHub(AuthorityGateway authority) {
        this.authority = authority;
    }

    /** Escuta mudanças (thread da interface); a mesma chave troca o ouvinte anterior (telas recriadas no login). */
    public synchronized void listen(String key, Runnable r) {
        listeners.put(key, r);
        if (polling == null) {
            polling = poller.scheduleWithFixedDelay(this::poll, 0, 2, TimeUnit.SECONDS);
        }
    }

    public void refreshNow() {
        poller.execute(this::poll);
    }

    /** Executa fora da thread da interface (ações das telas). */
    public void execute(Runnable r) {
        poller.execute(r);
    }

    private void poll() {
        try {
            if (!authority.hasSession()) {
                boolean had = demo != null || real != null;
                demo = null;
                real = null;
                demoRaw = null;
                realRaw = null;
                if (had) {
                    fire();
                }
                return;
            }
            AuthorityGateway.Reply d = authority.bot("bot.status", DEMO);
            AuthorityGateway.Reply r = authority.botCall("bot.status", "mode", REAL);
            AuthorityGateway.Reply m = authority.botCall("bot.multiStatus");
            apply(DEMO, d);
            apply(REAL, r);
            applyMulti(m);
            fire();
        } catch (RuntimeException e) {
            demoError = "AUTHORITY_UNAVAILABLE";
        }
    }

    /** Resposta de uma ação (start/stop/arm...) que já traz o status novo. */
    public void accept(String mode, AuthorityGateway.Reply reply) {
        apply(mode, reply);
        fire();
    }

    private void apply(String mode, AuthorityGateway.Reply reply) {
        boolean ok = reply != null && reply.ok() && reply.result() != null && reply.result().has("mode");
        String err = reply == null ? "AUTHORITY_UNAVAILABLE" : reply.ok() ? null : reply.code();
        if (REAL.equals(mode)) {
            if (ok) {
                realRaw = reply.result();
                real = parse("byx-pilot", reply.result());
            }
            realError = err;
        } else {
            if (ok) {
                demoRaw = reply.result();
                demo = parse("byx-pilot", reply.result());
            }
            demoError = err;
        }
    }

    /** DEMO multimoedas (bot.multiStatus ou a resposta de uma ação). */
    public void acceptMulti(AuthorityGateway.Reply reply) {
        applyMulti(reply);
        fire();
    }

    private void applyMulti(AuthorityGateway.Reply reply) {
        if (reply != null && reply.ok() && reply.result() != null && reply.result().has("coins")) {
            multiRaw = reply.result();
        }
        multiError = reply == null ? "AUTHORITY_UNAVAILABLE" : reply.ok() ? null : reply.code();
    }

    public JsonNode multiRaw() {
        return multiRaw;
    }

    public String multiError() {
        return multiError;
    }

    private void fire() {
        Platform.runLater(() -> listeners.values().forEach(Runnable::run));
    }

    public BotLive demo() {
        return demo;
    }

    public BotLive real() {
        return real;
    }

    public JsonNode demoRaw() {
        return demoRaw;
    }

    public JsonNode realRaw() {
        return realRaw;
    }

    public String demoError() {
        return demoError;
    }

    public String realError() {
        return realError;
    }

    /** O bot que o Desk mostra: o REAL se estiver ligado ou com posição; senão o DEMO. */
    public BotLive featured() {
        BotLive r = real;
        if (r != null && (r.running() || r.position() != null)) {
            return r;
        }
        return demo;
    }

    @Override
    public void close() {
        poller.shutdownNow();
    }

    // ---- JSON → modelo --------------------------------------------------------------------------------------------

    static BotLive parse(String id, JsonNode st) {
        JsonNode sig = st.path("signal");
        JsonNode tot = st.path("total");
        List<BotLive.Position> positions = new ArrayList<>();
        int trades = 0;
        int wins = 0;
        double dd = 0;
        double dayPnl = 0;
        double ddNow = 0;
        double exposure = 0;
        double mark = num(st.path("futuresMid"));
        if (!Double.isFinite(mark)) {
            mark = num(st.path("spotMid"));
        }
        for (JsonNode a : st.path("accounts")) {
            trades += a.path("trades").asInt();
            wins += a.path("wins").asInt();
            dd = Math.max(dd, a.path("maxDrawdownPct").asDouble());
            double eq = num(a.path("equity"));
            double day = num(a.path("dayStartEquity"));
            double peak = num(a.path("peakEquity"));
            if (Double.isFinite(eq) && Double.isFinite(day)) {
                dayPnl += eq - day;
            }
            if (Double.isFinite(eq) && Double.isFinite(peak) && peak > 0) {
                ddNow = Math.max(ddNow, (peak - eq) / peak * 100);
            }
            JsonNode p = a.path("position");
            if (!p.isMissingNode() && !p.isNull()) {
                double q = num(p.path("qty"));
                double px = Double.isFinite(mark) ? mark : num(p.path("entry"));
                if (Double.isFinite(q) && Double.isFinite(px)) {
                    exposure += q * px;
                }
                positions.add(new BotLive.Position(a.path("market").asText(), p.path("side").asText(), num(p.path("qty")), num(p.path("entry")),
                        num(p.path("stop")), num(p.path("target")), num(p.path("unrealizedPnl")), p.path("openedMs").asLong()));
            }
        }
        // o gráfico do Desk é de Futuros: a posição de Futuros vem primeiro
        positions.sort((x, y) -> Boolean.compare(!"FUTURES".equals(x.market()), !"FUTURES".equals(y.market())));
        List<BotLive.Event> events = new ArrayList<>();
        for (JsonNode e : st.path("events")) {
            events.add(new BotLive.Event(e.path("timeMs").asLong(), e.path("kind").asText(), e.path("code").asText(), text(e.path("side")),
                    text(e.path("market")), num(e.path("price")), num(e.path("pnl"))));
        }
        List<BotLive.Fill> fills = new ArrayList<>();
        for (JsonNode f : st.path("fills")) {
            fills.add(new BotLive.Fill(f.path("timeMs").asLong(), f.path("market").asText(), f.path("action").asText(), f.path("side").asText(),
                    num(f.path("qty")), num(f.path("price")), num(f.path("fee")), num(f.path("pnl")), f.path("reason").asText()));
        }
        double price = num(st.path("futuresMid"));
        if (!Double.isFinite(price)) {
            price = num(st.path("spotMid"));
        }
        return new BotLive(id, st.path("bot").asText("BYX Pilot"), st.path("mode").asText(DEMO), st.path("running").asBoolean(),
                st.path("state").asText("STOPPED"), sig.path("regime").asText("UNKNOWN"), sig.path("reason").asText(null),
                text(sig.path("entryGate")), sig.has("pending") ? sig.path("pending").path("side").asText() : null,
                sig.path("pending").path("validUntilMs").asLong(), st.path("hype").path("level").asText("CALM"),
                num(tot.path("equity")), num(tot.path("startBalance")), num(tot.path("pnl")), num(tot.path("pnlPct")), trades, wins, dd, price,
                positions, events, fills, st.path("nowMs").asLong(), st.path("tradeUsd").asDouble(0), st.path("pace").asText("SELECTIVE"),
                dayPnl, Math.max(0, ddNow), exposure);
    }

    private static double num(JsonNode n) {
        return n != null && n.isNumber() ? n.asDouble() : Double.NaN;
    }

    private static String text(JsonNode n) {
        return n == null || !n.isTextual() ? null : n.asText();
    }
}
