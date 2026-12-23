package com.topstep.trading.strategy;

import com.topstep.trading.config.EngineConfig;

import java.util.Arrays;

/** Which strategy may send orders in LIVE ({@code live.strategy}). V7 and MOMENTUM also mark the origin of a signal; COMBINED means both. */
public enum LiveStrategy {
    V7, MOMENTUM, COMBINED;

    public static final String KEY = "live.strategy";

    /** Unlike other keys an unreadable value is an error: guessing would trade the wrong strategy. */
    public static LiveStrategy fromConfig() {
        String raw = EngineConfig.current().getString(KEY, V7.name()).trim();
        return Arrays.stream(values()).filter(s -> s.name().equalsIgnoreCase(raw)).findFirst()
                .orElseThrow(() -> new IllegalStateException(KEY + "='" + raw + "' is not one of " + Arrays.toString(values())));
    }
}
