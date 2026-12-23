package com.topstep.trading.advice;

/**
 * An optional layer on top of the core chain: news, trend, orderflow, gex, model.
 * Contract: fast (no network or disk in {@link #advise}; read a cache a background
 * task fills), deterministic for the same data, and {@link Advice#pass} when data is
 * missing or stale. Throwing is tolerated (the chain passes the setup through) but
 * is counted as an error.
 */
public interface SignalAdvisor {

    /** OFF: not called. SHADOW: called and logged, changes nothing. ACTIVE: applied. */
    enum Mode { OFF, SHADOW, ACTIVE }

    /** Lower-case id; the mode key is {@code advisor.<name>.mode}. */
    String name();

    Advice advise(SetupSnapshot setup);
}
