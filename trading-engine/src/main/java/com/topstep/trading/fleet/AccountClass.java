package com.topstep.trading.fleet;

import java.util.Locale;

/**
 * V8 spec section 2.5: what kind of TopstepX account a key names. {@code PRACTICE} trades under
 * {@code topstep.allowedAccounts=PRACTICE}; {@code COMBINE} (evaluation) and {@code XFA} (Express Funded) need
 * {@code SIMULATED}. A Live Funded account is never an option: the guard refuses {@code simulated=false} always.
 */
public enum AccountClass {
    PRACTICE, COMBINE, XFA;

    public static AccountClass parse(String key, String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        for (AccountClass c : values()) if (c.name().equals(v)) return c;
        throw new IllegalStateException(key + "='" + raw + "' is not one of PRACTICE, COMBINE, XFA");
    }

    /** The {@code topstep.allowedAccounts} policy this class needs. */
    public String requiredPolicy() { return this == PRACTICE ? "PRACTICE" : "SIMULATED"; }

    /**
     * What the API name says the account is: {@code PRAC} = PRACTICE, {@code EXPRESS}/{@code XFA} = XFA, anything else
     * (e.g. {@code 50KTC}) = COMBINE.
     */
    public static AccountClass ofApiName(String name) {
        String n = name == null ? "" : name.toUpperCase(Locale.ROOT);
        if (n.matches("(^|.*[^A-Z])PRAC(TICE)?([^A-Z].*|$)")) return PRACTICE;
        if (n.contains("EXPRESS") || n.matches("(^|.*[^A-Z])XFA([^A-Z].*|$)")) return XFA;
        return COMBINE;
    }
}
