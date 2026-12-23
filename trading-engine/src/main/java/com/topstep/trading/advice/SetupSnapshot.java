package com.topstep.trading.advice;

import com.topstep.trading.domain.OrderSide;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What the core ICT chain decided for ONE approved setup, frozen at signal time.
 * This is the only input an {@link SignalAdvisor} gets, live and in backtest, so
 * both paths score the same thing. {@code decisionTime} is MARKET time: an advisor
 * must never use data stamped after it (no look-ahead).
 *
 * <p>{@code zoneLow/zoneHigh}: the PD array (OB / FVG / IFVG) at the entry;
 * {@code oteLow/oteHigh}: the 0.618-0.786 band. NaN when unknown.
 * {@code features}: named numbers from the chain (raid score, ATR, ...), sorted.
 */
public record SetupSnapshot(
        String symbol, OrderSide side, Instant decisionTime,
        double entry, double stop, double target1, double finalTarget,
        double zoneLow, double zoneHigh, double oteLow, double oteHigh,
        int quantity, Map<String, Double> features) {

    public SetupSnapshot {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(decisionTime, "decisionTime");
        features = features == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(features));
    }

    public boolean isLong() { return side == OrderSide.BUY; }

    /** Same setup with extra features (e.g. the output of earlier advisors). */
    public SetupSnapshot withFeatures(Map<String, Double> extra) {
        Map<String, Double> m = new TreeMap<>(features);
        m.putAll(extra);
        return new SetupSnapshot(symbol, side, decisionTime, entry, stop, target1, finalTarget,
                zoneLow, zoneHigh, oteLow, oteHigh, quantity, m);
    }
}
