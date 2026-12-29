package com.topstep.trading;

import com.topstep.trading.connector.TopstepConnector;
import com.topstep.trading.connector.TopstepCredentials;
import com.topstep.trading.connector.TradingConnector;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.domain.Trade;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.fleet.AccountConfig;
import com.topstep.trading.fleet.AccountFeed;
import com.topstep.trading.fleet.AccountRegistry;
import com.topstep.trading.fleet.Fleet;
import com.topstep.trading.fleet.FleetLedger;
import com.topstep.trading.fleet.OperatingWindows;
import com.topstep.trading.fleet.StrategyKind;
import com.topstep.trading.risk.PhaseTracker;
import com.topstep.trading.strategy.TradingSessionCalendar;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * V8 (docs/v8/MULTI_ACCOUNT_SPEC.md): one engine, N accounts under one Topstep login. One {@link LiveEngineRunner} per
 * enabled account with a strategy ({@code MM} = today's COMBINED path, {@code TSS} = the Tri-Session Scalp), all on
 * one login: the session connector logs in once, polls market data once per symbol and reads every account under the
 * login for the hedge interlock; each account has its own connector for its orders ({@link TopstepConnector#forAccount}).
 *
 * <p>Order of a start: login, every configured id through the guard and the class check ({@code verifyAccounts}; one
 * refusal stops the start), the fleet reconcile, then the runners one after another (the first subscribes and warms up,
 * the next ones replay what it received). An account assigned {@code NONE} is watched only: it is in the ledger and on
 * the dashboard, nothing trades it.
 *
 * <p>Every 5 s {@link #applyAssignments} compares what runs with what the registry says ({@code PATCH /api/accounts}):
 * a changed strategy or phase on a flat account disposes that account's runner and starts a fresh one (fresh state
 * file, phase at $0), {@code enabled=false} stops it (after a flatten), {@code paused} pauses it. Never mid-order: a
 * change waits until the account is flat.
 */
public final class FleetEngineRunner {

    /** Builds the connector of one account: a session child in production, a fake in tests. */
    public interface ConnectorFactory {
        TradingConnector connectorFor(AccountConfig account) throws Exception;
    }

    /** How long a runner may take to connect, load its history and subscribe (the backfill of the first one). */
    static final long RUNNER_START_TIMEOUT_MS = 20 * 60_000L;
    static final long ASSIGNMENT_TICK_SECONDS = 5;

    private final Fleet fleet;
    private final TopstepCredentials credentials;
    private final double startingBalance;
    private final RiskLimits riskLimits;
    private final Clock clock;
    private final Path stateDir;
    private final ConnectorFactory connectors;
    private final Supplier<List<FleetLedger.AccountSnapshot>> snapshots;
    private final AccountRegistry.AccountVerifier verifier;
    /** Production only: the login. Null in tests. */
    private volatile TopstepConnector session;

    /** One running account. */
    private static final class Slot {
        final AccountConfig account;
        final LiveEngineRunner runner;
        final Thread thread;
        Slot(AccountConfig account, LiveEngineRunner runner, Thread thread) {
            this.account = account;
            this.runner = runner;
            this.thread = thread;
        }
    }

    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private volatile LiveEngineRunner primary;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean starting = new AtomicBoolean(false);
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private volatile String startFailure;
    private volatile boolean connected;
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private ScheduledExecutorService ticker;
    private final Object assignmentLock = new Object();
    private final Map<String, String> waitingLogged = new ConcurrentHashMap<>();
    /** The strategy each key ran last (or was configured with at boot): a different one starts with a fresh state file. */
    private final Map<String, StrategyKind> lastStrategy = new ConcurrentHashMap<>();

    /** Production: credentials from the file, connectors from one session. */
    public FleetEngineRunner(Fleet fleet, double startingBalance, RiskLimits riskLimits) {
        this(fleet, requireCredentials(), startingBalance, riskLimits, Clock.systemUTC(),
                Path.of(System.getProperty("user.home"), "topstep-trading"), null, null, null);
    }

    private static TopstepCredentials requireCredentials() {
        LiveTradingDisabledException.requireEnabled();
        return TopstepCredentials.load();
    }

    /**
     * Tests: fake connectors, a scripted view of every account under the login, a verifier of your own.
     *
     * @param connectors null = one session from the credentials (production)
     */
    FleetEngineRunner(Fleet fleet, TopstepCredentials credentials, double startingBalance, RiskLimits riskLimits, Clock clock, Path stateDir,
                      ConnectorFactory connectors, Supplier<List<FleetLedger.AccountSnapshot>> snapshots, AccountRegistry.AccountVerifier verifier) {
        this.fleet = Objects.requireNonNull(fleet);
        this.credentials = credentials;
        this.startingBalance = startingBalance;
        this.riskLimits = riskLimits;
        this.clock = clock;
        this.stateDir = stateDir;
        this.connectors = connectors;
        this.snapshots = snapshots;
        this.verifier = verifier;
    }

    // ── start ───────────────────────────────────────────────────────────

    /** Blocks until {@link #stop()}; a failure before anything runs is in {@link #getStartFailure()}. */
    public void start() {
        if (running.get()) {
            System.out.println("Fleet engine already running");
            return;
        }
        starting.set(true);
        System.out.println("\n" + "=".repeat(60));
        System.out.println("STARTING LIVE TRADING MODE: FLEET (" + fleet.registry().describe() + ")");
        System.out.println("=".repeat(60));
        try {
            List<AccountConfig> accounts = fleet.registry().accounts();
            checkOneMm(accounts);

            ConnectorFactory factory = connectors;
            Supplier<List<FleetLedger.AccountSnapshot>> source = snapshots;
            AccountRegistry.AccountVerifier verify = verifier;
            if (factory == null) {
                // One login for every account: the session connector resolves the first enabled id (guarded) and keeps the token fresh.
                String first = fleet.registry().enabledIds().get(0);
                TopstepConnector s = new TopstepConnector(credentials.apiUrl, credentials.username, credentials.apiKey, first);
                System.out.println("Connecting to Topstep (one login for " + fleet.registry().enabledIds().size() + " account(s))...");
                s.connect();
                session = s;
                factory = a -> s.forAccount(a.id());
                source = () -> {
                    try {
                        return s.fetchFleetSnapshots();
                    } catch (Exception e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                };
                verify = s::verifyAccounts;
            }
            // Spec 2.1 / 2.5, invariant 6: every enabled id through the guard and the class check; one refusal stops the start.
            if (verify != null) fleet.registry().verifyWith(verify);
            System.out.println("✓ Every account id verified (" + fleet.registry().enabledIds().size() + ")");
            connected = true;

            // Spec 3.1: every account under the login into the ledger, now and every hedge.reconcileSeconds.
            if (source != null) {
                fleet.startReconcile(source);
                System.out.println("✓ Fleet reconcile started (" + fleet.interlock().describe() + ")");
            }
            fleet.setFlattener((accountId, reason) -> {
                Slot slot = slotById(accountId);
                if (slot == null) {
                    System.err.println("[FLEET] cannot flatten " + accountId + ": no runner for it (" + reason + ")");
                    return;
                }
                slot.runner.flattenAccount("HEDGE: " + reason);
            });

            // The MM account starts first and is the primary (the legacy views show it); the others follow in key order.
            List<AccountConfig> ordered = new ArrayList<>();
            for (AccountConfig a : accounts) if (a.enabled() && a.strategy() == StrategyKind.MM) ordered.add(a);
            for (AccountConfig a : accounts) if (!ordered.contains(a)) ordered.add(a);
            for (AccountConfig a : ordered) {
                lastStrategy.put(a.key(), a.strategy());
                if (a.enabled() && a.strategy() != StrategyKind.NONE) startSlot(a, factory);
                else fleet.bind(a.key(), watchedFeed(a));
            }
            if (primary != null) fleet.setEventBus(primary.getEventBusForTest());
            ticker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "fleet-assignments");
                t.setDaemon(true);
                return t;
            });
            final ConnectorFactory f = factory;
            ticker.scheduleAtFixedRate(() -> applyAssignments(f), ASSIGNMENT_TICK_SECONDS, ASSIGNMENT_TICK_SECONDS, TimeUnit.SECONDS);
            running.set(true);
            starting.set(false);
            System.out.println("\n" + "✓".repeat(60));
            System.out.println("✓ FLEET ENGINE STARTED - " + slots.size() + " account(s) trading, " + (accounts.size() - slots.size()) + " watched ✓");
            System.out.println("✓".repeat(60) + "\n");
            shutdownLatch.await();
        } catch (Exception e) {
            EngineTelemetry.error("FleetEngineRunner.start", e);
            System.err.println("\n❌ FATAL ERROR: " + e.getMessage());
            startFailure = e.getMessage() != null ? e.getMessage() : e.toString();
            starting.set(false);
            stopEverything("Fatal error during startup");
        }
    }

    /** Model 1's V7 stack is one per process: at most one account may run MM. */
    private static void checkOneMm(List<AccountConfig> accounts) {
        List<String> mm = new ArrayList<>();
        for (AccountConfig a : accounts) if (a.enabled() && a.strategy() == StrategyKind.MM) mm.add(a.key());
        if (mm.size() > 1) {
            throw new IllegalStateException("accounts " + mm + " are all MM: one engine runs model 1 (its V7 stack) on one account at a time;"
                    + " give the others TSS or NONE");
        }
    }

    private void startSlot(AccountConfig a, ConnectorFactory factory) throws Exception {
        boolean first = primary == null;
        TradingConnector c = factory.connectorFor(a);
        Path orders = stateDir.resolve("engine-orders." + a.key() + ".txt");
        LiveEngineRunner r = new LiveEngineRunner(startingBalance, riskLimits, credentials, c, clock, orders, fleet, a, first);
        if (first) primary = r;
        Thread t = new Thread(r::start, "LIVE-" + a.key());
        t.setDaemon(false);
        Slot slot = new Slot(a, r, t);
        slots.put(a.key(), slot);
        fleet.bind(a.key(), r.fleetFeed());
        t.start();
        long end = System.currentTimeMillis() + RUNNER_START_TIMEOUT_MS;
        while (!r.isRunning() && r.getStartFailure() == null && System.currentTimeMillis() < end) Thread.sleep(20);
        if (r.getStartFailure() != null) {
            slots.remove(a.key());
            throw new IllegalStateException("account " + a.key() + " did not start: " + r.getStartFailure());
        }
        if (!r.isRunning()) {
            slots.remove(a.key());
            r.emergencyShutdown("start timed out");
            throw new IllegalStateException("account " + a.key() + " did not start within " + RUNNER_START_TIMEOUT_MS / 60_000 + " minutes");
        }
        if (a.paused()) r.pause();
        System.out.println("✓ account " + a.key() + " runs " + a.strategy() + " (" + r.fleetMode() + ")");
    }

    /** An account the engine does not trade: on the dashboard with its balance and whatever the ledger shows. */
    private AccountFeed watchedFeed(AccountConfig a) {
        return new AccountFeed() {
            @Override public double startingBalance() {
                return a.accountClass() == com.topstep.trading.fleet.AccountClass.XFA ? 0 : 50_000;
            }
            @Override public double balance() {
                TopstepConnector s = session;
                return s == null ? Double.NaN : s.lastKnownBalance(a.id());
            }
            @Override public String notFlatReason() { return fleet.ledger().notFlatReason(a.id()); }
            @Override public void flatten(String reason) {
                throw new IllegalStateException("account " + a.key() + " is not run by this engine (strategy NONE or disabled): close it in TopstepX");
            }
            @Override public Instant asOf() { return clock.instant(); }
        };
    }

    private Slot slotById(String accountId) {
        for (Slot s : slots.values()) if (s.account.id().equalsIgnoreCase(accountId)) return s;
        AccountConfig c = fleet.registry().byId(accountId).orElse(null);
        return c == null ? null : slots.get(c.key());
    }

    // ── assignments (spec 2.4): what runs follows the registry, at the next tick, never mid-order ──

    void applyAssignments(ConnectorFactory factory) {
        if (!running.get() || stopping.get()) return;
        synchronized (assignmentLock) {
            for (AccountConfig want : fleet.registry().accounts()) {
                try {
                    applyOne(want, factory);
                } catch (Exception e) {
                    EngineTelemetry.error("FleetEngineRunner.applyAssignments", e);
                    System.err.println("[FLEET] account " + want.key() + ": assignment not applied: " + e.getMessage());
                }
            }
        }
    }

    private void applyOne(AccountConfig want, ConnectorFactory factory) throws Exception {
        Slot have = slots.get(want.key());
        boolean shouldRun = want.enabled() && want.strategy() != StrategyKind.NONE;
        if (have == null) {
            if (shouldRun) {
                System.out.println("[FLEET] account " + want.key() + " assigned " + want.strategy() + ": starting it");
                freshStateIfChanged(want);
                startSlot(want, factory);
            }
            return;
        }
        boolean same = shouldRun && have.account.strategy() == want.strategy() && have.account.phase() == want.phase();
        if (same) {
            if (want.paused() && !have.runner.isPaused()) have.runner.pause();
            if (!want.paused() && have.runner.isPaused() && !have.runner.isKillSwitchActive()) have.runner.resume();
            return;
        }
        AccountFeed feed = fleet.feed(want.key());
        String busy = feed == null ? null : feed.notFlatReason();
        if (busy != null) {
            if (!want.enabled()) {
                // Kill = flatten, then disable (dashboard deviation 5); the change is applied once the account is flat.
                if (!"flattening".equals(waitingLogged.get(want.key()))) {
                    System.out.println("[FLEET] account " + want.key() + " disabled while " + busy + ": flattening first");
                    waitingLogged.put(want.key(), "flattening");
                }
                have.runner.flattenAccount("account " + want.key() + " disabled");
            } else if (!busy.equals(waitingLogged.get(want.key()))) {
                System.out.println("[FLEET] account " + want.key() + ": " + describeChange(have.account, want) + " waits until it is flat (" + busy + ")");
                waitingLogged.put(want.key(), busy);
            }
            return;
        }
        waitingLogged.remove(want.key());
        System.out.println("[FLEET] account " + want.key() + ": " + describeChange(have.account, want) + " (flat, applied now)");
        boolean wasPrimary = have.runner == primary;
        disposeSlot(have, "assignment changed");
        if (wasPrimary) primary = null;   // the next runner registers with the facade
        if (shouldRun) {
            freshStateIfChanged(want);
            startSlot(want, factory);
        } else {
            fleet.bind(want.key(), watchedFeed(want));
        }
        if (primary == null && !slots.isEmpty()) primary = slots.values().iterator().next().runner;
        if (primary != null) fleet.setEventBus(primary.getEventBusForTest());
    }

    private static String describeChange(AccountConfig from, AccountConfig to) {
        if (!to.enabled()) return "disabled";
        if (from.strategy() != to.strategy()) return "strategy " + from.strategy() + " -> " + to.strategy();
        if (from.phase() != to.phase()) return "phase " + from.phase() + " -> " + to.phase();
        return "assignment changed";
    }

    /** Spec 2.4: only a changed strategy resets the phase; a pause, a disable or a phase change keeps the files (the tracker handles a phase change itself). */
    private void freshStateIfChanged(AccountConfig a) {
        StrategyKind before = lastStrategy.put(a.key(), a.strategy());
        if (before != null && before != a.strategy()) freshState(a);
    }

    /**
     * Spec 2.4: a strategy change starts a fresh state file. The files of the strategy about to start are kept as
     * {@code <file>.<time>.bak}, so nothing of an earlier run of it counts (its phase profit starts at $0).
     */
    private void freshState(AccountConfig a) {
        List<Path> files = new ArrayList<>();
        if (a.strategy() == StrategyKind.MM) {
            files.add(PhaseTracker.stateFile(stateDir, "combined", a.key()));
        } else if (a.strategy() == StrategyKind.TSS) {
            files.add(stateDir.resolve("tss." + a.key() + ".state"));
            files.add(PhaseTracker.stateFile(stateDir, LiveEngineRunner.TSS_PHASE_PREFIX, a.key()));
        }
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneOffset.UTC).format(clock.instant());
        for (Path f : files) {
            if (!Files.exists(f)) continue;
            try {
                Files.move(f, f.resolveSibling(f.getFileName() + "." + stamp + ".bak"));
                System.out.println("[FLEET] " + f.getFileName() + " set aside as ." + stamp + ".bak: the phase of account " + a.key() + " starts at $0");
            } catch (IOException e) {
                EngineTelemetry.error("FleetEngineRunner.freshState", e);
                System.err.println("[FLEET] WARNING cannot set aside " + f + ": " + e.getMessage());
            }
        }
    }

    private void disposeSlot(Slot slot, String why) {
        slots.remove(slot.account.key());
        fleet.unbind(slot.account.key());
        try {
            slot.runner.stop();
        } catch (RuntimeException e) {
            EngineTelemetry.error("FleetEngineRunner.dispose", e);
        }
        try {
            slot.thread.join(15_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        System.out.println("[FLEET] account " + slot.account.key() + " runner stopped (" + why + ")");
    }

    // ── controls (the facade's) ─────────────────────────────────────────

    public void pause() { for (Slot s : slots.values()) s.runner.pause(); }

    public void resume() { for (Slot s : slots.values()) s.runner.resume(); }

    public void activateKillSwitch(String reason) { for (Slot s : slots.values()) s.runner.activateKillSwitch(reason); }

    public void resetKillSwitch() { for (Slot s : slots.values()) s.runner.resetKillSwitch(); }

    public void flattenAllPositions(String reason) { for (Slot s : slots.values()) s.runner.flattenAllPositions(reason); }

    public void emergencyShutdown(String reason) {
        activateKillSwitch(reason);
        stopEverything(reason);
    }

    public void stop() { stopEverything("Engine stop requested"); }

    private void stopEverything(String reason) {
        if (!stopping.compareAndSet(false, true)) return;
        running.set(false);
        if (ticker != null) ticker.shutdownNow();
        fleet.stopReconcile();
        for (Slot s : new ArrayList<>(slots.values())) {
            try {
                s.runner.emergencyShutdown(reason);
            } catch (RuntimeException e) {
                EngineTelemetry.error("FleetEngineRunner.stop", e);
            }
            slots.remove(s.account.key());
        }
        for (String k : fleet.registry().keys()) fleet.unbind(k);
        fleet.setFlattener(null);
        TopstepConnector s = session;
        if (s != null) {
            try {
                s.disconnect();
            } catch (RuntimeException e) {
                EngineTelemetry.error("FleetEngineRunner.disconnect", e);
            }
        }
        shutdownLatch.countDown();
        System.out.println("\n✓ Fleet engine stopped (" + reason + ")");
    }

    // ── read ────────────────────────────────────────────────────────────

    public boolean isRunning() { return running.get(); }
    public boolean isStarting() { return starting.get(); }
    public String getStartFailure() { return startFailure; }
    public boolean isPaused() {
        if (slots.isEmpty()) return false;
        for (Slot s : slots.values()) if (!s.runner.isPaused()) return false;
        return true;
    }
    public boolean isKillSwitchActive() {
        for (Slot s : slots.values()) if (s.runner.isKillSwitchActive()) return true;
        return false;
    }
    /** The runner that registered with the facade (legacy single-account views); null before the start. */
    public LiveEngineRunner primary() { return primary; }
    public LiveEngineRunner runnerOf(String key) {
        Slot s = slots.get(key);
        return s == null ? null : s.runner;
    }
    public List<String> runningKeys() { return new ArrayList<>(slots.keySet()); }

    /** Wait until the login and the account checks passed, the start failed, or the time is up. */
    void awaitConnectedOrFailed(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        try {
            while (startFailure == null && !connected && System.currentTimeMillis() < end) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The CLI's LIVE mode with {@code accounts.keys} set (the dashboard goes through {@link EngineFacade#startLive()}). */
    public static void run() {
        Fleet fleet = EngineFacade.getInstance().getFleet();
        FleetEngineRunner runner = new FleetEngineRunner(fleet, 50_000.0, com.topstep.trading.strategy.stdvote.ScalpConfig.activeRiskLimits());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nReceived shutdown signal...");
            runner.emergencyShutdown("System shutdown signal");
        }));
        runner.start();
        if (runner.getStartFailure() != null) throw new IllegalStateException(runner.getStartFailure());
    }

    // ── GET /api/strategies/today  (dashboard deviation 1) ───────────────

    /** One {@code StrategyDay} per strategy (MM, TSS): accounts, windows, today's decisions and legs. */
    public List<Map<String, Object>> strategiesToday() {
        Instant now = clock.instant();
        LocalDate today = TradingSessionCalendar.sessionDate(now);
        List<Map<String, Object>> out = new ArrayList<>();
        for (StrategyKind kind : List.of(StrategyKind.MM, StrategyKind.TSS)) {
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("strategy", kind.name());
            List<String> keys = new ArrayList<>();
            for (AccountConfig a : fleet.registry().accounts()) if (a.enabled() && a.strategy() == kind) keys.add(a.key());
            day.put("accounts", keys);
            day.put("windows", windows(kind));
            List<Map<String, Object>> decisions = new ArrayList<>();
            List<Map<String, Object>> legs = new ArrayList<>();
            for (String key : keys) {
                Slot s = slots.get(key);
                if (s == null) continue;
                for (GateDecisionEvent e : s.runner.recentDecisions()) {
                    Instant at = e.getCandleTime() != null ? e.getCandleTime() : e.getTimestamp();
                    if (!TradingSessionCalendar.sessionDate(at).equals(today)) continue;
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("at", at.toString());
                    d.put("account", key);
                    d.put("text", e.getGate() + ": " + e.getReason());
                    decisions.add(d);
                    String gate = e.getGate() == null ? "" : e.getGate();
                    if (gate.equals("HEDGE") || gate.equals("TSS_SKIP_GATE")) {
                        legs.add(leg(at, key, windowLabel(kind, at), null, 0, null, null, null, "BLOCKED", kind == StrategyKind.TSS && "SHADOW".equals(s.runner.fleetMode()), e.getReason()));
                    } else if (gate.startsWith("TSS_SKIP_")) {
                        legs.add(leg(at, key, windowLabel(kind, at), null, 0, null, null, null, "SKIPPED", "SHADOW".equals(s.runner.fleetMode()), e.getReason()));
                    }
                }
                boolean shadow = kind == StrategyKind.TSS && "SHADOW".equals(s.runner.fleetMode());
                List<Trade> trades = new ArrayList<>(s.runner.getExecutionEngine().getCompletedTrades());
                if (kind == StrategyKind.TSS) trades.addAll(s.runner.tssShadowTrades());
                for (Trade t : trades) {
                    Instant at = t.getEntryTime() != null ? t.getEntryTime() : t.getExitTime();
                    if (at == null || !TradingSessionCalendar.sessionDate(at).equals(today)) continue;
                    String note = t.getNotes() == null ? "" : t.getNotes();
                    boolean isShadow = note.contains("SHADOW");
                    String outcome = note.contains("TARGET") ? "TARGET" : note.contains("STOP") ? "STOP"
                            : note.contains("FLAT_BY") || note.contains("TIMEOUT") || note.contains("held") ? "TIMEOUT"
                            : t.getRealizedPnL() >= 0 ? "TARGET" : "STOP";
                    legs.add(leg(at, key, windowLabel(kind, at), t.getSide() == com.topstep.trading.domain.OrderSide.BUY ? "LONG" : "SHORT",
                            t.getQuantity(), t.getEntryPrice(), t.getExitPrice(), t.getRealizedPnL(), outcome, isShadow || shadow, note));
                }
                var pos = fleet.feed(key) == null ? null : fleet.feed(key).position();
                if (pos != null) {
                    legs.add(leg(pos.since() == null ? now : pos.since(), key, windowLabel(kind, pos.since() == null ? now : pos.since()),
                            pos.side().name(), pos.qty(), pos.avgPrice(), null, fleet.feed(key).openPnl(), "OPEN", false, "open"));
                }
            }
            legs.sort((a, b) -> String.valueOf(a.get("at")).compareTo(String.valueOf(b.get("at"))));
            day.put("decisions", decisions);
            day.put("legs", legs);
            day.put("asOf", now.toString());
            out.add(day);
        }
        return out;
    }

    private List<Map<String, Object>> windows(StrategyKind kind) {
        List<Map<String, Object>> out = new ArrayList<>();
        OperatingWindows w = fleet.interlock().windowOf(kind);
        if (w.isAny()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", kind == StrategyKind.MM ? "Regular session" : "Any time");
            m.put("startEt", "00:00");
            m.put("endEt", "24:00");
            m.put("enabled", true);
            out.add(m);
            return out;
        }
        for (OperatingWindows.Window win : w.windows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", kind == StrategyKind.MM ? "Regular session" : tssWindowName(win.start()));
            m.put("startEt", win.start().toString());
            m.put("endEt", win.end().toString());
            m.put("enabled", true);
            out.add(m);
        }
        if (kind == StrategyKind.TSS && out.stream().noneMatch(m -> "LONDON_CLOSE".equals(m.get("label")))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", "LONDON_CLOSE");
            m.put("startEt", "10:45");
            m.put("endEt", "11:30");
            m.put("enabled", false);
            out.add(m);
        }
        return out;
    }

    private static String tssWindowName(java.time.LocalTime start) {
        if (start.equals(java.time.LocalTime.of(20, 0))) return "ASIA_OPEN";
        if (start.equals(java.time.LocalTime.of(3, 0))) return "LONDON_OPEN";
        if (start.equals(java.time.LocalTime.of(10, 45))) return "LONDON_CLOSE";
        if (start.equals(java.time.LocalTime.of(9, 30))) return "NY_AM";
        if (start.equals(java.time.LocalTime.of(15, 30))) return "NY_PM_CLOSE";
        return start.toString();
    }

    private String windowLabel(StrategyKind kind, Instant at) {
        java.time.LocalTime et = at.atZone(OperatingWindows.ET).toLocalTime();
        if (kind == StrategyKind.MM) {
            int m = et.getMinute() < 30 ? 0 : 30;
            return String.format(Locale.ROOT, "%02d:%02d", et.getHour(), m);
        }
        for (OperatingWindows.Window w : fleet.interlock().windowOf(kind).windows()) {
            if (w.contains(et)) return tssWindowName(w.start());
        }
        return et.toString().substring(0, 5);
    }

    private static Map<String, Object> leg(Instant at, String account, String window, String side, int qty, Double entry, Double exit,
                                           Double pnl, String outcome, boolean shadow, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", at.toString());
        m.put("account", account);
        m.put("window", window);
        m.put("side", side);
        m.put("qty", qty);
        m.put("entry", entry);
        m.put("exit", exit);
        m.put("pnl", pnl);
        m.put("outcome", outcome);
        m.put("shadow", shadow);
        m.put("note", note);
        return m;
    }
}
