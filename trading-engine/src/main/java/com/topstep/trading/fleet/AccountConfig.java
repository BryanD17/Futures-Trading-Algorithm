package com.topstep.trading.fleet;

import com.topstep.trading.risk.PhaseTracker;

/**
 * The effective settings of one account: {@code engine.properties} overlaid by {@code accounts.json}
 * (V8 spec sections 2.1, 2.2, 2.5). Immutable; the registry hands out fresh copies.
 *
 * @param id TopstepX account name or numeric id, resolved by the connector exactly like {@code accountId} today
 */
public record AccountConfig(String key, String id, StrategyKind strategy, PhaseTracker.Phase phase, PayoutPath path,
                            AccountClass accountClass, boolean enabled, boolean paused) {

    public AccountConfig {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("account key is empty");
        id = id == null ? "" : id.trim();
    }

    public AccountConfig withStrategy(StrategyKind s) { return new AccountConfig(key, id, s, phase, path, accountClass, enabled, paused); }
    public AccountConfig withPhase(PhaseTracker.Phase p) { return new AccountConfig(key, id, strategy, p, path, accountClass, enabled, paused); }
    public AccountConfig withPath(PayoutPath p) { return new AccountConfig(key, id, strategy, phase, p, accountClass, enabled, paused); }
    public AccountConfig withAccountClass(AccountClass c) { return new AccountConfig(key, id, strategy, phase, path, c, enabled, paused); }
    public AccountConfig withEnabled(boolean e) { return new AccountConfig(key, id, strategy, phase, path, accountClass, e, paused); }
    public AccountConfig withPaused(boolean p) { return new AccountConfig(key, id, strategy, phase, path, accountClass, enabled, p); }

    /** Enabled, not paused and assigned a strategy: the account may enter. */
    public boolean trades() { return enabled && !paused && strategy != StrategyKind.NONE; }

    /** The account id as logs may show it: the last four characters only. */
    public String maskedId() {
        return id.length() <= 4 ? "****" : "****" + id.substring(id.length() - 4);
    }
}
