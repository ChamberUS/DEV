package byx.service.custody;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Fase 2d-1: o envio pelo painel, com as ferramentas Swift trocadas por respostas roteirizadas. */
class SafeCustodyTest {
    static final String HASH = "bb00e23acb4b9fd324b7eeb29d5ae8ccac12049b759a363ab8f06f7528fa68db";
    static final String REQUEST = "{\"hash\":\"" + HASH + "\",\"request\":\"{}\",\"qr\":{\"n\":29,\"bits\":\"ff00\"},\"summary\":\"pedido\",\"to\":\"0x7c04a1f179b6b887a346a935c1191655eed67497\",\"valueWei\":\"5000000000000000\",\"nonce\":\"3\"}";
    static final String FACE_ID = "{\"hash\":\"" + HASH + "\",\"kind\":\"sig\",\"r\":\"aa\",\"s\":\"bb\",\"v\":1}";
    static final String PAPER = "{\"address\":\"0x95e7\",\"hash\":\"" + HASH + "\",\"kind\":\"papersig\",\"r\":\"aa\",\"s\":\"bb\",\"v\":27,\"v1\":1}";
    static final String PAIR = "{\"kind\":\"pair\",\"role\":\"B\",\"v\":1,\"x\":\"49\",\"y\":\"ca\"}";

    static final class Scripted implements SafeTools {
        final Deque<Result> answers = new ArrayDeque<>();
        final List<List<String>> calls = new ArrayList<>();
        boolean available = true;

        Scripted then(String out) {
            answers.add(new Result(out.contains("\"error\"") ? 1 : 0, out));
            return this;
        }

        @Override
        public synchronized Result run(String tool, List<String> args, Duration timeout) {
            List<String> c = new ArrayList<>();
            c.add(tool);
            c.addAll(args);
            calls.add(c);
            if (args.contains("status")) {
                return new Result(0, "{\"safe\":\"0x1f18\",\"balanceEth\":\"0.035\"}");
            }
            return answers.isEmpty() ? new Result(1, "{\"error\":\"NO_SCRIPT\"}") : answers.poll();
        }

        @Override
        public void cancel() {
        }

        @Override
        public boolean available() {
            return available;
        }
    }

    final ObjectMapper json = new ObjectMapper();

    ObjectNode status(SafeCustody c) {
        ObjectNode o = json.createObjectNode();
        c.status(o);
        return o;
    }

    String waitStep(SafeCustody c, String... wanted) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            String s = status(c).path("job").path("step").asText();
            if (List.of(wanted).contains(s)) {
                return s;
            }
            Thread.sleep(10);
        }
        return status(c).path("job").path("step").asText();
    }

    SafeCustody custody(Scripted t) {
        return new SafeCustody(t, Path.of("/tmp/custody-test"), System::currentTimeMillis);
    }

    @Test
    void aSendGoesTouchIdThenQrThenScanThenSendAndEndsWithTheTx() throws Exception {
        Scripted t = new Scripted().then(REQUEST).then(FACE_ID).then("enviada…\n{\"ok\":true,\"tx\":\"0xabc\"}");
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0,005");
        assertEquals("SHOW_QR", waitStep(c, "SHOW_QR", "FAILED"));
        ObjectNode job = (ObjectNode) status(c).path("job");
        assertEquals(29, job.path("qr").path("n").asInt());
        assertEquals("5000000000000000", job.path("valueWei").asText());
        assertFalse(job.has("request"), "the raw request text is not sent to the panel");
        c.scanResponse();
        assertEquals("DONE", waitStep(c, "DONE", "FAILED"));
        assertEquals("0xabc", status(c).path("job").path("tx").asText());
        List<String> req = t.calls.stream().filter(x -> x.contains("request")).findFirst().orElseThrow();
        assertEquals(List.of("byx-safe-tool", "request", "--to", "0x7c04A1f179B6b887a346A935C1191655eEd67497", "--value", "5000000000000000", "--home", "/tmp/custody-test"), req);
        assertTrue(t.calls.stream().anyMatch(x -> x.equals(List.of("byx-safe-tool", "exec", "--code", FACE_ID, "--home", "/tmp/custody-test"))));
        c.close();
    }

    @Test
    void thePaperSignatureFromTheIphoneIsAcceptedToo() throws Exception {
        Scripted t = new Scripted().then(REQUEST).then("E5RT encountered an STL exception. msg = Error building plan: Espresso exception: \"Network translation error\": Weights are not set for given kernel.." + PAPER + "\n").then("{\"ok\":true,\"tx\":\"0xdef\"}");
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005");
        waitStep(c, "SHOW_QR");
        c.scanResponse();
        assertEquals("DONE", waitStep(c, "DONE", "FAILED"));
        c.close();
    }

    @Test
    void showingThePairingQrOrAnotherRequestKeepsTheQrAndSaysWhy() throws Exception {
        Scripted t = new Scripted().then(REQUEST).then(PAIR).then(FACE_ID.replace(HASH, "00" + HASH.substring(2))).then(FACE_ID).then("{\"ok\":true,\"tx\":\"0x1\"}");
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005");
        waitStep(c, "SHOW_QR");
        c.scanResponse();
        Thread.sleep(100);
        assertEquals("SHOW_QR", waitStep(c, "SHOW_QR"));
        assertEquals("PAIRING_QR_NOT_SIGNATURE", status(c).path("job").path("error").asText());
        c.scanResponse();
        Thread.sleep(100);
        waitStep(c, "SHOW_QR");
        assertEquals("OTHER_REQUEST", status(c).path("job").path("error").asText());
        c.scanResponse();
        assertEquals("DONE", waitStep(c, "DONE", "FAILED"));
        assertEquals(1, t.calls.stream().filter(x -> x.contains("exec")).count(), "only the right signature is sent");
        c.close();
    }

    @Test
    void moreThanTheSafeHoldsIsRefusedBeforeTouchId() throws Exception {
        Scripted t = new Scripted();
        SafeCustody c = custody(t);
        status(c); // dispara a leitura da rede (saldo 0.035)
        for (int i = 0; i < 200 && !status(c).has("chain"); i++) {
            Thread.sleep(10);
        }
        assertEquals("OVER_BALANCE", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0,1")).code);
        assertTrue(t.calls.stream().noneMatch(x -> x.contains("request")), "no Touch ID was asked");
        c.close();
    }

    @Test
    void theMacsOwnRequestQrSeenOnTheIphoneIsNamed() throws Exception {
        String sign = "{\"kind\":\"sign\",\"r\":\"aa\",\"s\":\"bb\",\"tx\":{},\"v\":1}";
        Scripted t = new Scripted().then(REQUEST).then(sign).then("{\"kind\":\"owners\",\"v\":1}");
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005");
        waitStep(c, "SHOW_QR");
        c.scanResponse();
        Thread.sleep(100);
        waitStep(c, "SHOW_QR");
        assertEquals("REQUEST_QR_NOT_SIGNATURE", status(c).path("job").path("error").asText());
        c.scanResponse();
        Thread.sleep(100);
        waitStep(c, "SHOW_QR");
        assertEquals("OWNERS_QR_NOT_SIGNATURE", status(c).path("job").path("error").asText());
        c.close();
    }

    @Test
    void badInputIsRefusedBeforeAnyToolRuns() {
        Scripted t = new Scripted();
        SafeCustody c = custody(t);
        assertEquals("BAD_ADDRESS", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x123", "0.01")).code);
        assertEquals("BAD_ADDRESS", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497 --data 0x", "0.01")).code);
        assertEquals("BAD_AMOUNT", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0")).code);
        assertEquals("BAD_AMOUNT", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "-1")).code);
        assertEquals("BAD_AMOUNT", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "1e3")).code);
        assertEquals("OVER_LIMIT", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.2")).code);
        assertEquals("NOTHING_TO_SCAN", assertThrows(SafeCustody.SafeException.class, c::scanResponse).code);
        t.available = false;
        assertEquals("TOOLS_MISSING", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.01")).code);
        assertTrue(t.calls.isEmpty());
        c.close();
    }

    @Test
    void oneRequestAtATimeAndCancelClearsIt() throws Exception {
        Scripted t = new Scripted().then(REQUEST);
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005");
        waitStep(c, "SHOW_QR");
        assertEquals("BUSY", assertThrows(SafeCustody.SafeException.class, () -> c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005")).code);
        c.cancel();
        assertEquals("IDLE", status(c).path("job").path("step").asText());
        assertFalse(status(c).path("job").has("qr"));
        c.close();
    }

    @Test
    void aToolErrorBecomesASimpleCodeAndFreeTextNeverReachesThePanel() throws Exception {
        Scripted t = new Scripted().then("{\"error\":\"SIMULATION_FAILED\"}");
        SafeCustody c = custody(t);
        c.send("0x7c04A1f179B6b887a346A935C1191655eEd67497", "0.005");
        assertEquals("FAILED", waitStep(c, "FAILED"));
        assertEquals("SIMULATION_FAILED", status(c).path("job").path("error").asText());
        assertEquals("TOOL_FAILED", c.errorOf("{\"error\":\"some free text: /Users/x\"}", 1));
        c.close();
    }

    @Test
    void swappingTheIphoneStartsFromItsPairingQrAndRefusesASignatureQr() throws Exception {
        Scripted t = new Scripted().then(FACE_ID);
        SafeCustody c = custody(t);
        c.swapIphone();
        assertEquals("FAILED", waitStep(c, "FAILED"));
        assertEquals("SIGNATURE_QR_NOT_PAIRING", status(c).path("job").path("error").asText());
        t.then(PAIR).then(REQUEST);
        c.swapIphone();
        assertEquals("SHOW_QR", waitStep(c, "SHOW_QR", "FAILED"));
        assertTrue(t.calls.stream().anyMatch(x -> x.equals(List.of("byx-safe-tool", "swap-iphone", "--code", PAIR, "--home", "/tmp/custody-test"))));
        c.close();
    }

    @Test
    void theIpcNeedsASessionAndClosedFields() {
        SafeIpc ipc = new SafeIpc(null, custody(new Scripted()));
        ObjectNode resp = json.createObjectNode();
        ipc.handle(1L, "safe.status", json.createObjectNode().put("op", "safe.status").put("session", "x".repeat(43)), resp);
        assertEquals("AUTH_REQUIRED", resp.path("error").path("code").asText());
        resp = json.createObjectNode();
        ipc.handle(1L, "safe.send", json.createObjectNode().put("op", "safe.send").put("session", "x".repeat(43)).put("to", "0x1").put("valueEth", "1").put("data", "0x"), resp);
        assertEquals("BAD_REQUEST", resp.path("error").path("code").asText(), "no extra field such as calldata");
        assertEquals(java.util.Set.of("safe.status", "safe.send", "safe.scan", "safe.swapIphone", "safe.cancel"), SafeIpc.OPERATIONS);
    }

    @Test
    void theToolsComeOnlyFromTheOwnBundleWithNoShellNoPathAndNoInheritedEnvironment() throws Exception {
        String src = Files.readString(Path.of("src/main/java/byx/service/custody/SafeTools.java"));
        assertTrue(src.contains("builder.environment().clear()") && src.contains("dir.endsWith(Path.of(\"Contents\", \"MacOS\"))"));
        for (String banned : new String[] {"/bin/sh", "/bin/zsh", "bash", "System.getenv", "getProperty", "Runtime.getRuntime", "http"}) {
            assertFalse(src.contains(banned), "SafeTools must not contain " + banned);
        }
        assertEquals(java.util.Set.of("byx-safe-tool", "byx-qr-scan"), SafeTools.TOOLS);
        assertFalse(SafeTools.ownBundle().available(), "a Maven JVM is not inside the app bundle");
        try (Stream<Path> files = Files.walk(Path.of("src/main/java/byx/service"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = Path.of("src/main/java/byx/service").relativize(f).toString();
                String text = Files.readString(f);
                if (rel.equals("dextrade/DexConfirm.java")) {
                    // fase 4b: só o Touch ID de confirmação (comando confirm, que não toca a rede), nunca assinar ou enviar pelo Safe
                    assertTrue(text.contains("List.of(\"confirm\", \"--code\""), rel + " runs only the confirm command");
                    for (String cmd : new String[] {"\"sign\"", "\"exec\"", "\"request\"", "\"deploy\"", "\"swap-iphone\"", "\"bridge\"", "\"byx-qr-scan\""}) {
                        assertFalse(text.contains(cmd), rel + " must not use " + cmd);
                    }
                } else if (!rel.startsWith("custody/") && !rel.equals("ServiceMain.java")) {
                    assertFalse(text.contains("SafeTools"), rel + " must not run the Safe tools");
                }
            }
        }
    }
}
