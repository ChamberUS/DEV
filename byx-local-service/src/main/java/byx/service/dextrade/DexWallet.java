package byx.service.dextrade;

import java.math.BigInteger;
import java.util.function.LongSupplier;

/**
 * O que a carteira do bot SABE fazer, e nada mais (fase 4a na rede de teste; 4b-1 também na rede real, com a mesma lista):
 * <ul>
 *   <li>embrulhar ETH em WETH (só o contrato WETH da rede);</li>
 *   <li>aprovar o roteador da Uniswap no valor EXATO de cada troca (nunca outro contrato, nunca ilimitado);</li>
 *   <li>trocar WETH ↔ USDC na pool de 0,05%, com mínimo a receber (cotação − tolerância) e prazo, destino = a própria carteira;</li>
 *   <li>devolver tudo para o endereço de devolução fixo: primeiro desembrulha o WETH em ETH (corretoras podem não creditar WETH), depois envia o USDC e
 *   o ETH que sobra depois do gás;</li>
 *   <li>enviar 1 USDC de teste para esse mesmo endereço, antes de confiar nele.</li>
 * </ul>
 * Cada envio é simulado (eth_estimateGas reverte se a rede recusaria) antes de ser assinado.
 */
public final class DexWallet {
    public static final String SEL_BALANCE_OF = Evm.selector("balanceOf(address)");
    public static final String SEL_ALLOWANCE = Evm.selector("allowance(address,address)");
    public static final String SEL_APPROVE = Evm.selector("approve(address,uint256)");
    public static final String SEL_TRANSFER = Evm.selector("transfer(address,uint256)");
    public static final String SEL_DEPOSIT = Evm.selector("deposit()");
    public static final String SEL_WITHDRAW = Evm.selector("withdraw(uint256)");
    public static final String SEL_QUOTE = Evm.selector("quoteExactInputSingle((address,address,uint256,uint24,uint160))");
    public static final String SEL_EXACT_IN = Evm.selector("exactInputSingle((address,address,uint24,address,uint256,uint256,uint160))");
    public static final String SEL_MULTICALL = Evm.selector("multicall(uint256,bytes[])");
    public static final long DEADLINE_SECONDS = 120;
    static final long RECEIPT_WAIT_MS = 90_000;

    public static final class WalletException extends Exception {
        public final String code;
        public final String tx;

        public WalletException(String code) {
            this(code, null);
        }

        public WalletException(String code, String tx) {
            super(code);
            this.code = code;
            this.tx = tx;
        }
    }

    public record Balances(BigInteger eth, BigInteger weth, BigInteger usdc) {
    }

    /** Resultado de uma troca: quanto entrou e saiu de fato (diferença de saldo), mínimo exigido e as transações. */
    public record Swap(String side, BigInteger in, BigInteger out, BigInteger quoted, BigInteger minOut, String approveTx, String swapTx) {
    }

    private final DexRpc rpc;
    private final Evm.Key key;
    private final LongSupplier clock;
    private final Sleeper sleeper;

    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    public DexWallet(DexRpc rpc, Evm.Key key, LongSupplier clock, Sleeper sleeper) {
        this.rpc = rpc;
        this.key = key;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    public String address() {
        return key.address;
    }

    public DexNet net() {
        return rpc.net();
    }

    public Balances balances() throws DexRpc.RpcException {
        return new Balances(rpc.balance(key.address), token(rpc.net().weth), token(rpc.net().usdc));
    }

    private BigInteger token(String t) throws DexRpc.RpcException {
        return rpc.uintCall(t, "0x" + SEL_BALANCE_OF + Evm.word(key.address));
    }

    /** Cotação da Uniswap (QuoterV2, eth_call): quanto sai por {@code amountIn}. */
    public BigInteger quote(boolean buyWeth, BigInteger amountIn) throws DexRpc.RpcException {
        DexNet n = rpc.net();
        String in = buyWeth ? n.usdc : n.weth;
        String out = buyWeth ? n.weth : n.usdc;
        return rpc.uintCall(n.quoter, "0x" + SEL_QUOTE + Evm.word(in) + Evm.word(out) + Evm.word(amountIn) + Evm.word(BigInteger.valueOf(n.fee)) + Evm.word(BigInteger.ZERO));
    }

    /** Quanto vale {@code wei} de ETH/WETH em USDC (6 casas), pela cotação de venda da própria pool. */
    public BigInteger usdcValue(BigInteger wei) throws DexRpc.RpcException {
        return wei.signum() <= 0 ? BigInteger.ZERO : quote(false, wei);
    }

    public String wrap(BigInteger wei) throws WalletException {
        if (wei.signum() <= 0) {
            throw new WalletException("BAD_AMOUNT");
        }
        return send(rpc.net().weth, wei, "0x" + SEL_DEPOSIT);
    }

    /** buyWeth = gastar {@code amountIn} USDC comprando WETH; falso = vender {@code amountIn} WETH por USDC. */
    public Swap swap(boolean buyWeth, BigInteger amountIn) throws WalletException {
        DexNet n = rpc.net();
        String tokenIn = buyWeth ? n.usdc : n.weth;
        String tokenOut = buyWeth ? n.weth : n.usdc;
        try {
            if (amountIn.signum() <= 0 || amountIn.compareTo(token(tokenIn)) > 0) {
                throw new WalletException("NOT_ENOUGH_" + (buyWeth ? "USDC" : "WETH"));
            }
            BigInteger quoted = quote(buyWeth, amountIn);
            if (quoted.signum() <= 0) {
                throw new WalletException("NO_LIQUIDITY");
            }
            BigInteger minOut = quoted.multiply(BigInteger.valueOf(10_000 - n.slippageBps)).divide(BigInteger.valueOf(10_000));
            String approveTx = null;
            BigInteger allowance = rpc.uintCall(tokenIn, "0x" + SEL_ALLOWANCE + Evm.word(key.address) + Evm.word(n.router));
            if (allowance.compareTo(amountIn) < 0) {
                approveTx = send(tokenIn, BigInteger.ZERO, "0x" + SEL_APPROVE + Evm.word(n.router) + Evm.word(amountIn));
            }
            BigInteger before = token(tokenOut);
            long deadline = clock.getAsLong() / 1000 + DEADLINE_SECONDS;
            String swapTx = send(n.router, BigInteger.ZERO, swapCalldata(n, buyWeth, amountIn, minOut, key.address, deadline));
            BigInteger got = token(tokenOut).subtract(before);
            return new Swap(buyWeth ? "BUY" : "SELL", amountIn, got, quoted, minOut, approveTx, swapTx);
        } catch (DexRpc.RpcException e) {
            throw new WalletException(e.code);
        }
    }

    /** multicall(deadline, [exactInputSingle(tokenIn, tokenOut, fee, recipient = a carteira, amountIn, minOut, sem limite de preço)]). */
    static String swapCalldata(DexNet n, boolean buyWeth, BigInteger amountIn, BigInteger minOut, String recipient, long deadline) {
        String inner = SEL_EXACT_IN + Evm.word(buyWeth ? n.usdc : n.weth) + Evm.word(buyWeth ? n.weth : n.usdc) + Evm.word(BigInteger.valueOf(n.fee))
                + Evm.word(recipient) + Evm.word(amountIn) + Evm.word(minOut) + Evm.word(BigInteger.ZERO);
        int bytes = inner.length() / 2;
        int padded = (bytes + 31) / 32 * 32;
        return "0x" + SEL_MULTICALL + Evm.word(BigInteger.valueOf(deadline)) + Evm.word(BigInteger.valueOf(0x40)) + Evm.word(BigInteger.ONE)
                + Evm.word(BigInteger.valueOf(0x20)) + Evm.word(BigInteger.valueOf(bytes)) + inner + "00".repeat(padded - bytes);
    }

    private void checkReturn(String to) throws WalletException {
        if (to == null || !to.matches("0x[0-9a-fA-F]{40}") || to.equalsIgnoreCase(key.address)) {
            throw new WalletException("BAD_RETURN_ADDRESS");
        }
    }

    /** Envio de teste: {@code usdc} (6 casas) para o endereço de devolução. */
    public String testReturn(String to, BigInteger usdc) throws WalletException {
        checkReturn(to);
        try {
            if (usdc.signum() <= 0 || usdc.compareTo(token(rpc.net().usdc)) > 0) {
                throw new WalletException("NOT_ENOUGH_USDC");
            }
        } catch (DexRpc.RpcException e) {
            throw new WalletException(e.code);
        }
        return send(rpc.net().usdc, BigInteger.ZERO, "0x" + SEL_TRANSFER + Evm.word(to) + Evm.word(usdc));
    }

    /** Tudo para o endereço de devolução: o WETH vira ETH, depois vão o USDC e o ETH que sobra depois de pagar o gás deste último envio. */
    public java.util.List<String> returnAll(String to) throws WalletException {
        checkReturn(to);
        java.util.List<String> txs = new java.util.ArrayList<>();
        try {
            BigInteger w = token(rpc.net().weth);
            if (w.signum() > 0) {
                txs.add(send(rpc.net().weth, BigInteger.ZERO, "0x" + SEL_WITHDRAW + Evm.word(w)));
            }
            BigInteger u = token(rpc.net().usdc);
            if (u.signum() > 0) {
                txs.add(send(rpc.net().usdc, BigInteger.ZERO, "0x" + SEL_TRANSFER + Evm.word(to) + Evm.word(u)));
            }
            BigInteger bal = rpc.balance(key.address);
            BigInteger price = rpc.gasPrice().multiply(BigInteger.TWO);
            BigInteger gas = rpc.estimateGas(key.address, to, BigInteger.ONE, "0x").multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
            BigInteger value = bal.subtract(gas.multiply(price));
            if (value.signum() > 0) {
                txs.add(sendWith(to, value, "0x", gas, price));
            }
            return txs;
        } catch (DexRpc.RpcException e) {
            throw new WalletException(e.code);
        }
    }

    // ---- envio ------------------------------------------------------------------------------------------------------------------------------

    private String send(String to, BigInteger value, String data) throws WalletException {
        try {
            // eth_estimateGas falha (REVERTED) se a rede recusaria: nada é assinado nesse caso
            BigInteger gas = rpc.estimateGas(key.address, to, value, data).multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN);
            return sendWith(to, value, data, gas, rpc.gasPrice().multiply(BigInteger.TWO));
        } catch (DexRpc.RpcException e) {
            throw new WalletException(e.code.equals("REVERTED") ? "WOULD_REVERT" : e.code);
        }
    }

    private String sendWith(String to, BigInteger value, String data, BigInteger gas, BigInteger maxFee) throws WalletException {
        String tx;
        try {
            Evm.Tx t = new Evm.Tx(rpc.net().chainId, rpc.nonce(key.address), BigInteger.ZERO, maxFee, gas, to, value, Evm.unhex(data));
            tx = rpc.sendRaw(t.signed(key));
        } catch (DexRpc.RpcException e) {
            throw new WalletException(e.code);
        }
        long until = clock.getAsLong() + RECEIPT_WAIT_MS;
        while (clock.getAsLong() < until) {
            try {
                Boolean ok = rpc.receipt(tx);
                if (ok != null) {
                    if (!ok) {
                        throw new WalletException("REVERTED", tx);
                    }
                    return tx;
                }
            } catch (DexRpc.RpcException e) {
                // nó ocupado: tenta de novo até o prazo
            }
            try {
                sleeper.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new WalletException("INTERRUPTED", tx);
            }
        }
        throw new WalletException("NOT_CONFIRMED", tx);
    }
}
