package byx.service.bot;

/** Onde a ordem do bot é executada: simulação (DEMO) ou a corretora (REAL). O livro-caixa ({@link PaperBroker}) é o mesmo nos dois. */
public interface Venue {
    record Exec(double qty, double price, double feeUsd) {
    }

    final class VenueException extends Exception {
        public final String code;

        public VenueException(String code) {
            super(code);
            this.code = code;
        }
    }

    Exec open(Market m, Side side, double qty, double bid, double ask) throws VenueException;

    Exec close(Market m, PaperBroker.Position p, double bid, double ask) throws VenueException;

    default boolean real() {
        return false;
    }

    /** REAL: põe o stop de proteção na corretora (vale com o app desligado). */
    default void protect(PaperBroker.Position p) throws VenueException {
    }

    /** REAL: o stop da corretora foi executado? Devolve a execução, ou null se ainda está aberto. */
    default Exec stopFill(PaperBroker.Position p) throws VenueException {
        return null;
    }

    /** Simulação: melhor preço do lado agressor + slippage, taxa de taker. */
    Venue PAPER = new Venue() {
        public Exec open(Market m, Side side, double qty, double bid, double ask) {
            double px = side == Side.LONG ? ask * (1 + PaperBroker.SLIPPAGE_BPS / 10_000) : bid * (1 - PaperBroker.SLIPPAGE_BPS / 10_000);
            return new Exec(qty, px, qty * px * PaperBroker.fee(m));
        }

        public Exec close(Market m, PaperBroker.Position p, double bid, double ask) {
            double px = p.side == Side.LONG ? bid * (1 - PaperBroker.SLIPPAGE_BPS / 10_000) : ask * (1 + PaperBroker.SLIPPAGE_BPS / 10_000);
            return new Exec(p.qty, px, p.qty * px * PaperBroker.fee(m));
        }
    };
}
