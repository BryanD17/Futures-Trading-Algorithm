package com.topstep.trading.fleet;

import java.util.Locale;

/** V8 spec section 5: which Topstep payout rules the tracker applies to an account. Informational only. */
public enum PayoutPath {
    STANDARD, CONSISTENCY;

    public static PayoutPath parse(String key, String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        for (PayoutPath p : values()) if (p.name().equals(v)) return p;
        throw new IllegalStateException(key + "='" + raw + "' is not one of STANDARD, CONSISTENCY");
    }
}
