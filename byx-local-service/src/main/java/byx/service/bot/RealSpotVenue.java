package byx.service.bot;

import byx.service.trade.BinanceSpot;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Execução REAL na Binance Spot (ETHUSDT, só compra e vende o que comprou). Toda compra ganha na hora um STOP_LOSS_LIMIT na corretora, que
 * protege a posição mesmo com o app/serviço desligado. Saída por alvo/tendência/usuário: cancela o stop e vende a mercado; se o stop já tinha
 * sido executado, devolve a execução dele (nunca vende duas vezes).
 */
public final class RealSpotVenue implements Venue {
    /** Preço-limite do stop: até 0,5% abaixo do disparo, para executar mesmo em queda rápida. */
    static final double STOP_LIMIT_SLACK = 0.005;
    /** Taxa estimada quando a Binance cobra em BNB (desconto de 25% sobre 0,1%). */
    static final double BNB_FEE_ESTIMATE = 0.00075;

    private final BinanceSpot spot;
    private final BinanceSpot.Filters filters;
    private final AtomicLong seq = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L);

    public RealSpotVenue(BinanceSpot spot, BinanceSpot.Filters filters) {
        this.spot = spot;
        this.filters = filters;
    }

    public BinanceSpot.Filters filters() {
        return filters;
    }

    @Override
    public boolean real() {
        return true;
    }

    private String id(String kind) {
        return "byxpilot-" + kind + "-" + seq.incrementAndGet();
    }

    @Override
    public Exec open(Market m, Side side, double qty, double bid, double ask) throws VenueException {
        if (m != Market.SPOT || side != Side.LONG) {
            throw new VenueException("SPOT_LONG_ONLY");
        }
        if (qty * ask < filters.minNotional()) {
            throw new VenueException("BELOW_MIN_NOTIONAL");
        }
        try {
            BinanceSpot.Order o = spot.marketBuy(qty, filters, id("buy"));
            if (o.executedQty() <= 0) {
                throw new VenueException("NOT_FILLED");
            }
            double px = o.avgPrice();
            double netQty = o.executedQty() - o.commissionEth(); // taxa em ETH sai da quantidade recebida
            return new Exec(netQty, px, fee(o, px));
        } catch (BinanceSpot.SpotException e) {
            throw new VenueException(e.code);
        }
    }

    @Override
    public void protect(PaperBroker.Position p) throws VenueException {
        try {
            if (p.stopOrderId > 0) {
                BinanceSpot.Order c = spot.cancel(p.stopOrderId);
                if (c.executedQty() > 0) {
                    throw new VenueException("STOP_PARTIALLY_FILLED");
                }
                p.stopOrderId = 0;
            }
            BinanceSpot.Order o = spot.stopLossSell(p.qty, p.stop, p.stop * (1 - STOP_LIMIT_SLACK), filters, id("stop"));
            p.stopOrderId = o.orderId();
        } catch (BinanceSpot.SpotException e) {
            throw new VenueException(e.code);
        }
    }

    @Override
    public Exec stopFill(PaperBroker.Position p) throws VenueException {
        if (p.stopOrderId <= 0) {
            return null;
        }
        try {
            BinanceSpot.Order o = spot.query(p.stopOrderId);
            if (!"FILLED".equals(o.status())) {
                return null;
            }
            double px = o.avgPrice();
            return new Exec(o.executedQty(), px, fee(o, px));
        } catch (BinanceSpot.SpotException e) {
            throw new VenueException(e.code);
        }
    }

    @Override
    public Exec close(Market m, PaperBroker.Position p, double bid, double ask) throws VenueException {
        try {
            double remaining = p.qty;
            Exec stopped = null;
            if (p.stopOrderId > 0) {
                BinanceSpot.Order c;
                try {
                    c = spot.cancel(p.stopOrderId);
                } catch (BinanceSpot.SpotException e) {
                    c = spot.query(p.stopOrderId); // já executado/cancelado: a consulta diz o que aconteceu
                }
                p.stopOrderId = 0;
                if (c.executedQty() > 0) {
                    double px = c.avgPrice();
                    stopped = new Exec(c.executedQty(), px, fee(c, px));
                    remaining -= c.executedQty();
                }
            }
            double sellable = Math.floor(remaining / filters.stepSize() + 1e-9) * filters.stepSize();
            if (sellable < filters.minQty() || sellable * bid < filters.minNotional()) {
                if (stopped != null) {
                    return stopped;
                }
                throw new VenueException("BELOW_MIN_NOTIONAL");
            }
            BinanceSpot.Order o = spot.marketSell(sellable, filters, id("sell"));
            double px = o.avgPrice();
            Exec sold = new Exec(o.executedQty(), px, fee(o, px));
            if (stopped == null) {
                return sold;
            }
            double q = stopped.qty() + sold.qty();
            return new Exec(q, (stopped.qty() * stopped.price() + sold.qty() * sold.price()) / q, stopped.feeUsd() + sold.feeUsd());
        } catch (BinanceSpot.SpotException e) {
            throw new VenueException(e.code);
        }
    }

    private static double fee(BinanceSpot.Order o, double px) {
        double usd = o.commissionUsdt() + o.commissionEth() * px;
        if (o.commissionOther() > 0) {
            usd += o.quoteQty() * BNB_FEE_ESTIMATE;
        }
        return usd;
    }
}
