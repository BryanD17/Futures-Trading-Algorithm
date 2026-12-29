package com.topstep.trading.fleet;

import java.util.Locale;

/**
 * V8 (docs/v8/MULTI_ACCOUNT_SPEC.md section 1): what an account runs. {@code MM} is Model 1 as it exists
 * ({@code live.strategy=COMBINED}); {@code TSS} is the Tri-Session Scalp; {@code NONE} trades nothing.
 */
public enum StrategyKind {
    MM, TSS, NONE;

    /**
     * Parses a configured value. {@code COMBINED} is the old name of {@code MM}; {@code V7} and {@code MOMENTUM} are the
     * halves of Model 1 and map to {@code MM} too (the runner keeps reading {@code live.strategy} for which half).
     *
     * @throws IllegalStateException with the key in the message when the value is none of them
     */
    public static StrategyKind parse(String key, String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        switch (v) {
            case "MM": case "COMBINED": case "V7": case "MOMENTUM": return MM;
            case "TSS": return TSS;
            case "NONE": return NONE;
            default: throw new IllegalStateException(key + "='" + raw + "' is not one of MM, TSS, NONE");
        }
    }
}
