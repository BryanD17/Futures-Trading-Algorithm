package com.topstep.trading.orderflow;

/**
 * Order flow at one moment, seen from one trade side.
 *
 * @param delta           buy minus sell aggressor volume in the window
 * @param volume          all volume in the window, unknown aggressor included
 * @param prints          trades in the window
 * @param cumDelta        delta since 18:00 ET; NaN when the data does not reach back that far
 * @param divergence      price made a new extreme at the swept level, cumulative delta did not
 * @param absorption      heavy one-sided volume into the level that barely moved price
 * @param ageSeconds      age of the newest trade
 */
public record OrderFlowSnapshot(long delta, long volume, int prints, double cumDelta,
                                boolean divergence, boolean absorption, double ageSeconds) {

    /** -1 (all sellers) .. +1 (all buyers). */
    public double deltaRatio() { return volume == 0 ? 0.0 : (double) delta / volume; }
}
