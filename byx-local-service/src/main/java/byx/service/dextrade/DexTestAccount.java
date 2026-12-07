package byx.service.dextrade;

import byx.service.secrets.SecretBytes;
import byx.service.secrets.SecretStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Carteira do bot na DEX, UMA por rede ({@link DexNet}): fase 4a na rede de teste, 4b-1 na rede real (operação manual). A chave nasce aqui
 * (SecureRandom), vai para o Keychain do serviço com o id da rede e nunca sai; o painel vê só o endereço, os saldos e o diário. Uma ação por vez, em
 * segundo plano (cada envio espera a confirmação da rede); o painel acompanha pelo status. Tetos por ação vêm da rede; na rede real também em dólar
 * (cotação da própria pool) e com teto para o total na carteira. Na rede real, mudar o endereço de devolução pede Touch ID.
 */
public final class DexTestAccount {
    /** Envio de teste para o endereço de devolução: 1 USDC. */
    public static final BigInteger TEST_RETURN_USDC = BigInteger.valueOf(1_000_000);
    static final Pattern AMOUNT = Pattern.compile("[0-9]{1,6}(\\.[0-9]{1,18})?");
    static final Pattern ADDRESS = Pattern.compile("0x[0-9a-fA-F]{40}");
    static final int JOURNAL = 20;
    static final long BALANCE_TTL_MS = 15_000;

    public static final class DexException extends Exception {
        public final String code;

        public DexException(String code) {
            super(code);
            this.code = code;
        }
    }

    public interface WalletFactory {
        DexWallet open(Evm.Key key);
    }

    private final DexNet net;
    private final DexConfirm confirm;
    private final SecretStore store;
    private final WalletFactory factory;
    private final Path stateFile;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService worker;

    private DexWallet wallet;
    private String keyError;
    private String returnAddress;
    private boolean returnTested;
    private final ArrayNode journal = json.createArrayNode();
    private String job; // ação em andamento
    private long jobAt;
    private volatile ObjectNode balances;
    private volatile String balanceError;
    private volatile long balancesAt;
    private volatile boolean reading;

    public DexTestAccount(DexNet net, DexConfirm confirm, SecretStore store, WalletFactory factory, Path stateFile, LongSupplier clock) {
        this.net = net;
        this.confirm = confirm;
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "byx-dex-" + net.wire);
            t.setDaemon(true);
            return t;
        });
        this.store = store;
        this.factory = factory;
        this.stateFile = stateFile;
        this.clock = clock;
        load();
    }

    // ---- chave -------------------------------------------------------------------------------------------------------------------------------

    private synchronized DexWallet wallet() {
        if (wallet == null && keyError == null) {
            try {
                Optional<SecretBytes> k = store.read(net.key);
                if (k.isPresent()) {
                    try (SecretBytes b = k.get()) {
                        byte[] raw = b.copyBytes();
                        wallet = factory.open(new Evm.Key(raw));
                        java.util.Arrays.fill(raw, (byte) 0);
                    }
                }
            } catch (Exception e) {
                keyError = "KEYCHAIN_UNAVAILABLE";
            }
        }
        return wallet;
    }

    /** Cria a carteira do bot (uma só): 32 bytes aleatórios válidos na curva, gravados no Keychain do serviço. */
    public synchronized void create() throws DexException {
        keyError = null;
        if (wallet() != null) {
            throw new DexException("ALREADY_CREATED");
        }
        if (keyError != null) {
            throw new DexException(keyError);
        }
        SecureRandom rnd = new SecureRandom();
        byte[] raw = new byte[32];
        Evm.Key key = null;
        while (key == null) {
            rnd.nextBytes(raw);
            try {
                key = new Evm.Key(raw);
            } catch (IllegalArgumentException e) {
                // fora da curva (probabilidade desprezível): sorteia de novo
            }
        }
        try (SecretBytes b = SecretBytes.copyOf(raw)) {
            store.write(net.key, b);
        } catch (Exception e) {
            throw new DexException("KEYCHAIN_UNAVAILABLE");
        } finally {
            java.util.Arrays.fill(raw, (byte) 0);
        }
        wallet = factory.open(key);
        note("CREATE", null, null, null, null);
    }

    // ---- ações (em segundo plano) -------------------------------------------------------------------------------------------------------------

    /** Na rede real, só depois do Touch ID (em segundo plano: o painel vê o passo "SET_RETURN" até o dono confirmar ou desistir). */
    public synchronized void setReturn(String address) throws DexException {
        if (address == null || !ADDRESS.matcher(address).matches()) {
            throw new DexException("BAD_RETURN_ADDRESS");
        }
        DexWallet w = wallet();
        if (w != null && w.address().equalsIgnoreCase(address)) {
            throw new DexException("BAD_RETURN_ADDRESS");
        }
        String a = address.toLowerCase(java.util.Locale.ROOT);
        if (!net.real) {
            returnAddress = a;
            note("SET_RETURN", null, returnAddress, null, null);
            return;
        }
        if (job != null) {
            throw new DexException("BUSY");
        }
        job = "SET_RETURN";
        jobAt = clock.getAsLong();
        worker.execute(() -> {
            try {
                confirm.confirm("devolução da carteira REAL para " + a.substring(0, 8) + "..." + a.substring(36));
                synchronized (this) {
                    returnAddress = a;
                    returnTested = false;
                }
                note("SET_RETURN", null, a, null, null);
            } catch (DexException e) {
                note("SET_RETURN", null, a, null, null).put("error", e.code);
            } catch (RuntimeException e) {
                note("SET_RETURN", null, null, null, null).put("error", "INTERNAL");
            } finally {
                synchronized (this) {
                    job = null;
                }
            }
        });
    }

    /** 1 USDC para o endereço de devolução, para conferir que ele recebe antes de mandar o resto. */
    public synchronized void testReturn() throws DexException {
        DexWallet w = ready();
        if (returnAddress == null) {
            throw new DexException("NO_RETURN_ADDRESS");
        }
        String to = returnAddress;
        start("TEST_RETURN", () -> {
            String tx = w.testReturn(to, TEST_RETURN_USDC);
            synchronized (this) {
                if (to.equals(returnAddress)) {
                    returnTested = true;
                }
            }
            note("TEST_RETURN", fmt(TEST_RETURN_USDC, 6) + " USDC", to, tx, null);
        });
    }

    /** Rede real: teto em dólar desta ação e do total na carteira, pela cotação da pool agora. Na rede de teste não faz nada. */
    private void dollarLimits(DexWallet w, BigInteger usdcIn, BigInteger wethIn) throws DexWallet.WalletException {
        if (!net.real) {
            return;
        }
        try {
            BigInteger action = usdcIn.add(w.usdcValue(wethIn));
            if (new BigDecimal(action).movePointLeft(6).compareTo(net.maxUsdPerAction) > 0) {
                throw new DexWallet.WalletException("OVER_LIMIT_USD");
            }
            DexWallet.Balances b = w.balances();
            BigInteger total = b.usdc().add(w.usdcValue(b.eth().add(b.weth())));
            if (new BigDecimal(total).movePointLeft(6).compareTo(net.maxWalletUsd) > 0) {
                throw new DexWallet.WalletException("OVER_BUDGET");
            }
        } catch (DexRpc.RpcException e) {
            throw new DexWallet.WalletException(e.code);
        }
    }

    public synchronized void wrap(String eth) throws DexException {
        BigInteger wei = amount(eth, net.maxWrap, 18);
        DexWallet w = ready();
        start("WRAP", () -> {
            dollarLimits(w, BigInteger.ZERO, wei);
            String tx = w.wrap(wei);
            note("WRAP", fmt(wei, 18) + " ETH", fmt(wei, 18) + " WETH", tx, null);
        });
    }

    /** side BUY = gastar USDC comprando WETH; SELL = vender WETH por USDC. */
    public synchronized void trade(String side, String amount) throws DexException {
        boolean buy = switch (side == null ? "" : side) {
            case "BUY" -> true;
            case "SELL" -> false;
            default -> throw new DexException("BAD_SIDE");
        };
        BigInteger in = buy ? amount(amount, net.maxUsdc, 6) : amount(amount, net.maxWeth, 18);
        DexWallet w = ready();
        start(side, () -> {
            dollarLimits(w, buy ? in : BigInteger.ZERO, buy ? BigInteger.ZERO : in);
            DexWallet.Swap s = w.swap(buy, in);
            ObjectNode e = note(side, fmt(s.in(), buy ? 6 : 18) + (buy ? " USDC" : " WETH"), fmt(s.out(), buy ? 18 : 6) + (buy ? " WETH" : " USDC"), s.swapTx(), s.approveTx());
            e.put("quoted", fmt(s.quoted(), buy ? 18 : 6));
            e.put("minOut", fmt(s.minOut(), buy ? 18 : 6));
        });
    }

    public synchronized void returnAll() throws DexException {
        DexWallet w = ready();
        if (returnAddress == null) {
            throw new DexException("NO_RETURN_ADDRESS");
        }
        if (net.real && !returnTested) {
            // rede real: só depois que o envio de teste de 1 USDC chegou a este endereço
            throw new DexException("RETURN_NOT_TESTED");
        }
        String to = returnAddress;
        start("RETURN", () -> {
            java.util.List<String> txs = w.returnAll(to);
            ObjectNode e = note("RETURN", null, to, txs.isEmpty() ? null : txs.get(txs.size() - 1), null);
            e.put("txCount", txs.size());
        });
    }

    private interface Action {
        void run() throws DexWallet.WalletException;
    }

    private DexWallet ready() throws DexException {
        DexWallet w = wallet();
        if (w == null) {
            throw new DexException(keyError != null ? keyError : "NO_WALLET");
        }
        if (job != null) {
            throw new DexException("BUSY");
        }
        return w;
    }

    private void start(String kind, Action a) {
        job = kind;
        jobAt = clock.getAsLong();
        worker.execute(() -> {
            try {
                a.run();
            } catch (DexWallet.WalletException e) {
                ObjectNode n = note(kind, null, null, e.tx, null);
                n.put("error", e.code);
            } catch (RuntimeException e) {
                note(kind, null, null, null, null).put("error", "INTERNAL");
            } finally {
                synchronized (this) {
                    job = null;
                }
                balancesAt = 0;
                readSoon();
            }
        });
    }

    static BigInteger amount(String s, BigDecimal max, int decimals) throws DexException {
        if (s == null || !AMOUNT.matcher(s.replace(',', '.')).matches()) {
            throw new DexException("BAD_AMOUNT");
        }
        BigDecimal v = new BigDecimal(s.replace(',', '.'));
        if (v.signum() <= 0 || v.scale() > decimals) {
            throw new DexException("BAD_AMOUNT");
        }
        if (v.compareTo(max) > 0) {
            throw new DexException("OVER_LIMIT");
        }
        return v.movePointRight(decimals).toBigIntegerExact();
    }

    static String fmt(BigInteger v, int decimals) {
        return v == null ? "0" : new BigDecimal(v).movePointLeft(decimals).stripTrailingZeros().toPlainString();
    }

    // ---- leitura -----------------------------------------------------------------------------------------------------------------------------

    public void status(ObjectNode out) {
        DexWallet w = wallet();
        out.put("net", net.wire);
        out.put("real", net.real);
        out.put("network", net.label);
        out.put("chainId", net.chainId);
        ObjectNode limits = out.putObject("limits");
        limits.put("usdc", net.maxUsdc.toPlainString());
        limits.put("weth", net.maxWeth.toPlainString());
        limits.put("wrapEth", net.maxWrap.toPlainString());
        limits.put("slippageBps", net.slippageBps);
        if (net.maxUsdPerAction != null) {
            limits.put("usdPerAction", net.maxUsdPerAction.toPlainString());
            limits.put("walletUsd", net.maxWalletUsd.toPlainString());
        }
        synchronized (this) {
            if (keyError != null) {
                out.put("keyError", keyError);
            }
            out.put("created", w != null);
            if (w != null) {
                out.put("address", w.address());
            }
            if (returnAddress != null) {
                out.put("returnAddress", returnAddress);
                out.put("returnTested", returnTested);
            }
            if (job != null) {
                out.put("job", job);
                out.put("jobAt", jobAt);
            }
            out.set("journal", journal.deepCopy());
        }
        if (w != null && clock.getAsLong() - balancesAt > BALANCE_TTL_MS) {
            readSoon();
        }
        ObjectNode b = balances;
        if (b != null) {
            out.set("balances", b);
        }
        if (balanceError != null) {
            out.put("balanceError", balanceError);
        }
    }

    private void readSoon() {
        DexWallet w = wallet();
        if (w == null || reading) {
            return;
        }
        reading = true;
        Thread.ofVirtual().start(() -> {
            try {
                DexWallet.Balances b = w.balances();
                ObjectNode o = json.createObjectNode();
                o.put("eth", fmt(b.eth(), 18));
                o.put("weth", fmt(b.weth(), 18));
                o.put("usdc", fmt(b.usdc(), 6));
                try {
                    // preço da pool agora (0,001 WETH → USDC), para o painel mostrar quanto a pool de teste está pagando
                    o.put("poolUsdcPerWeth", fmt(w.quote(false, new BigInteger("1000000000000000")).multiply(BigInteger.valueOf(1000)), 6));
                } catch (DexRpc.RpcException e) {
                    o.put("poolError", e.code);
                }
                balances = o;
                balanceError = null;
            } catch (DexRpc.RpcException e) {
                balanceError = e.code;
            } finally {
                balancesAt = clock.getAsLong();
                reading = false;
            }
        });
    }

    // ---- diário e estado ----------------------------------------------------------------------------------------------------------------------

    private synchronized ObjectNode note(String kind, String in, String out, String tx, String approveTx) {
        ObjectNode e = json.createObjectNode();
        e.put("at", clock.getAsLong());
        e.put("kind", kind);
        if (in != null) e.put("in", in);
        if (out != null) e.put("out", out);
        if (tx != null) e.put("tx", tx);
        if (approveTx != null) e.put("approveTx", approveTx);
        journal.insert(0, e);
        while (journal.size() > JOURNAL) {
            journal.remove(journal.size() - 1);
        }
        save();
        return e;
    }

    private void load() {
        try {
            if (Files.exists(stateFile)) {
                JsonNode s = json.readTree(stateFile.toFile());
                String r = s.path("returnAddress").asText(null);
                returnAddress = r != null && ADDRESS.matcher(r).matches() ? r : null;
                returnTested = returnAddress != null && s.path("returnTested").asBoolean(false);
                for (JsonNode e : s.path("journal")) {
                    if (journal.size() < JOURNAL) journal.add(e);
                }
            }
        } catch (Exception e) {
            byx.service.Log.event("dex_" + net.wire, "state_unreadable");
        }
    }

    private synchronized void save() {
        try {
            Files.createDirectories(stateFile.getParent());
            ObjectNode s = json.createObjectNode();
            if (returnAddress != null) {
                s.put("returnAddress", returnAddress);
                s.put("returnTested", returnTested);
            }
            s.set("journal", journal);
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.write(tmp, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(s));
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            byx.service.Log.event("dex_" + net.wire, "state_not_saved");
        }
    }

    public void close() {
        worker.shutdownNow();
    }
}
