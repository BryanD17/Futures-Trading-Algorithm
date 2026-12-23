package com.topstep.trading.entry;

import com.topstep.trading.domain.OrderSide;

import java.util.List;

/**
 * One entry: its resting limits in fill order, ONE stop and ONE target plan. Live and SIM both
 * take their target split and breakeven price from here, so the two cannot drift apart.
 */
public record LadderPlan(OrderSide side, double stop, double t1, double finalTarget,
                         List<EntryLadder.Rung> rungs) {

    private static final double BREAKEVEN_TICKS = 2;   // same rule as BracketOrderManager

    public LadderPlan {
        rungs = List.copyOf(rungs);
        if (rungs.isEmpty()) throw new IllegalArgumentException("a ladder needs at least one rung");
    }

    public boolean isLong() { return side == OrderSide.BUY; }

    public int quantity() { return rungs.stream().mapToInt(EntryLadder.Rung::quantity).sum(); }

    public boolean singleTarget() { return t1 == finalTarget; }

    /**
     * Contracts that leave at T1 when {@code filled} contracts are in (the rest runs to the final
     * target): half, rounded up. One contract runs to the final target. Never decreases as
     * {@code filled} grows, so a scale-in only ever ADDS target orders.
     */
    public int t1Quantity(int filled) {
        return singleTarget() || filled < 2 ? 0 : (filled + 1) / 2;
    }

    /** Average entry plus a small buffer on the profit side. */
    public double breakeven(double averageEntry, double tickSize) {
        double b = BREAKEVEN_TICKS * tickSize;
        return isLong() ? averageEntry + b : averageEntry - b;
    }

    /** True when a bar with this high / low traded at T1 or beyond. */
    public boolean reachedT1(double high, double low) {
        return isLong() ? high >= t1 : low <= t1;
    }
}
