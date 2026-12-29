package com.topstep.trading.strategy.tss;

import java.time.LocalDate;
import java.util.Map;

/**
 * Where the account is in its phase (EVAL or FUNDED), fed with every booked trade. {@link TssPhaseState} is the
 * single-account implementation; V8 PR 4 plugs the fleet core's {@code PhaseTracker} in behind this interface.
 * Dollars are before fees, like everything the engine books.
 */
public interface TssPhaseTracker {

    /** A closed trade (or a part of one) of the Topstep trading day {@code day}. */
    void booked(double pnl, LocalDate day);

    /** Booked since the phase started. */
    double phaseProfit();

    /** Why no trade may be opened any more (the phase target was reached), or null while trading goes on. */
    String blocked();

    /** One line for the log and the boot summary. */
    String status();

    /** What must survive a restart; keys without a prefix. Empty when the tracker persists itself. */
    default Map<String, String> snapshot() { return Map.of(); }

    /**
     * The saved {@link #snapshot()}, before the first booking.
     *
     * @throws IllegalArgumentException when the content makes no sense (the caller discards the file)
     */
    default void restore(Map<String, String> saved) {}

    /** V8: the strategy ended its day ({@code why}); a tracker that shows the day on a dashboard notes it. */
    default void dayEnded(String why, LocalDate day) {}

    /** V8: an order or a trade is open (or its result is not booked yet), or nothing is. */
    default void exposed(boolean open) {}
}
