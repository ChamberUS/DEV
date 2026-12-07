package byx.service.ledger;

import byx.service.Log;
import byx.service.chain.Bech32;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Livro-razão interno, FASE 1: carteiras SÓ LEITURA. Guarda uma lista de endereços (nossos e da equipe, cada um no seu grupo), lê os saldos na cadeia
 * (Ethereum, Arbitrum, Base e a cadeia BYX) e registra no {@link Journal} cada mudança observada. Não existe chave, assinatura, envio ou saque aqui: é
 * impossível mover dinheiro por este pacote.
 */
public final class Ledger implements AutoCloseable {
    /** Saldo BYX (em ubyx) de um endereço, lido do nó da cadeia BYX. {@link #available()} falso quando o app não tem nó configurado. */
    public interface ByxBalances {
        boolean available();

        Optional<BigInteger> ubyx(String address);
    }

    /** Preço público em dólar (NaN se desconhecido). */
    public interface Prices {
        double eth();

        double btc();
    }

    public enum Group { TREASURY, BOT, TEAM }

    public enum Kind { EVM, BYX }

    public record Watch(String id, String label, Group group, Kind kind, String address) {
    }

    public static final class LedgerException extends Exception {
        public final String code;

        public LedgerException(String code) {
            super(code);
            this.code = code;
        }
    }

    static final int MAX_WATCHES = 10;
    static final long PERIOD_MS = 60_000;
    static final long MIN_MANUAL_MS = 15_000;
    static final String BYX_NET = "BYX";
    static final int BYX_DECIMALS = 6;
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{N} ._'-]{1,40}");
    private static final Pattern EVM_INPUT = Pattern.compile("0x[0-9a-fA-F]{40}");

    private final Path dir;
    private final EvmRpc rpc;
    private final ByxBalances byx;
    private final Prices prices;
    private final LongSupplier clock;
    private final Journal journal;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Watch> watches = new ArrayList<>();
    private final Map<String, BigInteger> balances = new LinkedHashMap<>();
    private final Map<EvmNet, String> netState = new EnumMap<>(EvmNet.class);
    private final Map<EvmNet, Long> netAt = new EnumMap<>(EvmNet.class);
    private String byxState = "IDLE";
    private long byxAt;
    private long refreshedAt;
    private long manualAt;
    private double eth = Double.NaN;
    private double btc = Double.NaN;
    private final Object refreshLock = new Object(); // uma rodada por vez (a periódica, a pedida e a de um endereço novo se enfileiram)
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "byx-ledger");
        t.setDaemon(true);
        return t;
    });

    public Ledger(Path dir, EvmRpc rpc, ByxBalances byx, Prices prices, LongSupplier clock) {
        this.dir = dir;
        this.rpc = rpc;
        this.byx = byx;
        this.prices = prices;
        this.clock = clock;
        this.journal = new Journal(dir.resolve("journal.jsonl"));
        balances.putAll(journal.balances());
        loadWatches();
    }

    /** Liga a leitura periódica (a cada minuto). */
    public void start() {
        worker.scheduleWithFixedDelay(this::refreshQuietly, 2, PERIOD_MS / 1000, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        worker.shutdownNow();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS); // uma rodada em andamento termina antes de fechar (nada é gravado depois)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String key(String watch, String net, String asset) {
        return watch + "|" + net + "|" + asset;
    }

    // ---- lista de endereços -------------------------------------------------------------------------------------------

    public synchronized Watch add(String label, String group, String address) throws LedgerException {
        String l = label == null ? "" : label.strip();
        if (!LABEL.matcher(l).matches()) {
            throw new LedgerException("BAD_LABEL");
        }
        Group g;
        try {
            g = Group.valueOf(group);
        } catch (RuntimeException e) {
            throw new LedgerException("BAD_GROUP");
        }
        String a = address == null ? "" : address.strip();
        Kind kind;
        if (EVM_INPUT.matcher(a).matches()) {
            kind = Kind.EVM;
            a = a.toLowerCase(Locale.ROOT);
        } else if (Bech32.isValidAddress(a)) {
            kind = Kind.BYX;
        } else {
            throw new LedgerException("BAD_ADDRESS");
        }
        for (Watch w : watches) {
            if (w.address().equals(a)) {
                throw new LedgerException("DUPLICATE");
            }
        }
        if (watches.size() >= MAX_WATCHES) {
            throw new LedgerException("LIMIT");
        }
        byte[] id = new byte[4];
        new SecureRandom().nextBytes(id);
        Watch w = new Watch(HexFormat.of().formatHex(id), l, g, kind, a);
        watches.add(w);
        saveWatches();
        worker.execute(this::refreshQuietly);
        return w;
    }

    public synchronized void remove(String id) throws LedgerException {
        if (!watches.removeIf(w -> w.id().equals(id))) {
            throw new LedgerException("NOT_FOUND");
        }
        saveWatches(); // o histórico do diário fica (nunca é apagado)
    }

    /** Pede uma leitura agora; ignorado se a última manual foi há menos de 15 s. */
    public void refreshSoon() {
        synchronized (this) {
            long now = clock.getAsLong();
            if (now - manualAt < MIN_MANUAL_MS) {
                return;
            }
            manualAt = now;
        }
        worker.execute(this::refreshQuietly);
    }

    private void loadWatches() {
        Path f = dir.resolve("watch.json");
        if (!Files.isRegularFile(f)) {
            return;
        }
        try {
            for (Watch w : json.readValue(f.toFile(), Watch[].class)) {
                if (w != null && w.id() != null && w.address() != null && w.kind() != null && w.group() != null && watches.size() < MAX_WATCHES) {
                    watches.add(w);
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.event("ledger", "watch_load_failed");
        }
    }

    private void saveWatches() {
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve("watch.json");
            Path tmp = dir.resolve("watch.json.tmp");
            Files.write(tmp, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(watches));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Log.event("ledger", "watch_save_failed");
        }
    }

    // ---- leitura ------------------------------------------------------------------------------------------------------

    private void refreshQuietly() {
        try {
            refresh();
        } catch (RuntimeException e) {
            Log.event("ledger", "refresh_failed");
        }
    }

    /** Uma rodada completa: cada rede EVM com endereços, a cadeia BYX e os preços. Nenhuma rede falha a outra. */
    void refresh() {
        synchronized (refreshLock) {
            List<Watch> list;
            synchronized (this) {
                list = List.copyOf(watches);
            }
            List<String> evm = list.stream().filter(w -> w.kind() == Kind.EVM).map(Watch::address).toList();
            for (EvmNet net : EvmNet.values()) {
                if (evm.isEmpty()) {
                    setNet(net, "IDLE");
                    continue;
                }
                try {
                    Map<String, Map<String, BigInteger>> got = rpc.balances(net, evm);
                    for (Watch w : list) {
                        Map<String, BigInteger> m = got.get(w.address());
                        if (w.kind() == Kind.EVM && m != null) {
                            for (var e : m.entrySet()) {
                                observe(w, net.name(), e.getKey(), e.getValue());
                            }
                        }
                    }
                    setNet(net, "OK");
                } catch (EvmRpc.RpcException e) {
                    setNet(net, e.code);
                }
            }
            List<Watch> byxWatches = list.stream().filter(w -> w.kind() == Kind.BYX).toList();
            String state;
            if (byxWatches.isEmpty()) {
                state = "IDLE";
            } else if (!byx.available()) {
                state = "UNAVAILABLE";
            } else {
                state = "OK";
                for (Watch w : byxWatches) {
                    Optional<BigInteger> v = byx.ubyx(w.address());
                    if (v.isEmpty()) {
                        state = "READ_FAILED";
                        continue;
                    }
                    observe(w, BYX_NET, "BYX", v.get());
                }
            }
            double e = prices.eth();
            double b = prices.btc();
            synchronized (this) {
                byxState = state;
                byxAt = clock.getAsLong();
                if (e > 0) {
                    eth = e;
                }
                if (b > 0) {
                    btc = b;
                }
                refreshedAt = clock.getAsLong();
            }
        }
    }

    private synchronized void setNet(EvmNet net, String state) {
        netState.put(net, state);
        netAt.put(net, clock.getAsLong());
    }

    private void observe(Watch w, String net, String asset, BigInteger value) {
        try {
            journal.record(clock.getAsLong(), w.id(), net, asset, value);
        } catch (IOException e) {
            Log.event("ledger", "journal_write_failed");
        }
        synchronized (this) {
            balances.put(key(w.id(), net, asset), value);
        }
    }

    // ---- leitura para o painel ------------------------------------------------------------------------------------------

    /** Resumo compacto (o quadro de resposta do IPC é de 8 KiB): só saldos diferentes de zero, valores já em unidades e em dólar. */
    public synchronized void status(ObjectNode out) {
        out.put("readOnly", true);
        out.put("refreshedAt", refreshedAt);
        out.put("maxWatches", MAX_WATCHES);
        ArrayNode nets = out.putArray("networks");
        for (EvmNet n : EvmNet.values()) {
            ObjectNode o = nets.addObject();
            o.put("id", n.name());
            o.put("name", n.label);
            o.put("state", netState.getOrDefault(n, "WAITING"));
            o.put("at", netAt.getOrDefault(n, 0L));
        }
        ObjectNode b = nets.addObject();
        b.put("id", BYX_NET);
        b.put("name", "BYX");
        b.put("state", byxState);
        b.put("at", byxAt);
        double total = 0;
        Map<Group, Double> perGroup = new EnumMap<>(Group.class);
        ArrayNode ws = out.putArray("watches");
        for (Watch w : watches) {
            ObjectNode o = ws.addObject();
            o.put("id", w.id());
            o.put("label", w.label());
            o.put("group", w.group().name());
            o.put("kind", w.kind().name());
            o.put("address", w.address());
            ArrayNode rows = o.putArray("balances");
            double usd = 0;
            boolean priced = true;
            String prefix = w.id() + "|";
            for (var e : balances.entrySet()) {
                if (!e.getKey().startsWith(prefix) || e.getValue().signum() == 0) {
                    continue;
                }
                String[] k = e.getKey().split("\\|");
                int decimals = decimals(k[1], k[2]);
                BigDecimal amount = new BigDecimal(e.getValue(), decimals);
                double v = usd(k[1], k[2], amount);
                ArrayNode r = rows.addArray();
                r.add(k[1]);
                r.add(k[2]);
                r.add(display(amount));
                if (Double.isNaN(v)) {
                    r.addNull();
                    priced = false;
                } else {
                    r.add(Math.round(v * 100) / 100.0);
                    usd += v;
                }
            }
            o.put("usd", Math.round(usd * 100) / 100.0);
            o.put("priced", priced);
            total += usd;
            perGroup.merge(w.group(), usd, Double::sum);
        }
        out.put("totalUsd", Math.round(total * 100) / 100.0);
        ObjectNode g = out.putObject("groups");
        for (Group gr : Group.values()) {
            g.put(gr.name(), Math.round(perGroup.getOrDefault(gr, 0.0) * 100) / 100.0);
        }
        ObjectNode p = out.putObject("prices");
        if (eth > 0) {
            p.put("ETH", eth);
        }
        if (btc > 0) {
            p.put("BTC", btc);
        }
        ObjectNode j = out.putObject("journal");
        j.put("entries", journal.size());
        j.put("integrity", journal.intact() ? "OK" : "BROKEN");
        j.put("head", journal.head().substring(0, 12));
    }

    /** Últimos lançamentos (mais novo primeiro), com o nome da carteira quando ela ainda está na lista. */
    public synchronized void history(ObjectNode out, int n) {
        ArrayNode rows = out.putArray("entries");
        List<Journal.Entry> recent = journal.recent(n);
        for (int i = recent.size() - 1; i >= 0; i--) {
            Journal.Entry e = recent.get(i);
            String label = watches.stream().filter(w -> w.id().equals(e.watch())).map(Watch::label).findFirst().orElse("Removed wallet");
            int d = decimals(e.net(), e.asset());
            ObjectNode o = rows.addObject();
            o.put("seq", e.seq());
            o.put("at", e.at());
            o.put("wallet", label);
            o.put("net", e.net());
            o.put("asset", e.asset());
            o.put("kind", e.kind());
            o.put("delta", display(new BigDecimal(new BigInteger(e.delta()), d)));
            o.put("balance", display(new BigDecimal(new BigInteger(e.balance()), d)));
        }
        out.put("integrity", journal.intact() ? "OK" : "BROKEN");
    }

    static int decimals(String net, String asset) {
        if (BYX_NET.equals(net)) {
            return BYX_DECIMALS;
        }
        if (EvmNet.NATIVE.symbol().equals(asset)) {
            return EvmNet.NATIVE.decimals();
        }
        try {
            for (EvmNet.Token t : EvmNet.valueOf(net).tokens) {
                if (t.symbol().equals(asset)) {
                    return t.decimals();
                }
            }
        } catch (IllegalArgumentException e) {
            return 0;
        }
        return 0;
    }

    private double usd(String net, String asset, BigDecimal amount) {
        EvmNet.Price kind = EvmNet.Price.NONE;
        if (!BYX_NET.equals(net)) {
            if (EvmNet.NATIVE.symbol().equals(asset)) {
                kind = EvmNet.Price.ETH;
            } else {
                for (EvmNet.Token t : EvmNet.valueOf(net).tokens) {
                    if (t.symbol().equals(asset)) {
                        kind = t.price();
                    }
                }
            }
        }
        return switch (kind) {
            case USD -> amount.doubleValue();
            case ETH -> eth > 0 ? amount.doubleValue() * eth : Double.NaN;
            case BTC -> btc > 0 ? amount.doubleValue() * btc : Double.NaN;
            case NONE -> Double.NaN;
        };
    }

    /** Até 8 casas, sem zeros à direita e sem notação científica. */
    static String display(BigDecimal v) {
        return v.setScale(Math.min(8, Math.max(0, v.scale())), RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }
}
