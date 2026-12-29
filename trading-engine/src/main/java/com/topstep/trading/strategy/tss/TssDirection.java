package com.topstep.trading.strategy.tss;

/** How a leg picks its side ({@code tss.direction}). */
public enum TssDirection {
    /** sign(close of the leg's first 5-minute candle - open of the window's first 5-minute candle); decided at that close. */
    WINDOW_TREND(1),
    /** The first two 5-minute candles of the leg close the same way; decided at the second close. A doji counts as neither. */
    TWO_CANDLE(2);

    /** How many 5-minute candles of the leg the decision needs. */
    public final int candles;

    TssDirection(int candles) { this.candles = candles; }
}
