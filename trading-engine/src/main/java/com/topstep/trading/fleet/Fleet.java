package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.risk.PhaseTracker;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * V8: the one object that holds the {@link AccountRegistry}, the {@link FleetLedger}, the {@link HedgeInterlock} and
 * one {@link PayoutTracker} per account, and builds the {@link AccountView}s of the API. Created once by the
 * {@code EngineFacade}; the runners bind an {@link AccountFeed} per account they run ({@link #bind}) and the connector
 * layer starts the reconcile loop ({@link #startReconcile}).
 *
 * <p>PR 4 (V8 wiring) only has to: bind one feed per account key, install the {@link HedgeInterlock.Flattener}, start
 * the reconcile with {@code TopstepConnector.fetchFleetSnapshots()}, and ask {@link #gate()} before every entry.
 */
public final class Fleet {

    private final EngineConfig config;
    private final AccountRegistry registry;
    private final FleetLedger ledger;
    private final HedgeInterlock interlock;
    private final Clock clock;
    private final Map<String, AccountFeed> feeds = new ConcurrentHashMap<>();
    private final Map<String, PayoutTracker> payouts = new ConcurrentHashMap<>();
    private ScheduledExecutorService reconciler;
    private ScheduledFuture<?> reconcileTask;

    private Fleet(EngineConfig config, AccountRegistry registry, Clock clock) {
        this.config = config;
        this.registry = registry;
        this.clock = clock;
        this.ledger = new FleetLedger();
        this.interlock = new HedgeInterlock(HedgeInterlock.Settings.fromConfig(config), ledger, HedgeInterlock.AccountLookup.of(registry), clock);
        refreshManaged();
        boolean anyMm = registry.accounts().stream().anyMatch(a -> a.enabled() && a.strategy() == StrategyKind.MM);
        HedgeInterlock.defaultWindows(config, anyMm).forEach(interlock::setWindow);
    }

    /**
     * @param fallbackAccountId today's single account id, asked only without {@code accounts.keys}
     * @param stateDir          {@code ~/topstep-trading}
     * @throws IllegalStateException when the account configuration is invalid (spec 2.1 / 2.5)
     */
    public static Fleet create(EngineConfig config, Supplier<String> fallbackAccountId, Path stateDir) {
        return create(config, fallbackAccountId, stateDir, Clock.systemUTC());
    }

    public static Fleet create(EngineConfig config, Supplier<String> fallbackAccountId, Path stateDir, Clock clock) {
        return new Fleet(config, AccountRegistry.load(config, fallbackAccountId, stateDir, clock), clock);
    }

    public AccountRegistry registry() { return registry; }
    public FleetLedger ledger() { return ledger; }
    public HedgeInterlock interlock() { return interlock; }
    /** What strategies ask before an entry. */
    public EntryGate gate() { return interlock; }
    public Clock clock() { return clock; }

    private void refreshManaged() {
        Map<String, String> ids = new LinkedHashMap<>();
        for (AccountConfig a : registry.accounts()) if (a.enabled() && !a.id().isEmpty()) ids.put(a.id(), a.key());
        ledger.setManaged(ids);
    }

    // ── runner wiring ───────────────────────────────────────────────────

    /** A runner reports for this account from now on. */
    public void bind(String key, AccountFeed feed) {
        registry.get(key);   // throws for an unknown key
        feeds.put(key, Objects.requireNonNull(feed));
    }

    public void unbind(String key) { feeds.remove(key); }

    public AccountFeed feed(String key) { return feeds.get(key); }

    public void setEventBus(EventBus bus) { interlock.setEventBus(bus); }

    public void setFlattener(HedgeInterlock.Flattener f) { interlock.setFlattener(f); }

    /**
     * Reads every account under the login every {@code hedge.reconcileSeconds} and hands it to the interlock. A failed
     * read is counted and leaves the ledger as it is, so it goes stale and blocks entries by itself.
     */
    public synchronized void startReconcile(Supplier<List<FleetLedger.AccountSnapshot>> source) {
        stopReconcile();
        reconciler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fleet-reconcile");
            t.setDaemon(true);
            return t;
        });
        int every = interlock.settings().reconcileSeconds();
        reconcileTask = reconciler.scheduleAtFixedRate(() -> reconcileOnce(source), 0, every, TimeUnit.SECONDS);
    }

    /** One reconcile, now; what the loop runs. */
    public void reconcileOnce(Supplier<List<FleetLedger.AccountSnapshot>> source) {
        try {
            List<FleetLedger.AccountSnapshot> snaps = source.get();
            if (snaps != null) interlock.reconcile(rekey(snaps), clock.instant());
        } catch (RuntimeException e) {
            EngineTelemetry.error("Fleet.reconcile", e);
        }
    }

    /**
     * The API keys accounts by numeric id and the configuration by name (or id): a snapshot of a configured account is
     * filed under the configured id, so {@code managed} and the key lookups agree. Unknown accounts keep the API id.
     */
    List<FleetLedger.AccountSnapshot> rekey(List<FleetLedger.AccountSnapshot> snaps) {
        List<FleetLedger.AccountSnapshot> out = new ArrayList<>(snaps.size());
        for (FleetLedger.AccountSnapshot s : snaps) {
            AccountConfig c = registry.byId(s.accountId()).or(() -> registry.byId(s.displayName())).orElse(null);
            out.add(c == null ? s : new FleetLedger.AccountSnapshot(c.id(), s.displayName(), true, s.positions(), s.workingEntries(), s.at(), s.source()));
        }
        return out;
    }

    public synchronized void stopReconcile() {
        if (reconcileTask != null) reconcileTask.cancel(false);
        if (reconciler != null) reconciler.shutdownNow();
        reconcileTask = null;
        reconciler = null;
    }

    // ── payout trackers ─────────────────────────────────────────────────

    public PayoutTracker payout(String key) {
        AccountConfig a = registry.get(key);
        return payouts.computeIfAbsent(key, k -> {
            AccountFeed f = feeds.get(k);
            double start = f != null ? f.startingBalance() : a.accountClass() == AccountClass.XFA ? 0 : 50_000;
            PayoutTracker t = new PayoutTracker(k, a.path(), PayoutTracker.Settings.fromConfig(config, start),
                    registry.stateDir().resolve("payout." + k + ".state"));
            return t;
        });
    }

    /** {@code POST /api/accounts/{key}/payout-taken}. */
    public PayoutTracker.Snapshot payoutTaken(String key, double amount, String who) {
        PayoutTracker t = payout(key);
        Instant now = clock.instant();
        t.payoutTaken(amount, now);
        registry.changeLog().append(now, who, key, "payoutTaken", "", String.format(java.util.Locale.ROOT, "%.2f", amount));
        AccountFeed f = feeds.get(key);
        return t.snapshot(now, f == null ? Double.NaN : f.balance());
    }

    // ── changes ─────────────────────────────────────────────────────────

    /** {@code PATCH /api/accounts/{key}}: the registry decides, the feed and the ledger say whether the account is flat. */
    public AccountView patch(String key, AccountRegistry.Patch patch, String who) {
        AccountConfig after = registry.update(key, patch, who, this::notFlatReason);
        refreshManaged();
        PayoutTracker t = payouts.get(key);
        if (t != null) t.setPath(after.path());
        return view(key);
    }

    private String notFlatReason(String key) {
        AccountFeed f = feeds.get(key);
        String why = f == null ? null : f.notFlatReason();
        if (why != null) return why;
        String id = registry.get(key).id();
        return id.isEmpty() ? null : ledger.notFlatReason(id);
    }

    /** {@code POST /api/accounts/{key}/flatten}. @throws IllegalStateException when the account is not running */
    public void flatten(String key, String reason) {
        registry.get(key);   // 404 for an unknown key, before the 409 below
        AccountFeed f = feeds.get(key);
        if (f == null) throw new IllegalStateException("account " + key + " is not running in this engine");
        f.flatten(reason);
        registry.changeLog().append(clock.instant(), "dashboard", key, "flatten", "", reason);
    }

    // ── views ───────────────────────────────────────────────────────────

    public List<AccountView> views() {
        List<AccountView> out = new ArrayList<>();
        for (String k : registry.keys()) out.add(view(k));
        return out;
    }

    public List<Map<String, Object>> viewsAsApi() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AccountView v : views()) out.add(v.toApiMap());
        return out;
    }

    public AccountView view(String key) {
        AccountConfig a = registry.get(key);
        AccountFeed f = feeds.get(key);
        Instant now = clock.instant();
        PhaseTracker tracker = f == null ? null : f.phaseTracker();
        PhaseTracker.Snapshot ps = tracker == null ? null : tracker.snapshot(now);
        double balance = f == null ? Double.NaN : f.balance();
        if (ps != null && ps.sync() != null) payout(key).syncDays(ps.sync().days(), now);
        PayoutTracker.Snapshot pay = payout(key).snapshot(now, balance);
        if (Double.isNaN(balance)) balance = pay.balance();
        double todayPnl = ps != null ? ps.dayPnl() : f == null ? 0 : f.todayPnl();
        double openPnl = f == null ? 0 : f.openPnl();
        AccountView.PositionView pos = f == null ? null : f.position();
        if (pos == null && !a.id().isEmpty()) {
            FleetLedger.AccountSnapshot ls = ledger.snapshot(a.id());
            if (ls != null && !ls.positions().isEmpty()) {
                FleetLedger.LedgerPosition p = ls.positions().get(0);
                pos = new AccountView.PositionView(p.root(), p.side(), p.qty(), p.avgPrice(), p.since());
            }
        }
        int working = f == null ? 0 : f.workingOrders();
        double roomToMll = pay.roomToMll();
        AccountView.Status status;
        if (!a.enabled()) status = AccountView.Status.DISABLED;
        else if (a.paused()) status = AccountView.Status.PAUSED;
        else if (ps != null && ps.finished()) status = AccountView.Status.PHASE_DONE;
        else if (ps != null && ps.dayEnded()) status = ps.dayEndedAsWin() ? AccountView.Status.DAY_ENDED_WIN : AccountView.Status.DAY_ENDED_LOSS;
        else if (roomToMll <= 0 && f != null) status = AccountView.Status.BLOWN;
        else if (pos != null) status = AccountView.Status.TRADING;
        else status = AccountView.Status.FLAT;
        String mode = f != null ? f.mode()
                : a.strategy() == StrategyKind.TSS ? config.getString("tss.mode", "SHADOW").trim().toUpperCase(java.util.Locale.ROOT) : "LIVE";
        return new AccountView(a.key(), a.id(), displayName(a), a.strategy(), mode, a.phase(), a.path(), a.accountClass(), a.enabled(), a.paused(),
                balance, ps == null ? 0 : ps.phaseProfit(), todayPnl, openPnl, pay.mllFloor(), roomToMll,
                ps == null ? null : ps.dayLossRoom(), ps == null ? null : ps.dayWinRoom(),
                pos, working, status, pay, f == null ? null : f.lastDecision(), now,
                ps == null ? null : ps.handToday(), ps == null ? 0 : ps.handTradesToday(), ps == null || ps.sync() == null ? null : ps.sync().at());
    }

    private String displayName(AccountConfig a) {
        String n = a.id().isEmpty() ? null : ledger.displayName(a.id());
        return n == null || n.equals(a.id()) ? (a.id().isEmpty() ? "account " + a.key() : a.id()) : n;
    }

    /** One line for the boot summary. */
    public String describe() {
        return "accounts: " + registry.describe() + " | " + interlock.describe() + " | access " + registry.access().toApiMap();
    }
}
