package byx.service.bot;

import byx.service.auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Superfície do bot para o painel. Toda operação exige sessão autenticada do MESMO peer (mesma regra das transações). Campos fechados por
 * operação. mode=DEMO opera a carteira simulada; mode=REAL responde REAL_NOT_CONFIGURED até a conta real ser configurada e armada.
 */
public final class BotIpc {
    private static final Map<String, Set<String>> FIELDS = Map.ofEntries(
            Map.entry("bot.status", Set.of("session", "mode")),
            Map.entry("bot.start", Set.of("session", "mode")),
            Map.entry("bot.stop", Set.of("session", "mode")),
            Map.entry("bot.flatten", Set.of("session", "mode")),
            Map.entry("bot.reset", Set.of("session", "mode")),
            Map.entry("bot.demoSettings", Set.of("session", "mode", "tradeUsd", "pace", "venue")),
            Map.entry("bot.realConnect", Set.of("session", "accessKey", "accessSecret")),
            Map.entry("bot.realDisconnect", Set.of("session")),
            Map.entry("bot.realArm", Set.of("session", "budgetUsd")),
            Map.entry("bot.realKill", Set.of("session")),
            Map.entry("bot.multiStatus", Set.of("session")),
            Map.entry("bot.multiStart", Set.of("session")),
            Map.entry("bot.multiStop", Set.of("session")),
            Map.entry("bot.multiReset", Set.of("session")));
    static final double MIN_BUDGET = 20;
    public static final Set<String> OPERATIONS = FIELDS.keySet();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final AuthService auth;
    private final BotEngine demo;
    private final BotEngine real;
    private final RealAccount account;
    private MultiDemo multi;

    public BotIpc(AuthService auth, BotEngine demo) {
        this(auth, demo, null, null);
    }

    public BotIpc(AuthService auth, BotEngine demo, BotEngine real, RealAccount account) {
        this.auth = auth;
        this.demo = demo;
        this.real = real;
        this.account = account;
    }

    /** DEMO multimoedas (simulação; mesma regra de sessão do DEMO do ETH). */
    public BotIpc withMulti(MultiDemo m) {
        this.multi = m;
        return this;
    }

    public static boolean handles(String op) {
        return OPERATIONS.contains(op);
    }

    public void handle(long peerKey, String op, JsonNode req, ObjectNode resp) {
        try {
            Set<String> allowed = FIELDS.get(op);
            if (allowed == null) {
                deny(resp, "BAD_REQUEST");
                return;
            }
            Iterator<String> names = req.fieldNames();
            while (names.hasNext()) {
                String n = names.next();
                if (!n.equals("v") && !n.equals("id") && !n.equals("op") && !allowed.contains(n)) {
                    deny(resp, "BAD_REQUEST");
                    return;
                }
            }
            for (String f : allowed) {
                if (req.get(f) == null || !req.get(f).isTextual()) {
                    deny(resp, "BAD_REQUEST");
                    return;
                }
            }
            String token = req.get("session").asText();
            java.util.Optional<AuthService.ResolvedSession> session = peerKey == 0L || !TOKEN.matcher(token).matches() || auth == null ? java.util.Optional.empty()
                    : auth.resolveSession(peerKey, token);
            if (session.isEmpty()) {
                deny(resp, "AUTH_REQUIRED");
                return;
            }
            if (op.startsWith("bot.multi")) {
                if (multi == null) {
                    deny(resp, "MULTI_UNAVAILABLE");
                    return;
                }
                switch (op) {
                    case "bot.multiStart" -> multi.start();
                    case "bot.multiStop" -> multi.stop();
                    case "bot.multiReset" -> {
                        if (multi.running()) {
                            deny(resp, "STOP_FIRST");
                            return;
                        }
                        multi.reset();
                    }
                    default -> {
                    }
                }
                resp.put("ok", true);
                multi.status(resp.putObject("result"));
                return;
            }
            String mode = req.has("mode") ? req.get("mode").asText() : "REAL";
            if (mode.equals("REAL")) {
                if (real == null || account == null) {
                    deny(resp, "REAL_NOT_CONFIGURED");
                    return;
                }
                handleReal(op, req, session.get(), resp);
                return;
            }
            if (!mode.equals("DEMO")) {
                deny(resp, "BAD_REQUEST");
                return;
            }
            switch (op) {
                case "bot.start" -> demo.start();
                case "bot.stop" -> demo.stop();
                case "bot.reset" -> {
                    if (demo.running()) {
                        deny(resp, "STOP_FIRST");
                        return;
                    }
                    demo.reset();
                }
                case "bot.flatten" -> demo.flatten();
                case "bot.demoSettings" -> {
                    double usd;
                    try {
                        usd = Double.parseDouble(req.path("tradeUsd").asText(""));
                    } catch (NumberFormatException e) {
                        usd = Double.NaN;
                    }
                    // 0 = automático; senão entre US$ 10 e o saldo inicial do DEMO
                    if (!(usd == 0 || usd >= 10 && usd <= 500_000)) {
                        deny(resp, "BAD_AMOUNT");
                        return;
                    }
                    String pace = req.path("pace").asText("");
                    if (!pace.equals("ACTIVE") && !pace.equals("SELECTIVE")) {
                        deny(resp, "BAD_REQUEST");
                        return;
                    }
                    String venue = req.path("venue").asText("");
                    if (!BotEngine.VENUES.contains(venue)) {
                        deny(resp, "BAD_REQUEST");
                        return;
                    }
                    if (venue.equals("ARBITRUM_DEX") && !demo.dexAvailable()) {
                        deny(resp, "DEX_UNAVAILABLE");
                        return;
                    }
                    demo.setTradeUsd(usd);
                    demo.setPace(pace);
                    demo.setVenue(venue);
                }
                default -> {
                }
            }
            resp.put("ok", true);
            demo.status(resp.putObject("result"));
        } catch (RuntimeException e) {
            resp.removeAll();
            deny(resp, "INTERNAL");
        }
    }

    /** Conta real: conectar e armar mexem com dinheiro → administrador com código por e-mail recente (10 min). Parar e emergência: qualquer sessão. */
    private void handleReal(String op, JsonNode req, AuthService.ResolvedSession s, ObjectNode resp) {
        boolean strong = s.admin() && (s.recentMfa() || s.elevated());
        try {
            switch (op) {
                case "bot.status" -> {
                }
                case "bot.realConnect" -> {
                    if (!strong) {
                        deny(resp, "MFA_REQUIRED");
                        return;
                    }
                    account.connect(req.get("accessKey").asText(), req.get("accessSecret").asText());
                }
                case "bot.realDisconnect" -> {
                    if (!s.admin()) {
                        deny(resp, "ADMIN_REQUIRED");
                        return;
                    }
                    account.disconnect();
                }
                case "bot.realArm" -> {
                    if (!strong) {
                        deny(resp, "MFA_REQUIRED");
                        return;
                    }
                    double budget;
                    try {
                        budget = Double.parseDouble(req.get("budgetUsd").asText());
                    } catch (NumberFormatException e) {
                        deny(resp, "BAD_BUDGET");
                        return;
                    }
                    if (!(budget >= MIN_BUDGET && budget <= 1_000_000)) {
                        deny(resp, "BAD_BUDGET");
                        return;
                    }
                    if (!real.venueAttached()) {
                        deny(resp, "REAL_NOT_CONNECTED");
                        return;
                    }
                    if (budget > account.usdtFree() && !real.running()) {
                        deny(resp, "BUDGET_ABOVE_BALANCE");
                        return;
                    }
                    real.arm(budget);
                }
                case "bot.stop" -> real.stop();
                case "bot.realKill", "bot.flatten" -> real.kill();
                default -> {
                    deny(resp, "BAD_REQUEST"); // bot.start (use realArm) e bot.reset não existem no REAL
                    return;
                }
            }
        } catch (RealAccount.AccountException e) {
            deny(resp, e.code);
            return;
        }
        resp.put("ok", true);
        ObjectNode r = resp.putObject("result");
        real.status(r);
        account.status(r);
    }

    private static void deny(ObjectNode resp, String code) {
        resp.put("ok", false);
        resp.putObject("error").put("code", code);
    }
}
