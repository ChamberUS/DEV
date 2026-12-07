package byx.service.custody;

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
 * Superfície do Safe 2 de 3 para o painel (fase 2d-1, rede de TESTE). Toda operação exige sessão autenticada do MESMO peer; pedir, ler a resposta ou
 * trocar o iPhone exige administrador. Campos fechados por operação. O painel nunca passa caminho, comando ou rede: só destino e valor.
 */
public final class SafeIpc {
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "safe.status", Set.of("session"),
            "safe.send", Set.of("session", "to", "valueEth"),
            "safe.scan", Set.of("session"),
            "safe.swapIphone", Set.of("session"),
            "safe.cancel", Set.of("session"));
    public static final Set<String> OPERATIONS = FIELDS.keySet();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final AuthService auth;
    private final SafeCustody custody;
    private final ObjectMapper json = new ObjectMapper();

    public SafeIpc(AuthService auth, SafeCustody custody) {
        this.auth = auth;
        this.custody = custody;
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
            if (!op.equals("safe.status") && !op.equals("safe.cancel") && !session.get().admin()) {
                deny(resp, "ADMIN_REQUIRED");
                return;
            }
            try {
                switch (op) {
                    case "safe.send" -> custody.send(req.get("to").asText(), req.get("valueEth").asText());
                    case "safe.scan" -> custody.scanResponse();
                    case "safe.swapIphone" -> custody.swapIphone();
                    case "safe.cancel" -> custody.cancel();
                    default -> {
                    }
                }
            } catch (SafeCustody.SafeException e) {
                deny(resp, e.code);
                return;
            }
            ObjectNode result = json.createObjectNode();
            custody.status(result);
            resp.put("ok", true);
            resp.set("result", result);
        } catch (RuntimeException e) {
            resp.removeAll();
            deny(resp, "INTERNAL");
        }
    }

    private static void deny(ObjectNode resp, String code) {
        resp.put("ok", false);
        resp.putObject("error").put("code", code);
    }
}
