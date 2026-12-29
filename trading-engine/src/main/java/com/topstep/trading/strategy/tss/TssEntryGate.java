package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.OrderSide;

/**
 * Asked before every TSS entry (LIVE and SHADOW alike). A refusal skips the leg; it is never deferred and never blocks
 * an exit. V8 PR 4 adapts the fleet core's hedge interlock ({@code com.topstep.trading.fleet.EntryGate}) to this; until
 * then {@link #ALLOW} is used.
 */
@FunctionalInterface
public interface TssEntryGate {

    /**
     * @param accountKey the account about to enter ("A", "B")
     * @param root       contract root, "MNQ"
     * @param side       BUY = long, SELL = short
     * @return true when the entry may be sent
     */
    boolean allow(String accountKey, String root, OrderSide side);

    /** No interlock: single-account engine. */
    TssEntryGate ALLOW = (accountKey, root, side) -> true;
}
