package com.topstep.trading.fleet;

import com.topstep.trading.risk.PhaseTracker;

import java.time.Instant;

/**
 * What a running account tells the fleet (balance, P&amp;L, the open trade, how to flatten). The runner binds one per
 * account key through {@link Fleet#bind}; everything has a default so a partially wired account still shows up.
 * PR 4 (V8 wiring) implements it per account; until then the single existing account is bound by the facade.
 */
public interface AccountFeed {

    /** Starting balance of the account ($50,000 for a 50K Combine / practice; $0 for an Express Funded). */
    default double startingBalance() { return 50_000; }

    default double balance() { return Double.NaN; }

    /** Booked today (Topstep day), gross. */
    default double todayPnl() { return 0; }

    /** $ of the open position at the last price, gross. */
    default double openPnl() { return 0; }

    /** The day and phase state of the account's strategy, or null when it has none (NONE, or not started). */
    default PhaseTracker phaseTracker() { return null; }

    /** The open position, or null when flat. */
    default AccountView.PositionView position() { return null; }

    /** Working orders of every kind (entries, stops, targets). */
    default int workingOrders() { return 0; }

    /** Why the account is not flat (a position or a working order), null when it is. Asked before a strategy/phase change. */
    default String notFlatReason() {
        AccountView.PositionView p = position();
        if (p != null) return p.side() + " " + p.qty() + " " + p.symbol() + " open";
        return workingOrders() > 0 ? workingOrders() + " working order(s)" : null;
    }

    /** The last decision line of the account's strategy, or null. */
    default AccountView.Decision lastDecision() { return null; }

    /** Closes the position and cancels the orders of this account. Never blocks for long. */
    default void flatten(String reason) {
        throw new IllegalStateException("this account is not running: nothing to flatten");
    }

    /** {@code LIVE} or {@code SHADOW} (TSS). */
    default String mode() { return "LIVE"; }

    /** When the numbers were last computed. */
    default Instant asOf() { return Instant.now(); }
}
