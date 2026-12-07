package byx.service.bot;

/** Vela fechada (ou em formação) do bot. openMs é o início do intervalo em UTC. */
public record Bar(long openMs, double open, double high, double low, double close, double volume) {
}
