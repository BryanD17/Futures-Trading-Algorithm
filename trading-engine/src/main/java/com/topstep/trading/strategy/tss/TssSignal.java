package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** The direction rules of TSS: pure functions of 5-minute candles, no clock, no IO. */
public final class TssSignal {

    private TssSignal() {}

    /**
     * A 5-minute candle built from its 1-minute candles (time stamp = open).
     *
     * @param minutes how many 1-minute candles went in; 5 when none was missing
     */
    public record Bar(Instant open, double o, double h, double l, double c, int minutes) {
        /** +1 closes up, -1 closes down, 0 doji. */
        public int sign() { return Double.compare(c, o); }
    }

    /** {@link TssDirection#WINDOW_TREND}: where the leg's first candle closed against the open of the window's first candle. */
    public static int windowTrend(Bar legFirst, double windowOpen) {
        return Double.compare(legFirst.c, windowOpen);
    }

    /** {@link TssDirection#TWO_CANDLE}: both close the same way, else 0. */
    public static int twoCandle(Bar first, Bar second) {
        int a = first.sign();
        return a != 0 && a == second.sign() ? a : 0;
    }

    /**
     * The side the rule wants: +1 long, -1 short, 0 no trade.
     *
     * @param windowOpen open of the window's first 1-minute candle; NaN when unknown (WINDOW_TREND then gives 0)
     * @param legBars    the leg's completed 5-minute candles so far, at least {@code rule.candles} of them
     */
    public static int decide(TssDirection rule, double windowOpen, List<Bar> legBars) {
        if (legBars.size() < rule.candles) return 0;
        return switch (rule) {
            case WINDOW_TREND -> Double.isNaN(windowOpen) ? 0 : windowTrend(legBars.get(0), windowOpen);
            case TWO_CANDLE -> twoCandle(legBars.get(0), legBars.get(1));
        };
    }

    /**
     * Builds one 5-minute candle from 1-minute candles. Complete when the candle of its last minute arrived; a later
     * candle closes it with what it has (a missing minute inside is tolerated, a missing first minute is not, because
     * the open would be wrong).
     */
    public static final class Builder {
        private final Instant open;
        private double o = Double.NaN, h = Double.NEGATIVE_INFINITY, l = Double.POSITIVE_INFINITY, c = Double.NaN;
        private int minutes;
        private boolean hasFirst, hasLast;

        public Builder(Instant open) { this.open = open; }

        public Instant open() { return open; }

        /** @return true when the candle belongs to this 5-minute span and was taken */
        public boolean add(Candle m) {
            long minute = Duration.between(open, m.getTimestamp()).getSeconds() / 60;
            if (m.getTimestamp().isBefore(open) || minute >= TssConfig.CANDLE_MINUTES) return false;
            if (minute == 0) {
                hasFirst = true;
                o = m.getOpen();
            }
            if (minute == TssConfig.CANDLE_MINUTES - 1) hasLast = true;
            h = Math.max(h, m.getHigh());
            l = Math.min(l, m.getLow());
            c = m.getClose();
            minutes++;
            return true;
        }

        /** The candle of the last minute has arrived. */
        public boolean complete() { return hasFirst && hasLast; }

        /** The open is known: the first minute's candle arrived. */
        public boolean usable() { return hasFirst && minutes > 0; }

        /** Null while {@link #usable()} is false. */
        public Bar bar() { return usable() ? new Bar(open, o, h, l, c, minutes) : null; }
    }
}
