package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.risk.PhaseTracker;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * V8 spec section 2: the accounts the engine runs. Built from {@code accounts.keys} / {@code accounts.<key>.*} in
 * {@link EngineConfig}, overlaid by {@code ~/topstep-trading/accounts.json} ({@link AccountRuntimeState}), with every
 * change appended to {@code account_changes.log} ({@link AccountChangeLog}).
 *
 * <p>Backward compatible: without {@code accounts.keys} there is one account {@code A} from today's {@code accountId}
 * + {@code live.strategy} + {@code account.phase}; {@code COMBINED} maps to {@code MM}.
 *
 * <p>{@link #load} validates the configuration (duplicate ids, unknown values, nothing to trade, an account class the
 * access policy does not allow) and throws with a clear message, so a bad setup stops the start. The API-side checks
 * ({@code TopstepAccountGuard}, declared class vs API name) run through {@link #verifyWith} once the connector is
 * logged in; one refused id throws and nothing trades.
 */
public final class AccountRegistry {

    public static final String DEFAULT_KEY = "A";

    /** Runs {@code TopstepAccountGuard} (and the class check) on every id; throws for the first refused one. */
    public interface AccountVerifier {
        void verify(Map<String, AccountClass> idToClass) throws Exception;
    }

    /** Answers whether an account is flat with no working orders: null = flat, else the reason it is not. */
    public interface FlatCheck {
        String notFlatReason(String accountKey);

        FlatCheck ALWAYS_FLAT = key -> null;
    }

    /** A strategy or phase change was asked for an account that is not flat (HTTP 409). */
    public static final class NotFlatException extends IllegalStateException {
        public NotFlatException(String message) { super(message); }
    }

    /** What {@code PATCH /api/accounts/{key}} may change; null = unchanged. */
    public record Patch(StrategyKind strategy, PhaseTracker.Phase phase, PayoutPath path, AccountClass accountClass,
                        Boolean enabled, Boolean paused) {
        public boolean isEmpty() {
            return strategy == null && phase == null && path == null && accountClass == null && enabled == null && paused == null;
        }
    }

    /** {@code GET/PATCH /api/fleet/access}. */
    public record AccessView(String policy, boolean effectiveAtRestart, List<String> accountsAffected, String effectiveNow) {
        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("policy", policy);
            m.put("effectiveAtRestart", effectiveAtRestart);
            m.put("accountsAffected", accountsAffected);
            m.put("effectiveNow", effectiveNow);
            return m;
        }
    }

    private final Map<String, AccountConfig> base;
    private final AccountRuntimeState state;
    private final AccountChangeLog changes;
    private final Path stateDir;
    private final boolean fromKeys;
    private final Clock clock;

    private AccountRegistry(Map<String, AccountConfig> base, AccountRuntimeState state, AccountChangeLog changes, Path stateDir,
                            boolean fromKeys, Clock clock) {
        this.base = base;
        this.state = state;
        this.changes = changes;
        this.stateDir = stateDir;
        this.fromKeys = fromKeys;
        this.clock = clock;
    }

    /**
     * @param fallbackAccountId today's single account id (credentials), asked only when {@code accounts.keys} is unset
     *                          and {@code topstep.accountId} is not configured; may return null or empty
     * @param stateDir          {@code ~/topstep-trading}: holds {@code accounts.json} and {@code account_changes.log}
     */
    public static AccountRegistry load(EngineConfig config, Supplier<String> fallbackAccountId, Path stateDir) {
        return load(config, fallbackAccountId, stateDir, Clock.systemUTC());
    }

    public static AccountRegistry load(EngineConfig config, Supplier<String> fallbackAccountId, Path stateDir, Clock clock) {
        Objects.requireNonNull(config);
        Objects.requireNonNull(stateDir);
        String keysRaw = config.getRaw("accounts.keys");
        Map<String, AccountConfig> base = new LinkedHashMap<>();
        boolean fromKeys = keysRaw != null && !keysRaw.isBlank();
        if (fromKeys) {
            for (String k : keysRaw.split(",")) {
                String key = k.trim();
                if (key.isEmpty()) continue;
                if (!key.matches("[A-Za-z0-9_]+")) {
                    throw new IllegalStateException("accounts.keys: '" + key + "' is not a key (letters, digits and _ only)");
                }
                if (base.containsKey(key)) throw new IllegalStateException("accounts.keys names " + key + " twice");
                String p = "accounts." + key + ".";
                String id = config.getString(p + "id", "").trim();
                if (id.isEmpty() && config.getBoolean(p + "enabled", true)) {
                    throw new IllegalStateException(p + "id is missing: every enabled account needs its TopstepX account name or id");
                }
                base.put(key, new AccountConfig(key, id,
                        StrategyKind.parse(p + "strategy", config.getString(p + "strategy", "NONE")),
                        PhaseTracker.Phase.parse(p + "phase", config.getString(p + "phase", "EVAL")),
                        PayoutPath.parse(p + "path", config.getString(p + "path", "STANDARD")),
                        AccountClass.parse(p + "class", config.getString(p + "class", "PRACTICE")),
                        config.getBoolean(p + "enabled", true), false));
            }
            if (base.isEmpty()) throw new IllegalStateException("accounts.keys is set but names no account");
        } else {
            String id = config.getString("topstep.accountId", "");
            if (id == null || id.isBlank()) {
                String f = fallbackAccountId == null ? null : fallbackAccountId.get();
                id = f == null ? "" : f;
            }
            base.put(DEFAULT_KEY, new AccountConfig(DEFAULT_KEY, id,
                    StrategyKind.parse("live.strategy", config.getString("live.strategy", "V7")),
                    PhaseTracker.Phase.parse("account.phase", config.getString("account.phase", "EVAL")),
                    PayoutPath.STANDARD,
                    // Single-account fallback: unless accounts.A.class is set, read the class off the API name
                    // (PRAC = practice, 50KTC = Combine, EXPRESS/XFA = funded) so the dashboard labels it right.
                    AccountClass.parse("accounts.A.class", config.getString("accounts.A.class",
                            id.isBlank() ? "PRACTICE" : AccountClass.ofApiName(id).name())),
                    true, false));
        }
        AccountRuntimeState state = AccountRuntimeState.load(stateDir.resolve(AccountRuntimeState.FILE_NAME));
        AccountAccess.setOverride(state.allowedAccounts(), true);
        AccountRegistry r = new AccountRegistry(base, state, new AccountChangeLog(stateDir.resolve(AccountChangeLog.FILE_NAME)),
                stateDir, fromKeys, clock);
        r.validate();
        return r;
    }

    /** Spec 2.1 + 2.5 boot validation; throws with the first problem. */
    void validate() {
        List<AccountConfig> all = accounts();
        Map<String, String> ids = new LinkedHashMap<>();
        boolean anyTrades = false;
        String policy = AccountAccess.effective();
        for (AccountConfig a : all) {
            if (!a.id().isEmpty()) {
                String other = ids.put(a.id().toLowerCase(Locale.ROOT), a.key());
                if (other != null) {
                    throw new IllegalStateException("accounts " + other + " and " + a.key() + " have the same id (" + a.maskedId() + "): one account, one key");
                }
            }
            if (a.enabled() && a.strategy() != StrategyKind.NONE) anyTrades = true;
            if (a.enabled() && a.accountClass() != AccountClass.PRACTICE && AccountAccess.PRACTICE.equals(policy)) {
                throw new IllegalStateException("accounts." + a.key() + ".class=" + a.accountClass() + " needs " + AccountAccess.ALLOWED_ACCOUNTS_SETTING
                        + "=SIMULATED, and the policy in force is PRACTICE. Turn on \"Practice + eval/funded\" in the dashboard's Account access"
                        + " (or set it in engine.properties) and start again; or set the class to PRACTICE");
            }
        }
        if (!anyTrades) {
            throw new IllegalStateException(fromKeys ? "every account in accounts.keys is NONE or disabled: nothing would trade"
                    : "live.strategy leaves nothing to trade");
        }
    }

    // ── read ────────────────────────────────────────────────────────────

    public List<String> keys() { return new ArrayList<>(base.keySet()); }

    /** True when {@code accounts.keys} names more than one account (the dashboard lands on the fleet view). */
    public boolean isMultiAccount() { return base.size() > 1; }

    /** True when the configuration came from {@code accounts.keys}, false for the single-account fallback. */
    public boolean isConfiguredByKeys() { return fromKeys; }

    public Path stateDir() { return stateDir; }

    /** Effective settings, in {@code accounts.keys} order. */
    public List<AccountConfig> accounts() {
        List<AccountConfig> out = new ArrayList<>(base.size());
        for (AccountConfig b : base.values()) out.add(state.of(b.key()).applyTo(b));
        return out;
    }

    /** @throws IllegalArgumentException for an unknown key */
    public AccountConfig get(String key) {
        AccountConfig b = base.get(key);
        if (b == null) throw new IllegalArgumentException("no account '" + key + "'; configured: " + base.keySet());
        return state.of(key).applyTo(b);
    }

    public boolean has(String key) { return base.containsKey(key); }

    /** The account whose TopstepX name or numeric id this is. */
    public Optional<AccountConfig> byId(String id) {
        if (id == null) return Optional.empty();
        for (AccountConfig a : accounts()) if (a.id().equalsIgnoreCase(id.trim())) return Optional.of(a);
        return Optional.empty();
    }

    /** Ids of the enabled accounts (the ones the engine will log in to). */
    public List<String> enabledIds() {
        List<String> out = new ArrayList<>();
        for (AccountConfig a : accounts()) if (a.enabled() && !a.id().isEmpty()) out.add(a.id());
        return out;
    }

    public AccountRuntimeState runtimeState() { return state; }
    public AccountChangeLog changeLog() { return changes; }

    // ── change ──────────────────────────────────────────────────────────

    /**
     * Spec 2.4. A {@code strategy} or {@code phase} change needs a flat account with no working orders; otherwise
     * {@link NotFlatException}. Every changed field is logged. Takes effect on the caller's next decision tick.
     *
     * @param who {@code dashboard}, {@code api}, ...
     */
    public synchronized AccountConfig update(String key, Patch patch, String who, FlatCheck flat) {
        AccountConfig before = get(key);
        if (patch == null || patch.isEmpty()) return before;
        AccountConfig after = before;
        boolean resets = (patch.strategy() != null && patch.strategy() != before.strategy())
                || (patch.phase() != null && patch.phase() != before.phase());
        if (resets) {
            String why = flat == null ? null : flat.notFlatReason(key);
            if (why != null) {
                throw new NotFlatException("account " + key + " must be flat with no working orders to change its strategy or phase: " + why);
            }
        }
        if (patch.strategy() != null) after = after.withStrategy(patch.strategy());
        if (patch.phase() != null) after = after.withPhase(patch.phase());
        if (patch.path() != null) after = after.withPath(patch.path());
        if (patch.accountClass() != null) after = after.withAccountClass(patch.accountClass());
        if (patch.enabled() != null) after = after.withEnabled(patch.enabled());
        if (patch.paused() != null) after = after.withPaused(patch.paused());
        if (after.equals(before)) return before;
        Instant now = clock.instant();
        state.put(after, who, now);
        logDiff(now, who, before, after);
        return after;
    }

    private void logDiff(Instant now, String who, AccountConfig b, AccountConfig a) {
        if (b.strategy() != a.strategy()) changes.append(now, who, a.key(), "strategy", b.strategy().name(), a.strategy().name());
        if (b.phase() != a.phase()) changes.append(now, who, a.key(), "phase", b.phase().name(), a.phase().name());
        if (b.path() != a.path()) changes.append(now, who, a.key(), "path", b.path().name(), a.path().name());
        if (b.accountClass() != a.accountClass()) changes.append(now, who, a.key(), "accountClass", b.accountClass().name(), a.accountClass().name());
        if (b.enabled() != a.enabled()) changes.append(now, who, a.key(), "enabled", String.valueOf(b.enabled()), String.valueOf(a.enabled()));
        if (b.paused() != a.paused()) changes.append(now, who, a.key(), "paused", String.valueOf(b.paused()), String.valueOf(a.paused()));
    }

    /** Newest first. */
    public List<AccountChangeLog.Change> changes(int limit) { return changes.recent(limit); }

    // ── account access (spec 2.5) ───────────────────────────────────────

    public AccessView access() {
        String desired = AccountAccess.desired();
        return new AccessView(desired, AccountAccess.effectiveAtRestart(), affectedBy(desired), AccountAccess.effective());
    }

    /** Accounts whose class needs SIMULATED: the ones a policy change makes tradeable or not. */
    private List<String> affectedBy(String policy) {
        List<String> out = new ArrayList<>();
        for (AccountConfig a : accounts()) if (a.accountClass() != AccountClass.PRACTICE) out.add(a.key());
        return out;
    }

    /**
     * Widening to {@code SIMULATED} needs the operator to type the name (id) of one configured account that it makes
     * tradeable; it applies at the next start. Narrowing to {@code PRACTICE} needs no confirmation and applies now.
     *
     * @throws IllegalArgumentException unknown policy or wrong confirmation
     */
    public synchronized AccessView setAccess(String policy, String confirmAccountName, String who) {
        String p = policy == null ? "" : policy.trim().toUpperCase(Locale.ROOT);
        if (!AccountAccess.isKnown(p)) throw new IllegalArgumentException("policy must be PRACTICE or SIMULATED, not '" + policy + "'");
        String before = AccountAccess.desired();
        if (AccountAccess.SIMULATED.equals(p) && !AccountAccess.SIMULATED.equals(before)) {
            String typed = confirmAccountName == null ? "" : confirmAccountName.trim();
            boolean matches = false;
            for (AccountConfig a : accounts()) {
                if (!a.id().isEmpty() && a.id().equalsIgnoreCase(typed)) matches = true;
            }
            if (!matches) {
                throw new IllegalArgumentException("to allow eval/funded accounts, type the exact name of one configured account (confirmAccountName)");
            }
        }
        Instant now = clock.instant();
        state.setAllowedAccounts(p, who, now);
        AccountAccess.setOverride(p, false);
        if (!before.equals(p)) changes.append(now, who, AccountChangeLog.FLEET, AccountAccess.ALLOWED_ACCOUNTS_SETTING, before, p);
        return access();
    }

    // ── API-side verification (spec 2.1, 2.5; invariant 6) ──────────────

    /** Every enabled id through the guard and the class check; the first refusal throws and the start stops. */
    public void verifyWith(AccountVerifier verifier) throws Exception {
        Map<String, AccountClass> ids = new LinkedHashMap<>();
        for (AccountConfig a : accounts()) if (a.enabled() && !a.id().isEmpty()) ids.put(a.id(), a.accountClass());
        if (ids.isEmpty()) return;
        verifier.verify(ids);
    }

    /** One line per account for the boot summary; ids masked. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (AccountConfig a : accounts()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(a.key()).append('=').append(a.strategy()).append(' ').append(a.phase()).append(' ').append(a.path())
                    .append(' ').append(a.accountClass()).append(" id ").append(a.maskedId())
                    .append(a.enabled() ? "" : " DISABLED").append(a.paused() ? " PAUSED" : "");
        }
        return sb.toString();
    }
}
