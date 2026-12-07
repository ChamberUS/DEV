package byx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import byx.service.market.FakeMarket;
import byx.service.market.MarketFeed;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** V2.1C: capacidades privadas ficam indisponíveis por decisão estática; nada enviado pela UI ou lido de configuração as liga. */
class PrivateCapabilityGateTest {
    private static final List<String> PRIVATE = List.of("accountData", "notifications", "adminOperations", "secretIntegrations");
    private Path home;
    private ServiceInstance service;

    @BeforeEach
    void up() throws Exception {
        home = Files.createTempDirectory(Path.of("/tmp"), "pg");
        service = ServiceInstance.start(home, new ServiceInstance.Limits(4, 600, 600, 2_000, 600),
                new MarketFeed(new FakeMarket.Ws(), new FakeMarket.Http(), FakeMarket.fast()));
    }

    @AfterEach
    void down() throws Exception {
        service.close();
        try (var walk = Files.walk(home)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private TestClient paired() throws Exception {
        TestClient c = new TestClient(service.runtimeDir().socket());
        assertEquals("ready", c.handshake(TestClient.readToken(home), true).path("type").asText());
        return c;
    }

    private void assertAllPrivateOff(JsonNode caps) {
        for (String f : PRIVATE) {
            assertFalse(caps.path("features").path(f).asBoolean(true), f);
            assertTrue(caps.path("features").has(f), f + " is declared (as blocked), not omitted");
        }
        assertFalse(caps.path("privateGate").path("allowed").asBoolean(true));
        assertEquals(PrivateCapabilityGate.PREREQUISITES.size(), caps.path("privateGate").path("unmetPrerequisites").size());
    }

    @Test
    void theDecisionIsAStaticFalseAndMarketDataIsIndependentOfIt() throws Exception {
        assertFalse(PrivateCapabilityGate.PRIVATE_CAPABILITIES_ALLOWED);
        assertFalse(PrivateCapabilityGate.allowed("accountData"));
        assertFalse(PrivateCapabilityGate.allowed(null));
        assertFalse(PrivateCapabilityGate.PREREQUISITES.contains("verified_peer_identity"), "V2.1D satisfied the identity prerequisite...");
        assertFalse(PrivateCapabilityGate.PREREQUISITES.contains("secure_secret_storage"), "V2.1E-1 satisfied secure storage (canary matrix passed)...");
        assertFalse(PrivateCapabilityGate.PREREQUISITES.contains("authority_model_implemented"), "V2.1F satisfied the authority model (unit + packaged QA)...");
        assertEquals(List.of(), PrivateCapabilityGate.PREREQUISITES, "...so no prerequisite is left unmet");
        assertTrue(PrivateCapabilityGate.EXPLICIT_REVIEW_REQUIRED, "...but an empty list opens NOTHING: the owner must review explicitly first");
        assertFalse(PrivateCapabilityGate.PRIVATE_CAPABILITIES_ALLOWED, "...so the decision stays false");
        try (TestClient c = paired()) {
            JsonNode caps = c.call("capabilities").path("result");
            assertAllPrivateOff(caps);
            assertTrue(caps.path("features").path("marketData").asBoolean(), "public market data stays available");
        }
    }

    @Test
    void noSystemPropertyOrFlagChangesTheDecision() throws Exception {
        List<String> keys = List.of("byx.private", "byx.privateCapabilities", "byx.private.allowed", "byx.accountData", "byx.service.private", "PRIVATE_CAPABILITIES_ALLOWED",
                "security.dev.mode", "dev.mode", "debug");
        try {
            keys.forEach(k -> System.setProperty(k, "true"));
            try (TestClient c = paired()) {
                assertAllPrivateOff(c.call("capabilities").path("result"));
            }
        } finally {
            keys.forEach(System::clearProperty);
        }
    }

    @Test
    void nothingTheUiSendsCanEnableThem() throws Exception {
        try (TestClient c = paired()) {
            for (String op : List.of("private.enable", "capabilities.set", "config.set", "feature.enable", "account.read", "account.balance", "notifications.read",
                    "admin.grant", "secrets.get", "binance.account", "userDataStream.start", "capability.private=true")) {
                JsonNode r = c.call(op);
                assertEquals("unsupported_operation", r.path("error").path("code").asText(), op);
            }
            for (String extra : List.of("\"privateCapabilitiesAllowed\":true", "\"features\":{\"accountData\":true}", "\"role\":\"admin\"", "\"userId\":1", "\"mfa\":true", "\"config\":{\"private\":true}")) {
                try (TestClient fresh = paired()) {
                    fresh.sendJson("{\"v\":1,\"id\":\"x\",\"op\":\"capabilities\"," + extra + "}");
                    assertEquals("bad_request", fresh.readJson().path("code").asText(), extra);
                }
            }
        }
        try (TestClient c = paired()) {
            assertAllPrivateOff(c.call("capabilities").path("result"));
        }
    }

    @Test
    void theServiceHasNoPrivateOrSecretBackedCode() throws Exception {
        String ops = String.join(",", Protocol.OPERATIONS) + "," + String.join(",", Protocol.MARKET_OPERATIONS);
        for (String banned : List.of("account", "order", "notification", "admin", "secret", "key", "private")) {
            assertFalse(ops.toLowerCase().contains(banned), "no operation name mentions " + banned + ": " + ops);
        }
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                // SecItem* (API moderna, só o armazenamento seguro interno) é permitido apenas no pacote secrets; fora dele continua banido
                if (!f.toString().contains("/secrets/")) {
                    assertFalse(src.contains("SecItem"), f + " must not use SecItem outside the secrets package");
                }
                // exceções ESPECÍFICAS e verificadas: o migrador lê o NOME não secreto "twilio.apiKeySid" do arquivo de configuração do painel legado (um SID, nunca uma chave) e
                // o caminho de migração usa as APIs SecKeychain* SÓ para LER os itens legados fixos (LegacyKeychain)
                boolean migrator = f.toString().contains("/migration/");
                boolean legacyKeychain = f.toString().endsWith("migration/LegacyKeychain.java");
                // exceção ESPECÍFICA: o cliente assinado da conta REAL do bot (lista fechada de rotas Spot ETHUSDT) mora só no pacote trade
                boolean spotTrade = f.toString().endsWith("trade/BinanceSpot.java") || f.toString().endsWith("trade/SpotTransport.java");
                for (String banned : List.of("X-MBX-APIKEY", "listenKey", "/fapi/v1/order", "/fapi/v2/account", "signature=", "SecKeychain", "api_key", "apiKey", "apiSecret")) {
                    if (migrator && banned.equals("apiKey") && src.replace("twilio.apiKeySid", "").indexOf("apiKey") < 0) {
                        continue;
                    }
                    if (legacyKeychain && banned.equals("SecKeychain")) {
                        continue;
                    }
                    if (spotTrade && (banned.equals("X-MBX-APIKEY") || banned.equals("signature="))) {
                        continue;
                    }
                    assertFalse(src.contains(banned), f + " must not contain " + banned);
                }
            }
        }
        String ops2 = Files.readString(Path.of("src/main/java/byx/service/Operations.java"));
        assertFalse(ops2.contains("getenv") || ops2.contains("getProperty") || ops2.contains("getBoolean"), "the capability answer reads no environment or property");
        assertTrue(Files.readString(Path.of("src/main/java/byx/service/PrivateCapabilityGate.java")).contains("PRIVATE_CAPABILITIES_ALLOWED = false;"));
        String gate = Files.readString(Path.of("src/main/java/byx/service/PrivateCapabilityGate.java"));
        assertFalse(gate.replaceAll("(?s)/\\*.*?\\*/", "").contains("getenv"), "the gate reads no environment");
        assertFalse(gate.replaceAll("(?s)/\\*.*?\\*/", "").contains("getProperty"), "the gate reads no property");
    }

    @Test
    void capabilitiesShowEachPrivateCapabilitySeparatelyAndConfiguredIsNeverAllowed() throws Exception {
        try (TestClient c = paired()) {
            JsonNode gate = c.call("capabilities").path("result").path("privateGate");
            assertFalse(gate.path("privateMasterAllowed").asBoolean(true), "the master switch is off");
            assertFalse(gate.path("allowed").asBoolean(true));
            JsonNode per = gate.path("capabilities");
            assertEquals(4, per.size());
            for (String f : PRIVATE) {
                JsonNode one = per.path(f);
                assertTrue(one.isObject(), f);
                assertEquals(java.util.Set.of("available", "configured", "allowed"), new java.util.TreeSet<String>(iterator(one.fieldNames())), f + ": only fixed booleans, no reason text");
                assertFalse(one.path("allowed").asBoolean(true), f);
                assertFalse(one.path("available").asBoolean(true), f + " is not implemented");
                assertFalse(one.path("configured").asBoolean(true), f + " has no credential: configured=false, allowed=false");
            }
            String dump = gate.toString().toLowerCase().replace("secretintegrations", ""); // o nome da capacidade em si não é vazamento
            for (String leak : List.of("secret", "credential", "key", "binance", "reason", "host")) {
                assertFalse(dump.contains(leak), "capabilities reveals " + leak);
            }
        }
    }

    @Test
    void theFutureTypedPrivateOperationsAndGenericProxiesAreUnsupportedOverIpc() throws Exception {
        try (TestClient c = paired()) {
            for (PrivateOperation op : PrivateOperation.values()) {
                assertEquals("unsupported_operation", c.call(op.wire()).path("error").path("code").asText(), op.wire());
            }
            for (String op : List.of("http.request", "binance.request", "proxy", "rawQuery", "signedRequest", "execute", "dumpSecret", "notification.send", "notifications.send", "account.credential.get")) {
                assertEquals("unsupported_operation", c.call(op).path("error").path("code").asText(), op);
            }
        }
    }

    private static List<String> iterator(java.util.Iterator<String> it) {
        List<String> out = new java.util.ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }
}

