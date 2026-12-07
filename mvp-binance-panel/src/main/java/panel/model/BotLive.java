package panel.model;

import java.util.List;

/**
 * Retrato de um bot como o serviço local o descreve (status de {@code bot.status}), já sem JSON: o Desk e a área de Bots só leem isto.
 * Códigos (estado, razão, evento) seguem como o serviço manda; a tradução para frases fica em {@code panel.ui.trader.BotTexts}.
 */
public record BotLive(String id, String name, String mode, boolean running, String state, String regime, String reason, String entryGate,
        String pendingSide, long pendingUntilMs, String hypeLevel, double equity, double startBalance, double pnl, double pnlPct, int trades, int wins,
        double maxDrawdownPct, double price, List<Position> positions, List<Event> events, List<Fill> fills, long nowMs, double tradeUsd, String pace,
        double dayPnl, double drawdownPct, double exposure) {

    public record Position(String market, String side, double qty, double entry, double stop, double target, double unrealized, long openedMs) {
    }

    /** kind: STATE, BAR, SETUP, WAIT, OPEN, CLOSE, HYPE. price/pnl podem ser NaN. */
    public record Event(long timeMs, String kind, String code, String side, String market, double price, double pnl) {
    }

    /** action: OPEN, CLOSE, FUNDING. */
    public record Fill(long timeMs, String market, String action, String side, double qty, double price, double fee, double pnl, String reason) {
    }

    public BotLive {
        positions = List.copyOf(positions);
        events = List.copyOf(events);
        fills = List.copyOf(fills);
    }

    /** ACTIVE: tendência + faixa (só DEMO); SELECTIVE: só tendência. */
    public boolean active() {
        return "ACTIVE".equals(pace);
    }

    public Position position() {
        return positions.isEmpty() ? null : positions.getFirst();
    }

    public double winRate() {
        return trades == 0 ? Double.NaN : 100.0 * wins / trades;
    }
}
