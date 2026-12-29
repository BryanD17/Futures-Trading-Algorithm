package com.topstep.trading.fleet;

import com.topstep.trading.domain.OrderSide;

/** Direction of a position or of an entry order, as the hedge interlock sees it. */
public enum Side {
    LONG, SHORT;

    public Side opposite() { return this == LONG ? SHORT : LONG; }

    /** An entry BUY opens a LONG, an entry SELL opens a SHORT. */
    public static Side of(OrderSide side) { return side == OrderSide.BUY ? LONG : SHORT; }

    public static Side ofLong(boolean isLong) { return isLong ? LONG : SHORT; }
}
