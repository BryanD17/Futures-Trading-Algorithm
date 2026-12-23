package com.topstep.trading.orderflow;

import java.time.Instant;
import java.util.Objects;

/** One executed trade. {@code aggressor} is the side that crossed the spread; UNKNOWN adds volume but no delta. */
public record TradePrint(Instant time, double price, long size, Aggressor aggressor) {

    public enum Aggressor { BUY, SELL, UNKNOWN }

    public TradePrint {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(aggressor, "aggressor");
        if (!Double.isFinite(price)) throw new IllegalArgumentException("price " + price);
        if (size <= 0) throw new IllegalArgumentException("size " + size);
    }

    long signedSize() {
        return switch (aggressor) {
            case BUY -> size;
            case SELL -> -size;
            case UNKNOWN -> 0;
        };
    }
}
