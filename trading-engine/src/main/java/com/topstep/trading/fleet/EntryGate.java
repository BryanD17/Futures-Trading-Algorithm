package com.topstep.trading.fleet;

import com.topstep.trading.domain.OrderSide;

/**
 * V8 spec section 3.2: the one question a strategy asks before it sends an entry order. Implemented by
 * {@link HedgeInterlock}; strategies depend on this interface only. Exits never ask.
 *
 * <p>A {@code false} is not an error: the strategy skips that signal and does not make up for it later.
 */
public interface EntryGate {

    /**
     * @param accountKey the account that wants to enter ({@code A}, {@code B})
     * @param root       product root, e.g. {@code MNQ}
     * @param side       the side of the position the entry would open
     */
    boolean allow(String accountKey, String root, Side side);

    /** Same, for callers that hold an {@link OrderSide} of the entry order. */
    default boolean allow(String accountKey, String root, OrderSide entrySide) {
        return allow(accountKey, root, Side.of(entrySide));
    }

    /** A gate that lets everything through (tests, single-account runs without an interlock). */
    EntryGate OPEN = (accountKey, root, side) -> true;
}
