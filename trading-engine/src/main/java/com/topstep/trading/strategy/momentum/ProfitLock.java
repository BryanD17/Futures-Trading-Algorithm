package com.topstep.trading.strategy.momentum;

/**
 * Daily profit lock, for one day, in R (the amount one trade risks). Once the day has been up 2R, half of its best
 * result is kept: falling back to that floor ends the day.
 *
 * <p>The floor moves ONLY when a half-hour bar completes. Moved inside the bar it closes trades far too early; that
 * variant was tested and ruins the result.
 */
final class ProfitLock {

    static final double START_AT = 2.0;
    static final double KEEP = 0.5;

    private double best;
    private double floor = Double.NaN;

    ProfitLock() {}

    /** As it was before a restart. */
    ProfitLock(double best, double floor) {
        this.best = best;
        this.floor = floor;
    }

    /** The best result seen inside a 1m candle. */
    void saw(double favourable) { best = Math.max(best, favourable); }

    /** @param adverse the worst result inside a 1m candle */
    boolean touched(double adverse) { return adverse <= floor; }

    /**
     * A half-hour bar completed with this result.
     *
     * @return true when the day is already at or below the floor
     */
    boolean barCompleted(double now) {
        if (best >= START_AT) floor = Double.isNaN(floor) ? best * KEEP : Math.max(floor, best * KEEP);
        return touched(now);
    }

    double best() { return best; }

    /** NaN while the lock is not set. */
    double floor() { return floor; }
}
