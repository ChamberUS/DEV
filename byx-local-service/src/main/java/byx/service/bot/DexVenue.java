package byx.service.bot;

import byx.service.dex.ArbitrumQuoter;
import byx.service.ledger.EvmRpc;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.function.LongSupplier;

/**
 * DEMO executado na Uniswap da Arbitrum: o Spot compra e vende pelo preço que a DEX REALMENTE daria agora (cotação do QuoterV2, já com a taxa de
 * 0,05% do pool e o impacto do tamanho da ordem) e paga o gás estimado. Nada é enviado: é simulação com preço real. Futuros continuam simulados
 * pela Binance. Cada execução é comparada com o preço da Binance no mesmo instante (fase 3: "resultado comparável, gás medido").
 */
final class DexVenue implements Venue {
    /** Gás além do que o quoter mede (roteador, aprovação já feita) e margem para a parte de dados da L1. Estimativa conservadora. */
    static final long SWAP_OVERHEAD_GAS = 60_000;
    static final double L1_MARGIN = 1.5;

    private final ArbitrumQuoter quoter;
    private final LongSupplier clock;
    private int fills;
    private int fallbacks;
    private double sumDiffBps;
    private double gasUsd;
    private long lastAt;
    private String lastSide;
    private double lastDex = Double.NaN;
    private double lastRef = Double.NaN;
    private double lastDiffBps = Double.NaN;
    private double lastGasUsd = Double.NaN;
    private String lastError;

    DexVenue(ArbitrumQuoter quoter, LongSupplier clock) {
        this.quoter = quoter;
        this.clock = clock;
    }

    @Override
    public Exec open(Market m, Side side, double qty, double bid, double ask) throws VenueException {
        if (m != Market.SPOT || side != Side.LONG) {
            return PAPER.open(m, side, qty, bid, ask);
        }
        double usd = qty * ask;
        BigInteger in = BigDecimal.valueOf(usd).movePointRight(6).toBigInteger();
        ArbitrumQuoter.Quote q;
        try {
            q = quoter.quote(true, in);
        } catch (EvmRpc.RpcException e) {
            note(e.code);
            throw new VenueException("DEX_" + e.code);
        }
        double weth = new BigDecimal(q.amountOut()).movePointLeft(18).doubleValue();
        double spent = new BigDecimal(in).movePointLeft(6).doubleValue();
        double px = spent / weth;
        double gas = gasUsd(q, ask);
        record("BUY", px, ask, (px / ask - 1) * 10_000, gas);
        return new Exec(weth, px, gas);
    }

    @Override
    public Exec close(Market m, PaperBroker.Position p, double bid, double ask) throws VenueException {
        if (m != Market.SPOT || p.side != Side.LONG) {
            return PAPER.close(m, p, bid, ask);
        }
        BigInteger in = BigDecimal.valueOf(p.qty).movePointRight(18).toBigInteger();
        try {
            ArbitrumQuoter.Quote q = quoter.quote(false, in);
            double usdc = new BigDecimal(q.amountOut()).movePointLeft(6).doubleValue();
            double qty = new BigDecimal(in).movePointLeft(18).doubleValue();
            double px = usdc / qty;
            double gas = gasUsd(q, bid);
            record("SELL", px, bid, (bid / px - 1) * 10_000, gas);
            return new Exec(qty, px, gas);
        } catch (EvmRpc.RpcException e) {
            // uma saída (stop, alvo) nunca fica presa por falta de cotação: sai pelo preço simulado da Binance e conta como fallback
            note(e.code);
            synchronized (this) {
                fallbacks++;
            }
            return PAPER.close(m, p, bid, ask);
        }
    }

    /** (gás do quoter + sobra da troca) × preço do gás × margem da L1, em ETH, vezes o preço do ETH. */
    static double gasUsd(ArbitrumQuoter.Quote q, double ethUsd) {
        double eth = new BigDecimal(q.gasPriceWei()).movePointLeft(18).doubleValue() * (q.gasEstimate() + SWAP_OVERHEAD_GAS) * L1_MARGIN;
        return eth * ethUsd;
    }

    private synchronized void record(String side, double dex, double ref, double diffBps, double gas) {
        fills++;
        sumDiffBps += diffBps;
        gasUsd += gas;
        lastAt = clock.getAsLong();
        lastSide = side;
        lastDex = dex;
        lastRef = ref;
        lastDiffBps = diffBps;
        lastGasUsd = gas;
        lastError = null;
    }

    private synchronized void note(String code) {
        lastError = code;
    }

    /** Para o painel: quantas execuções na DEX, diferença média contra a Binance (positivo = pior que a Binance), gás total e a última. */
    synchronized void status(ObjectNode o) {
        o.put("network", "ARBITRUM");
        o.put("dex", "Uniswap V3 WETH/USDC 0.05%");
        o.put("fills", fills);
        o.put("fallbacks", fallbacks);
        o.put("avgDiffBps", fills == 0 ? 0 : Math.round(sumDiffBps / fills * 10) / 10.0);
        o.put("gasUsd", Math.round(gasUsd * 10_000) / 10_000.0);
        if (lastAt > 0) {
            ObjectNode l = o.putObject("last");
            l.put("at", lastAt);
            l.put("side", lastSide);
            l.put("dexPrice", Math.round(lastDex * 100) / 100.0);
            l.put("binancePrice", Math.round(lastRef * 100) / 100.0);
            l.put("diffBps", Math.round(lastDiffBps * 10) / 10.0);
            l.put("gasUsd", Math.round(lastGasUsd * 10_000) / 10_000.0);
        }
        if (lastError != null) {
            o.put("lastError", lastError);
        }
    }
}
