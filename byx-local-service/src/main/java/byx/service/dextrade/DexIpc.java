package byx.service.dextrade;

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
 * Carteira do bot na DEX para o painel: rede de TESTE (4a) e rede REAL (4b-1), cada uma com a sua conta. Toda operação exige sessão do MESMO peer;
 * criar, embrulhar, trocar, mudar o endereço de devolução, enviar o teste e devolver exigem administrador. Campos fechados: o painel escolhe a rede só
 * pelo nome curto ("test" ou "real") e nunca passa contrato, dados de chamada, chain id ou nó.
 */
public final class DexIpc {
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "dex.status", Set.of("session", "net"),
            "dex.create", Set.of("session", "net"),
            "dex.wrap", Set.of("session", "net", "amount"),
            "dex.trade", Set.of("session", "net", "side", "amount"),
            "dex.setReturn", Set.of("session", "net", "address"),
            "dex.testReturn", Set.of("session", "net"),
            "dex.returnAll", Set.of("session", "net"));
    public static final Set<String> OPERATIONS = FIELDS.keySet();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final AuthService auth;
    private final Map<DexNet, DexTestAccount> accounts;
    private final ObjectMapper json = new ObjectMapper();

    public DexIpc(AuthService auth, Map<DexNet, DexTestAccount> accounts) {
        this.auth = auth;
        this.accounts = accounts == null ? Map.of() : Map.copyOf(accounts);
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
                if (req.get(f) == null || !req.get(f).isTextual() || req.get(f).asText().length() > 64) {
                    deny(resp, "BAD_REQUEST");
                    return;
                }
            }
            DexNet net = DexNet.ofWire(req.get("net").asText());
            if (net == null) {
                deny(resp, "BAD_REQUEST");
                return;
            }
            DexTestAccount account = accounts.get(net);
            String token = req.get("session").asText();
            Optional<AuthService.ResolvedSession> session = peerKey == 0L || !TOKEN.matcher(token).matches() || auth == null ? Optional.empty()
                    : auth.resolveSession(peerKey, token);
            if (session.isEmpty()) {
                deny(resp, "AUTH_REQUIRED");
                return;
            }
            if (!op.equals("dex.status") && !session.get().admin()) {
                deny(resp, "ADMIN_REQUIRED");
                return;
            }
            if (account == null) {
                deny(resp, "NETWORK_OFF");
                return;
            }
            try {
                switch (op) {
                    case "dex.create" -> account.create();
                    case "dex.wrap" -> account.wrap(req.get("amount").asText());
                    case "dex.trade" -> account.trade(req.get("side").asText(), req.get("amount").asText());
                    case "dex.setReturn" -> account.setReturn(req.get("address").asText());
                    case "dex.testReturn" -> account.testReturn();
                    case "dex.returnAll" -> account.returnAll();
                    default -> {
                    }
                }
            } catch (DexTestAccount.DexException e) {
                deny(resp, e.code);
                return;
            }
            ObjectNode result = json.createObjectNode();
            account.status(result);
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
