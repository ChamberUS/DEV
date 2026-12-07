package byx.service.bot;

/** Onde o bot opera. SPOT só compra (vende o que comprou); FUTURES é USDⓈ-M perpétuo com alavancagem fixa 1x, comprado ou vendido. */
public enum Market {
    SPOT, FUTURES;

    boolean allows(Side side) {
        return this == FUTURES || side == Side.LONG;
    }
}
