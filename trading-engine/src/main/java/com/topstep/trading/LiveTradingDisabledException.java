package com.topstep.trading;

import com.topstep.trading.config.EngineConfig;

/**
 * V7 rule H5: LIVE (Topstep API) starts only with {@code live.enabled=true}.
 * Every LIVE entry point goes through {@link #requireEnabled()} before any
 * credential is read or any connection is attempted.
 */
public final class LiveTradingDisabledException extends IllegalStateException {

    public static final String MESSAGE =
        "LIVE is off. To trade your own Topstep account through the API, set live.enabled=true in "
        + "~/topstep-trading/engine.properties and restart (see docs/v7/TOPSTEP_SETUP.md)";

    public LiveTradingDisabledException() {
        super(MESSAGE);
    }

    public static boolean isLiveEnabled() {
        return EngineConfig.current().getBoolean("live.enabled", false);
    }

    /** Throws unless {@code live.enabled=true}. */
    public static void requireEnabled() {
        if (!isLiveEnabled()) {
            throw new LiveTradingDisabledException();
        }
    }
}
