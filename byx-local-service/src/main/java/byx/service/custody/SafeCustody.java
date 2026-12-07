package byx.service.custody;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Safe 2 de 3 pelo painel (fase 2d-1, SÓ REDE DE TESTE). Um pedido por vez, em etapas que o painel acompanha:
 * <pre>
 *   envio:        TOUCH_ID → SHOW_QR → (usuário) RESPONSE_SCAN → SENDING → DONE | FAILED
 *   troca iPhone: PAIR_SCAN → TOUCH_ID → SHOW_QR → RESPONSE_SCAN → SENDING → DONE | FAILED
 * </pre>
 * Touch ID, câmera, rede e assinaturas ficam nas ferramentas Swift (ver {@link SafeTools}); aqui só se valida o que entra e se acompanha. A resposta
 * lida pela câmera só segue se for uma assinatura (Face ID ou papel) do MESMO pedido; a ferramenta ainda confere a assinatura, simula e só então envia.
 */
public final class SafeCustody {
    public enum Step { IDLE, PAIR_SCAN, TOUCH_ID, SHOW_QR, RESPONSE_SCAN, SENDING, DONE, FAILED }

    public static final class SafeException extends Exception {
        public final String code;

        public SafeException(String code) {
            super(code);
            this.code = code;
        }
    }

    static final Pattern ADDRESS = Pattern.compile("0x[0-9a-fA-F]{40}");
    static final Pattern AMOUNT = Pattern.compile("[0-9]{1,6}(\\.[0-9]{1,18})?");
    static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,80}");
    /** Teto por envio nesta etapa (rede de teste): evita digitar 100 no lugar de 0,01. */
    static final BigDecimal MAX_ETH = new BigDecimal("0.1");
    static final Duration TOUCH_ID = Duration.ofSeconds(120);
    static final Duration SCAN = Duration.ofSeconds(120);
    static final Duration SEND = Duration.ofSeconds(180);
    static final Duration READ = Duration.ofSeconds(40);
    static final long CHAIN_TTL_MS = 15_000;

    private final SafeTools tools;
    private final Path home;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> daemon(r, "byx-safe-job"));
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> daemon(r, "byx-safe-read"));

    // pedido em andamento (sob this)
    private Step step = Step.IDLE;
    private String kind;
    private String error;
    private String tx;
    private JsonNode request; // saída do "request": hash, qr, summary, to, valueWei, nonce
    private long generation;
    private long at;

    // última leitura da rede
    private volatile JsonNode chain;
    private volatile String chainError;
    private volatile long chainAt;
    private volatile boolean reading;

    public SafeCustody(SafeTools tools, Path home, LongSupplier clock) {
        this.tools = tools;
        this.home = home;
        this.clock = clock;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    // ---- leitura -------------------------------------------------------------------------------------------------------------------------

    public void status(ObjectNode out) {
        if (!tools.available()) {
            out.put("available", false);
            out.put("reason", "TOOLS_MISSING");
            return;
        }
        out.put("available", true);
        if (clock.getAsLong() - chainAt > CHAIN_TTL_MS) {
            readSoon();
        }
        JsonNode c = chain;
        if (c != null) {
            out.set("chain", c);
            out.put("chainAt", chainAt);
        }
        if (chainError != null) {
            out.put("chainError", chainError);
        }
        synchronized (this) {
            ObjectNode j = out.putObject("job");
            j.put("step", step.name());
            j.put("at", at);
            if (kind != null) j.put("kind", kind);
            if (error != null) j.put("error", error);
            if (tx != null) j.put("tx", tx);
            if (request != null) {
                j.put("hash", request.path("hash").asText());
                j.put("summary", request.path("summary").asText());
                j.put("to", request.path("to").asText());
                j.put("valueWei", request.path("valueWei").asText());
                j.put("nonce", request.path("nonce").asText());
                if (step == Step.SHOW_QR || step == Step.RESPONSE_SCAN) {
                    j.set("qr", request.path("qr"));
                }
            }
        }
    }

    public void readSoon() {
        if (reading) {
            return;
        }
        reading = true;
        reader.execute(() -> {
            try {
                JsonNode r = tool("byx-safe-tool", List.of("status"), READ);
                chain = r;
                chainError = null;
            } catch (SafeException e) {
                chainError = e.code;
            } finally {
                chainAt = clock.getAsLong();
                reading = false;
            }
        });
    }

    // ---- ações -----------------------------------------------------------------------------------------------------------------------------

    /** Envio de ETH de teste: valida, pede o Touch ID e deixa o QR pronto para o iPhone. */
    public synchronized void send(String to, String valueEth) throws SafeException {
        if (to == null || !ADDRESS.matcher(to).matches()) {
            throw new SafeException("BAD_ADDRESS");
        }
        if (valueEth == null || !AMOUNT.matcher(valueEth.replace(',', '.')).matches()) {
            throw new SafeException("BAD_AMOUNT");
        }
        BigDecimal eth = new BigDecimal(valueEth.replace(',', '.'));
        if (eth.signum() <= 0) {
            throw new SafeException("BAD_AMOUNT");
        }
        if (eth.compareTo(MAX_ETH) > 0) {
            throw new SafeException("OVER_LIMIT");
        }
        // saldo lido da rede: o Safe recusaria na hora de executar, depois do Touch ID e do Face ID — melhor dizer antes
        JsonNode c = chain;
        if (c != null && c.path("balanceEth").isTextual()) {
            try {
                if (eth.compareTo(new BigDecimal(c.path("balanceEth").asText())) > 0) {
                    throw new SafeException("OVER_BALANCE");
                }
            } catch (NumberFormatException ignored) {
                // leitura estranha: o Safe ainda recusa na simulação
            }
        }
        String wei = eth.movePointRight(18).toBigIntegerExact().toString();
        long g = begin("send", Step.TOUCH_ID);
        worker.execute(() -> runRequest(g, List.of("request", "--to", to, "--value", wei)));
    }

    /** Troca do iPhone dono (perda ou aparelho novo): lê o QR de pareamento do iPhone NOVO, pede o Touch ID e monta o pedido. */
    public synchronized void swapIphone() throws SafeException {
        long g = begin("swap", Step.PAIR_SCAN);
        worker.execute(() -> {
            try {
                String code = scan();
                JsonNode p = parse(code);
                if (!"pair".equals(p.path("kind").asText()) || !"B".equals(p.path("role").asText())) {
                    throw new SafeException(isSignature(p) ? "SIGNATURE_QR_NOT_PAIRING" : "NOT_A_PAIRING_QR");
                }
                if (!advance(g, Step.PAIR_SCAN, Step.TOUCH_ID)) {
                    return;
                }
                runRequest(g, List.of("swap-iphone", "--code", code));
            } catch (SafeException e) {
                fail(g, e.code);
            }
        });
    }

    /** O iPhone já mostra a resposta: abre a câmera, confere que é a assinatura DESTE pedido e envia. */
    public synchronized void scanResponse() throws SafeException {
        if (step != Step.SHOW_QR) {
            throw new SafeException("NOTHING_TO_SCAN");
        }
        long g = generation;
        String hash = request.path("hash").asText();
        step = Step.RESPONSE_SCAN;
        at = clock.getAsLong();
        worker.execute(() -> {
            try {
                String code = scan();
                JsonNode r = parse(code);
                if (!isSignature(r)) {
                    // o usuário mostrou outro QR (o de pareamento, por exemplo): volta a mostrar o pedido para tentar de novo
                    retry(g, switch (r.path("kind").asText()) {
                        case "pair" -> "PAIRING_QR_NOT_SIGNATURE";
                        case "sign" -> "REQUEST_QR_NOT_SIGNATURE"; // o próprio pedido do Mac (visto na tela do iPhone, na câmera dele)
                        case "owners" -> "OWNERS_QR_NOT_SIGNATURE";
                        default -> "NOT_A_SIGNATURE_QR";
                    });
                    return;
                }
                if (!hash.equalsIgnoreCase(r.path("hash").asText())) {
                    retry(g, "OTHER_REQUEST");
                    return;
                }
                if (!advance(g, Step.RESPONSE_SCAN, Step.SENDING)) {
                    return;
                }
                JsonNode done = tool("byx-safe-tool", List.of("exec", "--code", code), SEND);
                synchronized (this) {
                    if (generation == g) {
                        tx = done.path("tx").asText(null);
                        step = Step.DONE;
                        at = clock.getAsLong();
                    }
                }
                chainAt = 0;
                readSoon();
            } catch (SafeException e) {
                if (e.code.equals("TIMEOUT")) {
                    retry(g, "SCAN_TIMEOUT");
                } else {
                    fail(g, e.code);
                }
            }
        });
    }

    /** Cancela em qualquer etapa (o pedido assinado só pelo Mac não vale sozinho: o Safe exige 2). */
    public synchronized void cancel() {
        generation++;
        tools.cancel();
        step = Step.IDLE;
        kind = null;
        error = null;
        tx = null;
        request = null;
        at = clock.getAsLong();
    }

    public void close() {
        tools.cancel();
        worker.shutdownNow();
        reader.shutdownNow();
    }

    // ---- etapas ----------------------------------------------------------------------------------------------------------------------------

    private long begin(String k, Step first) throws SafeException {
        if (!tools.available()) {
            throw new SafeException("TOOLS_MISSING");
        }
        if (step != Step.IDLE && step != Step.DONE && step != Step.FAILED) {
            throw new SafeException("BUSY");
        }
        generation++;
        kind = k;
        step = first;
        error = null;
        tx = null;
        request = null;
        at = clock.getAsLong();
        return generation;
    }

    private void runRequest(long g, List<String> args) {
        try {
            JsonNode r = tool("byx-safe-tool", args, TOUCH_ID);
            if (!r.path("hash").isTextual() || !r.path("qr").path("bits").isTextual() || r.path("qr").path("n").asInt() <= 0) {
                throw new SafeException("TOOL_FAILED");
            }
            ObjectNode keep = r.deepCopy();
            keep.remove("request");
            synchronized (this) {
                if (generation != g || step != Step.TOUCH_ID) {
                    return;
                }
                request = keep;
                step = Step.SHOW_QR;
                at = clock.getAsLong();
            }
        } catch (SafeException e) {
            fail(g, e.code.equals("TIMEOUT") ? "TOUCH_ID_TIMEOUT" : e.code);
        }
    }

    private synchronized boolean advance(long g, Step from, Step to) {
        if (generation != g || step != from) {
            return false;
        }
        step = to;
        at = clock.getAsLong();
        return true;
    }

    private synchronized void retry(long g, String code) {
        if (generation == g && step == Step.RESPONSE_SCAN) {
            step = Step.SHOW_QR;
            error = code;
            at = clock.getAsLong();
        }
    }

    private synchronized void fail(long g, String code) {
        if (generation == g) {
            step = Step.FAILED;
            error = code;
            at = clock.getAsLong();
        }
    }

    private String scan() throws SafeException {
        SafeTools.Result r = run("byx-qr-scan", List.of(String.valueOf(SCAN.toSeconds() - 5)), SCAN);
        String out = r.stdout();
        if (r.exit() != 0 || out.isEmpty()) {
            throw new SafeException(errorOf(out, r.exit()));
        }
        // o Vision do macOS às vezes escreve um aviso ("E5RT encountered an STL exception…") no stdout, SEM quebra de linha, colado antes do
        // QR: vale o objeto JSON da última linha que tiver um, do primeiro "{" ao último "}"
        String[] lines = out.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i];
            int a = l.indexOf('{');
            int b = l.lastIndexOf('}');
            if (a >= 0 && b > a && b - a < 4096) {
                return l.substring(a, b + 1);
            }
        }
        keepForDiagnosis(out);
        throw new SafeException("NOT_A_SIGNATURE_QR");
    }

    /** O que a câmera leu, quando não deu para entender: só o texto do QR (público: pedido/assinatura, nunca chave), até 4 KB, para conferir depois. */
    private void keepForDiagnosis(String out) {
        try {
            Path f = home.resolve("last-unreadable-scan.txt");
            Files.writeString(f, out.length() > 4096 ? out.substring(0, 4096) : out);
            Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (java.io.IOException | UnsupportedOperationException ignored) {
            // diagnóstico é opcional
        }
    }

    private static boolean isSignature(JsonNode r) {
        String k = r.path("kind").asText();
        return k.equals("sig") || k.equals("papersig");
    }

    private JsonNode parse(String code) throws SafeException {
        try {
            JsonNode n = json.readTree(code);
            if (n != null && n.isObject()) {
                return n;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // cai abaixo
        }
        keepForDiagnosis(code);
        throw new SafeException("NOT_A_SIGNATURE_QR");
    }

    private JsonNode tool(String name, List<String> args, Duration timeout) throws SafeException {
        List<String> all = new ArrayList<>(args);
        all.add("--home");
        all.add(home.toString());
        SafeTools.Result r = run(name, all, timeout);
        JsonNode n;
        try {
            n = json.readTree(r.stdout().isEmpty() ? "{}" : r.stdout().substring(r.stdout().lastIndexOf('\n') + 1));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            n = null;
        }
        if (r.exit() != 0 || n == null || !n.isObject() || n.has("error")) {
            throw new SafeException(errorOf(n == null ? "" : n.toString(), r.exit()));
        }
        return n;
    }

    private SafeTools.Result run(String name, List<String> args, Duration timeout) throws SafeException {
        try {
            SafeTools.Result r = tools.run(name, args, timeout);
            if (r.exit() == -1) {
                throw new SafeException("TIMEOUT");
            }
            return r;
        } catch (java.io.IOException e) {
            throw new SafeException("TOOLS_MISSING");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SafeException("CANCELLED");
        }
    }

    /** Código de erro da ferramenta, só se for um código simples (nada de texto livre vindo de fora vai ao painel). */
    String errorOf(String out, int exit) {
        try {
            JsonNode n = json.readTree(out.isEmpty() ? "{}" : out);
            String e = n.path("error").asText("");
            if (CODE.matcher(e).matches()) {
                return e;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // cai no genérico
        }
        return exit == 0 ? "TOOL_FAILED" : "TOOL_FAILED";
    }
}
