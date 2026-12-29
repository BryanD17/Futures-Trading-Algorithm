package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;

import java.util.Locale;

/**
 * V8 spec section 2.5: which TopstepX accounts the engine may trade, {@code PRACTICE} (default) or {@code SIMULATED}
 * (also Combine and Express Funded). The properties file (or -D / env) says one thing; {@code accounts.json} may
 * override it: narrowing to PRACTICE applies at once, widening to SIMULATED only at the next start (the override has
 * to be in the file when the registry loads). {@code TopstepAccountGuard} asks {@link #effective()}. Real-money
 * accounts ({@code simulated=false}) are refused by the guard whatever this says.
 */
public final class AccountAccess {

    public static final String PRACTICE = "PRACTICE";
    public static final String SIMULATED = "SIMULATED";
    /** The config setting the override applies to. */
    public static final String ALLOWED_ACCOUNTS_SETTING = "topstep.allowedAccounts";

    /** The {@code accounts.json} value when the registry loaded (null = none): the only override that may widen. */
    private static volatile String bootOverride;
    private static volatile boolean booted;
    /** The current {@code accounts.json} value; null = the properties file decides. */
    private static volatile String override;

    private AccountAccess() { }

    /** What {@code engine.properties} (or -D / env) says, upper-cased and untouched. */
    public static String configured() {
        return EngineConfig.current().getString(ALLOWED_ACCOUNTS_SETTING, PRACTICE).trim().toUpperCase(Locale.ROOT);
    }

    /** The registry installs the {@code accounts.json} value here when it loads (once per process) and on every change. */
    static synchronized void setOverride(String policy, boolean atBoot) {
        String p = policy == null ? null : policy.trim().toUpperCase(Locale.ROOT);
        override = p;
        if (atBoot && !booted) {
            bootOverride = p;
            booted = true;
        }
    }

    /** What the owner wants: the override when there is one, else the properties file. */
    public static String desired() {
        String o = override;
        return o != null ? o : configured();
    }

    /**
     * What the guard applies now. Without an override: the properties file, as before V8. {@code PRACTICE} in
     * {@code accounts.json}: PRACTICE at once. {@code SIMULATED} in {@code accounts.json}: only when it was there at
     * the start; a widening written while the engine runs waits for a restart.
     */
    public static String effective() {
        String o = override;
        String c = configured();
        if (o == null) return c;
        if (PRACTICE.equals(o)) return PRACTICE;
        if (SIMULATED.equals(o)) return SIMULATED.equals(bootOverride) ? SIMULATED : c;
        return c;
    }

    /** True when the desired policy is not the one in force: it applies at the next start. */
    public static boolean effectiveAtRestart() {
        return !desired().equals(effective());
    }

    public static boolean isKnown(String policy) {
        return PRACTICE.equals(policy) || SIMULATED.equals(policy);
    }

    /** Forget the boot override and the override (tests). */
    public static synchronized void resetForTests() {
        bootOverride = null;
        booted = false;
        override = null;
    }
}
