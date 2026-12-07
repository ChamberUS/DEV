package byx.service.bot;

public enum Side {
    LONG, SHORT;

    double sign() {
        return this == LONG ? 1 : -1;
    }
}
