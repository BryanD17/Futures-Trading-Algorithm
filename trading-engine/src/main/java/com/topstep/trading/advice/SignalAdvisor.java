package com.topstep.trading.advice;

import com.topstep.trading.domain.Candle;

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

    /** Every completed 1m bar of every subscribed symbol, warm-up and live, before any decision on it. OFF advisors get it too. */
    default void onCandle(Candle candle) {}

    /** Non-null = the reason why no resting entry may fill at {@code now}. Fast; asked every few seconds. */
    default String entryBlock(java.time.Instant now) { return null; }

    /** Boot summary: what data this advisor holds for these symbols at {@code now}. "MISSING ..." = it will pass everything. */
    default String dataStatus(java.time.Instant now, java.util.Collection<String> symbols) { return "no data needed"; }

    /** Warm start: one completed CME day per call; the timestamp is the session open (18:00 ET the evening before). */
    default void seedDaily(Candle completedDay) {}
}
