package com.topstep.trading.orderflow;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One live tracker per symbol: the stream writes it, the advisor reads it. */
public final class OrderFlowTrackers {

    private static final Map<String, OrderFlowTracker> LIVE = new ConcurrentHashMap<>();

    private OrderFlowTrackers() {}

    /** For the writer; creates the tracker. */
    public static OrderFlowTracker forSymbol(String symbol) {
        return LIVE.computeIfAbsent(symbol, s -> new OrderFlowTracker());
    }

    /** For readers; null when nothing feeds this symbol. */
    public static OrderFlowTracker find(String symbol) { return LIVE.get(symbol); }
}
