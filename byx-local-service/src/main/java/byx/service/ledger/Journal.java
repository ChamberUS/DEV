package byx.service.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Diário do livro-razão: só ACRESCENTA, uma linha JSON por lançamento, cada uma encadeada à anterior por SHA-256. Ao abrir, o encadeamento e o saldo
 * corrente de cada (carteira, rede, ativo) são reconferidos do zero; qualquer linha alterada, removida ou fora de ordem deixa o diário BROKEN e nada mais é
 * gravado (o arquivo nunca é reescrito pelo serviço).
 */
final class Journal {
    static final String GENESIS = "0".repeat(64);

    /** kind: OPENING (primeiro saldo visto) ou CHANGE (o saldo na cadeia mudou desde a última leitura). Valores na menor unidade do ativo. */
    record Entry(long seq, long at, String watch, String net, String asset, String delta, String balance, String kind, String prev, String hash) {
        String key() {
            return Ledger.key(watch, net, asset);
        }
    }

    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, BigInteger> running = new HashMap<>();
    private boolean intact = true;
    private String head = GENESIS;

    Journal(Path file) {
        this.file = file;
        load();
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                Entry e = json.readValue(line, Entry.class);
                BigInteger before = running.getOrDefault(e.key(), BigInteger.ZERO);
                BigInteger after = before.add(new BigInteger(e.delta()));
                boolean ok = intact && e.seq() == entries.size() + 1L && head.equals(e.prev()) && hash(e).equals(e.hash()) && after.equals(new BigInteger(e.balance()));
                entries.add(e);
                if (!ok) {
                    intact = false;
                    continue;
                }
                running.put(e.key(), after);
                head = e.hash();
            }
        } catch (IOException | RuntimeException e) {
            intact = false;
        }
    }

    synchronized boolean intact() {
        return intact;
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized String head() {
        return head;
    }

    /** Último saldo registrado por chave (para retomar depois de reiniciar sem repetir lançamentos). */
    synchronized Map<String, BigInteger> balances() {
        return new HashMap<>(running);
    }

    synchronized List<Entry> recent(int n) {
        return new ArrayList<>(entries.subList(Math.max(0, entries.size() - n), entries.size()));
    }

    /** Registra o novo saldo observado; devolve null se o diário está BROKEN ou se nada mudou. */
    synchronized Entry record(long at, String watch, String net, String asset, BigInteger balance) throws IOException {
        if (!intact) {
            return null;
        }
        String key = Ledger.key(watch, net, asset);
        BigInteger before = running.get(key);
        if (before != null && before.equals(balance) || before == null && balance.signum() == 0) {
            return null; // nada mudou, ou ativo que nunca teve saldo (não polui o diário)
        }
        BigInteger delta = balance.subtract(before == null ? BigInteger.ZERO : before);
        Entry draft = new Entry(entries.size() + 1L, at, watch, net, asset, delta.toString(), balance.toString(), before == null ? "OPENING" : "CHANGE", head, null);
        Entry e = new Entry(draft.seq(), at, watch, net, asset, draft.delta(), draft.balance(), draft.kind(), head, hash(draft));
        Files.createDirectories(file.getParent());
        Files.write(file, (json.writeValueAsString(e) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                StandardOpenOption.DSYNC);
        entries.add(e);
        running.put(key, balance);
        head = e.hash();
        return e;
    }

    static String hash(Entry e) {
        String canonical = e.seq() + "|" + e.at() + "|" + e.watch() + "|" + e.net() + "|" + e.asset() + "|" + e.delta() + "|" + e.balance() + "|" + e.kind() + "|"
                + e.prev();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
