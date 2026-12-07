package byx.service.ledger;

import byx.service.auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Superfície do livro-razão para o painel. Toda operação exige sessão autenticada do MESMO peer; incluir ou tirar endereço exige administrador. Campos
 * fechados por operação. Nenhuma operação move dinheiro: é tudo leitura (fase 1).
 */
public final class LedgerIpc {
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "ledger.status", Set.of("session"),
            "ledger.history", Set.of("session"),
            "ledger.refresh", Set.of("session"),
            "ledger.watchAdd", Set.of("session", "label", "group", "address"),
            "ledger.watchRemove", Set.of("session", "watchId"));
    public static final Set<String> OPERATIONS = FIELDS.keySet();
    /** Resposta cabe no quadro de 8 KiB do IPC com folga para o envelope. */
    static final int MAX_RESULT_BYTES = 7 * 1024;
    static final int HISTORY = 12;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final AuthService auth;
    private final Ledger ledger;
    private final ObjectMapper json = new ObjectMapper();

    public LedgerIpc(AuthService auth, Ledger ledger) {
        this.auth = auth;
        this.ledger = ledger;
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
                if (req.get(f) == null || !req.get(f).isTextual() || req.get(f).asText().length() > 128) {
                    deny(resp, "BAD_REQUEST");
                    return;
                }
            }
            String token = req.get("session").asText();
            Optional<AuthService.ResolvedSession> session = peerKey == 0L || !TOKEN.matcher(token).matches() || auth == null ? Optional.empty()
                    : auth.resolveSession(peerKey, token);
            if (session.isEmpty()) {
                deny(resp, "AUTH_REQUIRED");
                return;
            }
            ObjectNode result = json.createObjectNode();
            switch (op) {
                case "ledger.status" -> ledger.status(result);
                case "ledger.history" -> ledger.history(result, HISTORY);
                case "ledger.refresh" -> {
                    ledger.refreshSoon();
                    ledger.status(result);
                }
                case "ledger.watchAdd", "ledger.watchRemove" -> {
                    if (!session.get().admin()) {
                        deny(resp, "ADMIN_REQUIRED");
                        return;
                    }
                    try {
                        if (op.equals("ledger.watchAdd")) {
                            ledger.add(req.get("label").asText(), req.get("group").asText(), req.get("address").asText());
                        } else {
                            ledger.remove(req.get("watchId").asText());
                        }
                    } catch (Ledger.LedgerException e) {
                        deny(resp, e.code);
                        return;
                    }
                    ledger.status(result);
                }
                default -> {
                    deny(resp, "BAD_REQUEST");
                    return;
                }
            }
            if (json.writeValueAsBytes(result).length > MAX_RESULT_BYTES) {
                // muitos ativos com saldo: devolve só os totais por carteira (o painel avisa que a lista foi resumida)
                for (JsonNode w : result.path("watches")) {
                    ((ObjectNode) w).putArray("balances");
                }
                result.put("truncated", true);
            }
            resp.put("ok", true);
            resp.set("result", result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException | RuntimeException e) {
            resp.removeAll();
            deny(resp, "INTERNAL");
        }
    }

    private static void deny(ObjectNode resp, String code) {
        resp.put("ok", false);
        resp.putObject("error").put("code", code);
    }
}
