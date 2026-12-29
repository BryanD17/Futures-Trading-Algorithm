package com.topstep.trading;

import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Position;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.domain.Trade;
import com.topstep.trading.execution.ExecutionEngine;
import com.topstep.trading.lifecycle.AccountLifecycle;
import com.topstep.trading.lifecycle.AccountPhase;
import com.topstep.trading.lifecycle.RiskZone;
import com.topstep.trading.risk.PhaseAwareRiskCalculator;
import com.topstep.trading.risk.PropFirmRiskEngine;
import com.topstep.trading.risk.RiskProfile;
import com.topstep.trading.strategy.TradingStrategy;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Facade for accessing the trading engine from external components (API, dashboard).
 *
 * This singleton provides a clean interface for:
 * - Querying account state, positions, trades
 * - Starting/stopping/pausing the engine
 * - Checking risk status
 *
 * Week 3: Used by api-backend controllers to expose engine state.
 */
public class EngineFacade {

    private static EngineFacade instance;

    // Operating mode
    public enum Mode {
        BACKTEST,
        SIM,
        LIVE,
        STOPPED
    }

    private Mode currentMode = Mode.STOPPED;

    // Core components (injected by runners)
    private AccountState accountState;
    private ExecutionEngine executionEngine;
    private RiskLimits riskLimits;
    // Profile limits captured at engine start; the dashboard risk-settings
    // endpoint can never loosen beyond these.
    private RiskLimits baselineRiskLimits;
    private TradingStrategy strategy;
    private PropFirmRiskEngine riskEngine;
    private SimEngineRunner simRunner;
    private LiveEngineRunner liveRunner;
    /** V8: the N-account engine when {@code accounts.keys} is configured; its primary runner is {@link #liveRunner}. */
    private FleetEngineRunner fleetRunner;

    // Chart-in-memory: registered by LiveEngineRunner / SimEngineRunner at
    // start. BACKTEST registers nothing, so the getter lazily returns an
    // EMPTY engine — API consumers then see the honest empty shape
    // (no candles, warm=false) instead of a null/500.
    private com.topstep.trading.chart.ChartEngine chartEngine;

    // Convex Payoff Optimization Layer
    private AccountLifecycle accountLifecycle;
    private RiskProfile activeRiskProfile;
    private PhaseAwareRiskCalculator phaseAwareRiskCalculator;

    /**
     * V5 Agent 01: the ONE engine configuration, loaded exactly once when the
     * facade is constructed (api-backend constructs it at Spring startup, so
     * both {@code ./gradlew bootRun} and {@code java -jar api-backend-*.jar}
     * load ${user.home}/topstep-trading/engine.properties here) and injected
     * into every runner / factory through {@link com.topstep.trading.config.EngineConfig#current()}.
     */
    private final com.topstep.trading.config.EngineConfig engineConfig;

    /**
     * Private constructor for singleton.
     */
    private EngineFacade() {
        this.engineConfig = loadAndLogEngineConfig();
    }

    /**
     * Load (or reuse, when something already loaded it in this JVM) the
     * EngineConfig, install it as THE config and print the EFFECTIVE ENGINE
     * CONFIG table (rule R9).
     */
    public static com.topstep.trading.config.EngineConfig loadAndLogEngineConfig() {
        com.topstep.trading.config.EngineConfig cfg = com.topstep.trading.config.EngineConfig.current();
        System.out.println(cfg.formatBootTable());
        return cfg;
    }

    /** The effective engine configuration (GET /api/status -> effectiveConfig). */
    public com.topstep.trading.config.EngineConfig getEngineConfig() {
        return engineConfig;
    }

    /**
     * Get the singleton instance.
     */
    public static synchronized EngineFacade getInstance() {
        if (instance == null) {
            instance = new EngineFacade();
        }
        return instance;
    }

    /**
     * Initialize the facade with engine components.
     * Called by SimEngineRunner or BacktestRunner when starting.
     */
    public void initialize(
            Mode mode,
            AccountState accountState,
            ExecutionEngine executionEngine,
            RiskLimits riskLimits,
            TradingStrategy strategy,
            PropFirmRiskEngine riskEngine) {

        this.currentMode = mode;
        this.accountState = accountState;
        this.executionEngine = executionEngine;
        this.riskLimits = riskLimits;
        this.baselineRiskLimits = riskLimits;
        this.strategy = strategy;
        this.riskEngine = riskEngine;
    }

    /**
     * Register the SIM runner for control operations.
     */
    public void setSimRunner(SimEngineRunner simRunner) {
        this.simRunner = simRunner;
    }

    /**
     * Register the LIVE runner for control operations.
     */
    public void setLiveRunner(LiveEngineRunner liveRunner) {
        this.liveRunner = liveRunner;
    }

    /**
     * Register the running engine's ChartEngine (called by the runners).
     */
    public synchronized void setChartEngine(com.topstep.trading.chart.ChartEngine chartEngine) {
        this.chartEngine = chartEngine;
    }

    /**
     * The engine's in-memory chart (30m candles + OTE overlay per symbol).
     * Non-null in LIVE and SIM (registered by the runners at start). In
     * BACKTEST/STOPPED modes nothing registers one, so an empty ChartEngine
     * is lazily created and returned — never null.
     */
    public synchronized com.topstep.trading.chart.ChartEngine getChartEngine() {
        if (chartEngine == null) {
            chartEngine = new com.topstep.trading.chart.ChartEngine();
        }
        return chartEngine;
    }

    /**
     * The running engine's ICT detection library (V4 Agent 02). Registered by
     * the runners alongside the ChartEngine and dropped with it, so the API
     * never serves a stopped engine's stale detections.
     */
    private com.topstep.trading.ictlib.IctLibEngine ictLibEngine;

    /** Register the running engine's ICT library (called by the runners). */
    public synchronized void setIctLibEngine(
            com.topstep.trading.ictlib.IctLibEngine engine) {
        this.ictLibEngine = engine;
    }

    /**
     * The ICT detection library. Never null — with no runner registered an
     * empty library is created, so the API returns the honest empty shape
     * exactly as {@link #getChartEngine()} does.
     */
    public synchronized com.topstep.trading.ictlib.IctLibEngine getIctLibEngine() {
        if (ictLibEngine == null) {
            ictLibEngine = new com.topstep.trading.ictlib.IctLibEngine();
        }
        return ictLibEngine;
    }

    /**
     * The confluence stack (V4 Agent 07). Read-only aggregation of every
     * source; it gates nothing. Registered by the runners and dropped with the
     * rest so the API never serves a stopped engine's stale reads.
     */
    private com.topstep.trading.confluence.ConfluenceService confluenceService;

    /** Register the running engine's confluence service (called by the runners). */
    public synchronized void setConfluenceService(
            com.topstep.trading.confluence.ConfluenceService service) {
        this.confluenceService = service;
    }

    /** Never null — an unwired service answers UNKNOWN for everything. */
    public synchronized com.topstep.trading.confluence.ConfluenceService getConfluenceService() {
        if (confluenceService == null) {
            confluenceService = new com.topstep.trading.confluence.ConfluenceService();
        }
        return confluenceService;
    }

    // ==================== V8: fleet (accounts, hedge interlock, payout) ====================

    /**
     * V8 (docs/v8/MULTI_ACCOUNT_SPEC.md): the account registry, the fleet ledger, the hedge interlock and the payout
     * trackers. Created on first use from the engine configuration and {@code ~/topstep-trading}; an invalid account
     * configuration throws here with the reason, so {@link #startLive()} refuses to start on it.
     */
    private volatile com.topstep.trading.fleet.Fleet fleet;

    /** Never null; throws {@link IllegalStateException} when the account configuration is invalid. */
    public com.topstep.trading.fleet.Fleet getFleet() {
        com.topstep.trading.fleet.Fleet f = fleet;
        if (f == null) {
            synchronized (this) {
                if (fleet == null) {
                    fleet = com.topstep.trading.fleet.Fleet.create(engineConfig, EngineFacade::liveAccountIdOrEmpty,
                            java.nio.file.Path.of(com.topstep.trading.config.EngineConfigLoader.userHome(), "topstep-trading"));
                    System.out.println("[FLEET] " + fleet.describe());
                }
                f = fleet;
            }
        }
        return f;
    }

    /** Tests: install a fleet built on a temporary directory (or null to rebuild on the next use). */
    public synchronized void setFleet(com.topstep.trading.fleet.Fleet f) {
        this.fleet = f;
    }

    /** Today's single account id for the registry's fallback: read only when LIVE is enabled (V7 H5), else empty. */
    private static String liveAccountIdOrEmpty() {
        if (!LiveTradingDisabledException.isLiveEnabled()) return "";
        try {
            return com.topstep.trading.connector.TopstepCredentials.load().accountId;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** V8: the running single account reports to the fleet under the registry's first key until PR 4 runs N accounts. */
    private void bindSingleAccount(AccountState state, ExecutionEngine exec, LiveEngineRunner live, String mode) {
        try {
            com.topstep.trading.fleet.Fleet f = getFleet();
            String key = f.registry().keys().get(0);
            f.bind(key, new com.topstep.trading.fleet.AccountFeed() {
                @Override public double startingBalance() { return state.getStartingBalance(); }
                @Override public double balance() { return state.getCurrentBalance(); }
                @Override public double todayPnl() { return state.getNetDailyPnl() - state.getUnrealizedPnL(); }
                @Override public double openPnl() { return state.getUnrealizedPnL(); }
                @Override public com.topstep.trading.risk.PhaseTracker phaseTracker() {
                    com.topstep.trading.risk.CombinedLimits c = live == null ? null : live.getCombinedLimits();
                    return c == null ? null : c.tracker();
                }
                @Override public com.topstep.trading.fleet.AccountView.PositionView position() {
                    for (Position p : state.getPositions().values()) {
                        if (p.isFlat()) continue;
                        return new com.topstep.trading.fleet.AccountView.PositionView(p.getSymbol(),
                                com.topstep.trading.fleet.Side.ofLong(p.isLong()), Math.abs(p.getQuantity()), p.getAvgEntryPrice(), p.getOpenedAt());
                    }
                    return null;
                }
                @Override public int workingOrders() { return exec == null ? 0 : exec.getActiveOrders().size(); }
                @Override public void flatten(String reason) {
                    if (live == null) throw new IllegalStateException("Flatten only available in LIVE mode");
                    live.flattenAllPositions(reason);
                }
                @Override public String mode() { return mode; }
            });
            if (live != null) f.setFlattener((accountId, reason) -> live.flattenAllPositions("HEDGE: " + reason));
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("EngineFacade.bindSingleAccount", e);
        }
    }

    private void unbindAccounts() {
        com.topstep.trading.fleet.Fleet f = fleet;
        if (f == null) return;
        for (String k : f.registry().keys()) f.unbind(k);
        f.setFlattener(null);
    }

    // ==================== Control Operations ====================

    /**
     * Start SIM mode.
     */
    public synchronized void startSim() {
        if (currentMode == Mode.SIM && simRunner != null && simRunner.isRunning()) {
            throw new IllegalStateException("SIM mode already running");
        }
        if (liveActive()) {
            throw new IllegalStateException("Cannot start SIM while LIVE is running");
        }

        // Create and start new SIM runner in background thread
        simRunner = new SimEngineRunner();
        initialize(Mode.SIM,
                simRunner.getAccountState(),
                simRunner.getExecutionEngine(),
                simRunner.getRiskLimits(),
                null, // Strategy reference not needed by API
                null  // RiskEngine reference not needed by API
        );

        bindSingleAccount(simRunner.getAccountState(), simRunner.getExecutionEngine(), null, "SIM");   // V8

        Thread simThread = new Thread(() -> {
            simRunner.start();
        }, "SIM-Engine-Thread");
        simThread.setDaemon(false);
        simThread.start();

        // Give it a moment to start
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** LIVE is running, or still connecting / loading history. */
    private boolean liveActive() {
        if (currentMode != Mode.LIVE) return false;
        FleetEngineRunner f = fleetRunner;
        if (f != null) return f.isRunning() || f.isStarting();
        return liveRunner != null && (liveRunner.isRunning() || liveRunner.isStarting());
    }

    /** LIVE is connecting / loading history and does not trade yet. */
    public boolean isStarting() {
        if (currentMode != Mode.LIVE) return false;
        FleetEngineRunner f = fleetRunner;
        if (f != null) return f.isStarting();
        LiveEngineRunner r = liveRunner;
        return r != null && r.isStarting();
    }

    /** V8: the N-account engine, or null when LIVE runs one account (or nothing). */
    public FleetEngineRunner getFleetRunner() { return fleetRunner; }

    /**
     * Start LIVE mode: the owner's Topstep account through the TopstepX API.
     *
     * @throws LiveTradingDisabledException unless {@code live.enabled=true}
     * @throws IllegalStateException when LIVE / SIM already runs, credentials are
     *         missing, or TopstepX refused the login or the account guard the account
     */
    public synchronized void startLive() {
        LiveTradingDisabledException.requireEnabled();
        if (liveActive()) {
            throw new IllegalStateException("LIVE mode already running");
        }
        if (currentMode == Mode.SIM && simRunner != null && simRunner.isRunning()) {
            throw new IllegalStateException("Cannot start LIVE while SIM is running. Stop SIM first.");
        }

        // V8: an invalid account configuration (spec 2.1 / 2.5) stops the start here, before any connection.
        com.topstep.trading.fleet.Fleet f = getFleet();
        if (f.registry().isConfiguredByKeys()) {
            startFleet(f);
            return;
        }

        // Create and start new LIVE runner in background thread
        liveRunner = new LiveEngineRunner();
        initialize(Mode.LIVE,
                liveRunner.getAccountState(),
                liveRunner.getExecutionEngine(),
                liveRunner.getRiskLimits(),
                null, // Strategy reference not needed by API
                null  // RiskEngine reference not needed by API
        );

        // Wire lifecycle components from LiveEngineRunner for dashboard access
        this.accountLifecycle = liveRunner.getLifecycle();
        this.phaseAwareRiskCalculator = liveRunner.getRiskCalculator();
        this.activeRiskProfile = liveRunner.getRiskProfile();
        bindSingleAccount(liveRunner.getAccountState(), liveRunner.getExecutionEngine(), liveRunner, "LIVE");   // V8

        Thread liveThread = new Thread(() -> {
            liveRunner.start();
        }, "LIVE-Engine-Thread");
        liveThread.setDaemon(false);
        liveThread.start();

        // Login + account guard happen first; report their refusal to the caller
        // (below the dashboard's 10 s request timeout).
        liveRunner.awaitConnectedOrFailed(8_000);
        String failure = liveRunner.getStartFailure();
        if (failure != null) {
            liveRunner = null;
            currentMode = Mode.STOPPED;
            throw new IllegalStateException("LIVE did not start: " + failure);
        }
    }

    /**
     * V8: {@code accounts.keys} is set — one engine, N accounts, one login. The primary runner registers the legacy
     * views itself once it is up; the fleet views come from {@link #getFleet()}.
     */
    private void startFleet(com.topstep.trading.fleet.Fleet f) {
        FleetEngineRunner runner = new FleetEngineRunner(f, 50_000.0, com.topstep.trading.strategy.stdvote.ScalpConfig.activeRiskLimits());
        fleetRunner = runner;
        liveRunner = null;
        currentMode = Mode.LIVE;
        Thread t = new Thread(runner::start, "LIVE-Fleet-Thread");
        t.setDaemon(false);
        t.start();
        runner.awaitConnectedOrFailed(8_000);
        String failure = runner.getStartFailure();
        if (failure != null) {
            fleetRunner = null;
            currentMode = Mode.STOPPED;
            throw new IllegalStateException("LIVE did not start: " + failure);
        }
    }

    /**
     * Pause SIM mode.
     */
    public synchronized void pauseSim() {
        if (currentMode != Mode.SIM) {
            throw new IllegalStateException("Not in SIM mode");
        }
        if (simRunner == null) {
            throw new IllegalStateException("SIM runner not initialized");
        }

        simRunner.pause();
    }

    /**
     * Pause LIVE mode.
     */
    public synchronized void pauseLive() {
        if (currentMode != Mode.LIVE) {
            throw new IllegalStateException("Not in LIVE mode");
        }
        if (fleetRunner != null) {
            fleetRunner.pause();
            return;
        }
        if (liveRunner == null) {
            throw new IllegalStateException("LIVE runner not initialized");
        }

        liveRunner.pause();
    }

    /**
     * Pause current mode (SIM or LIVE).
     */
    public synchronized void pause() {
        if (currentMode == Mode.SIM) {
            pauseSim();
        } else if (currentMode == Mode.LIVE) {
            pauseLive();
        } else {
            throw new IllegalStateException("No engine running to pause");
        }
    }

    /**
     * Resume SIM mode.
     */
    public synchronized void resumeSim() {
        if (currentMode != Mode.SIM) {
            throw new IllegalStateException("Not in SIM mode");
        }
        if (simRunner == null) {
            throw new IllegalStateException("SIM runner not initialized");
        }

        simRunner.resume();
    }

    /**
     * Resume LIVE mode.
     */
    public synchronized void resumeLive() {
        if (currentMode != Mode.LIVE) {
            throw new IllegalStateException("Not in LIVE mode");
        }
        if (fleetRunner != null) {
            fleetRunner.resume();
            return;
        }
        if (liveRunner == null) {
            throw new IllegalStateException("LIVE runner not initialized");
        }

        liveRunner.resume();
    }

    /**
     * Resume current mode (SIM or LIVE).
     */
    public synchronized void resume() {
        if (currentMode == Mode.SIM) {
            resumeSim();
        } else if (currentMode == Mode.LIVE) {
            resumeLive();
        } else {
            throw new IllegalStateException("No engine running to resume");
        }
    }

    /**
     * Stop the current engine.
     */
    public synchronized void stop() {
        if (currentMode == Mode.SIM && simRunner != null) {
            simRunner.stop();
        }
        if (currentMode == Mode.LIVE && fleetRunner != null) {
            // V8: every account's runner, the reconcile and the login.
            fleetRunner.activateKillSwitch("Engine stop requested");
            fleetRunner.flattenAllPositions("Engine stop requested");
            fleetRunner.emergencyShutdown("Engine stop requested");
        } else if (currentMode == Mode.LIVE && liveRunner != null) {
            // LiveEngineRunner.stop() alone cancels the stops and leaves the
            // position open (H3): flatten first. Also covers a stop while loading.
            // The second flatten retries a close that failed under an earlier kill switch.
            liveRunner.activateKillSwitch("Engine stop requested");
            liveRunner.flattenAllPositions("Engine stop requested");
            liveRunner.emergencyShutdown("Engine stop requested");
        }

        currentMode = Mode.STOPPED;
        simRunner = null;
        liveRunner = null;
        fleetRunner = null;
        unbindAccounts();   // V8
        // Drop the stopped engine's chart so /api/chart serves the honest
        // empty shape (warm=false) instead of a dead engine's stale memory
        // — the dashboard's COLD banner depends on this being truthful.
        chartEngine = null;
        ictLibEngine = null;
        confluenceService = null;
    }

    /**
     * Activate kill switch (LIVE mode only).
     */
    public synchronized void activateKillSwitch(String reason) {
        if (currentMode != Mode.LIVE) {
            throw new IllegalStateException("Kill switch only available in LIVE mode");
        }
        if (fleetRunner != null) {
            fleetRunner.activateKillSwitch(reason);
            return;
        }
        if (liveRunner == null) {
            throw new IllegalStateException("LIVE runner not initialized");
        }

        liveRunner.activateKillSwitch(reason);
    }

    /**
     * Flatten all positions (LIVE mode).
     */
    public synchronized void flattenAllPositions(String reason) {
        if (currentMode != Mode.LIVE) {
            throw new IllegalStateException("Flatten only available in LIVE mode");
        }
        if (fleetRunner != null) {
            fleetRunner.flattenAllPositions(reason);
            return;
        }
        if (liveRunner == null) {
            throw new IllegalStateException("LIVE runner not initialized");
        }

        liveRunner.flattenAllPositions(reason);
    }

    /**
     * Check if kill switch is active (LIVE mode).
     */
    public boolean isKillSwitchActive() {
        if (currentMode != Mode.LIVE) return false;
        if (fleetRunner != null) return fleetRunner.isKillSwitchActive();
        return liveRunner != null && liveRunner.isKillSwitchActive();
    }

    // ==================== Query Operations ====================

    /**
     * Get current operating mode.
     */
    public Mode getMode() {
        return currentMode;
    }

    /**
     * Get account state.
     */
    public AccountState getAccountState() {
        if (accountState == null) {
            throw new IllegalStateException("Engine not initialized");
        }
        return accountState;
    }

    /**
     * Get all open positions.
     */
    public Map<String, Position> getOpenPositions() {
        if (accountState == null) {
            return Collections.emptyMap();
        }
        return accountState.getPositions();
    }

    /**
     * Get completed trades.
     */
    public List<Trade> getCompletedTrades() {
        if (executionEngine == null) {
            return Collections.emptyList();
        }
        return executionEngine.getCompletedTrades();
    }

    /**
     * Get risk limits.
     */
    public RiskLimits getRiskLimits() {
        if (riskLimits == null) {
            // V6 05.2: default = engine policy limits on LUCID_FLEX_50K_EVAL rails.
            return com.topstep.trading.strategy.stdvote.ScalpConfig.activeLucidRiskLimits();
        }
        return riskLimits;
    }

    /**
     * Update user-adjustable risk settings from the dashboard.
     *
     * Tighten-only policy: the profit target may be set to any positive
     * value, but the daily loss cap and per-trade risk can only be REDUCED
     * relative to the profile baseline captured when the engine started.
     * Requests above baseline are clamped to baseline — the dashboard must
     * never be able to weaken a Topstep risk guarantee.
     *
     * @return the applied (possibly clamped) limits
     */
    public synchronized RiskLimits updateRiskSettings(Double profitTarget,
                                                      Double maxDailyLoss,
                                                      Double riskPerTrade) {
        if (riskLimits == null) {
            throw new IllegalStateException("Engine not initialized");
        }
        if (baselineRiskLimits == null) {
            baselineRiskLimits = riskLimits;
        }

        RiskLimits.Builder builder = riskLimits.toBuilder();

        if (profitTarget != null) {
            if (profitTarget <= 0) {
                throw new IllegalArgumentException("profitTarget must be positive");
            }
            builder.profitTarget(profitTarget);
        }
        if (maxDailyLoss != null) {
            if (maxDailyLoss <= 0) {
                throw new IllegalArgumentException("maxDailyLoss must be positive");
            }
            builder.maxDailyLoss(Math.min(maxDailyLoss, baselineRiskLimits.getMaxDailyLoss()));
        }
        if (riskPerTrade != null) {
            if (riskPerTrade <= 0) {
                throw new IllegalArgumentException("riskPerTrade must be positive");
            }
            builder.riskPerTrade(Math.min(riskPerTrade, baselineRiskLimits.getRiskPerTrade()));
        }

        RiskLimits updated = builder.build();
        this.riskLimits = updated;
        if (currentMode == Mode.LIVE && liveRunner != null) {
            liveRunner.setRiskLimits(updated);
        } else if (currentMode == Mode.SIM && simRunner != null) {
            simRunner.setRiskLimits(updated);
        }

        System.out.println(String.format(
            "[RISK SETTINGS] Updated: profitTarget=$%.2f, maxDailyLoss=$%.2f, riskPerTrade=$%.2f",
            updated.getProfitTarget(), updated.getMaxDailyLoss(), updated.getRiskPerTrade()));
        return updated;
    }

    /**
     * Check if engine is running.
     */
    public boolean isRunning() {
        if (currentMode == Mode.STOPPED) {
            return false;
        }
        if (currentMode == Mode.SIM) {
            return simRunner != null && simRunner.isRunning();
        }
        if (currentMode == Mode.LIVE) {
            if (fleetRunner != null) return fleetRunner.isRunning();
            return liveRunner != null && liveRunner.isRunning();
        }
        return false;
    }

    /**
     * Check if engine is paused.
     */
    public boolean isPaused() {
        if (currentMode == Mode.SIM && simRunner != null) {
            return simRunner.isPaused();
        }
        if (currentMode == Mode.LIVE && fleetRunner != null) {
            return fleetRunner.isPaused();
        }
        if (currentMode == Mode.LIVE && liveRunner != null) {
            return liveRunner.isPaused();
        }
        return false;
    }

    /**
     * AGENT-05 (V5 RC-15): signals dropped by the warmup guard — this
     * process (all runners) — for GET /api/status.
     */
    // Exposed on GET /api/status -> telemetry.warmupDroppedSignals.
    public long getWarmupDroppedSignals() {
        return WarmupGuard.droppedSignals();
    }

    /**
     * Check if account is in good standing (not breached).
     */
    public boolean isAccountInGoodStanding() {
        if (accountState == null || riskLimits == null) {
            return true; // Default to good standing if not initialized
        }

        if (riskEngine != null) {
            return riskEngine.isAccountInGoodStanding(accountState, riskLimits);
        }

        // Manual check if risk engine not available
        return accountState.getNetDailyPnl() > -riskLimits.getDailyLossLimit() &&
               (accountState.getHighestEndOfDayBalance() - accountState.getEquity()) < riskLimits.getMaxLossLimit();
    }

    /**
     * Get remaining daily loss allowed.
     */
    public double getRemainingDailyLoss() {
        if (accountState == null || riskLimits == null) {
            return 0.0;
        }

        double dailyPnl = accountState.getNetDailyPnl();
        return riskLimits.getDailyLossLimit() + dailyPnl; // PnL is negative for losses
    }

    /**
     * Get current drawdown from highest balance.
     */
    public double getCurrentDrawdown() {
        if (accountState == null) {
            return 0.0;
        }

        return accountState.getHighestEndOfDayBalance() - accountState.getEquity();
    }

    /**
     * Get remaining drawdown allowed before max loss limit.
     */
    public double getRemainingDrawdown() {
        if (accountState == null || riskLimits == null) {
            return 0.0;
        }

        double currentDrawdown = getCurrentDrawdown();
        return riskLimits.getMaxLossLimit() - currentDrawdown;
    }

    /**
     * Get profit target progress (0.0 to 1.0).
     */
    public double getProfitTargetProgress() {
        if (accountState == null || riskLimits == null) {
            return 0.0;
        }

        double totalPnl = accountState.getRealizedPnL();
        double target = riskLimits.getProfitTarget();

        if (target <= 0) {
            return 0.0;
        }

        return Math.min(1.0, Math.max(0.0, totalPnl / target));
    }

    /**
     * Reset the facade (for testing).
     */
    public synchronized void reset() {
        stop();
        currentMode = Mode.STOPPED;
        accountState = null;
        executionEngine = null;
        riskLimits = null;
        strategy = null;
        riskEngine = null;
        simRunner = null;
        liveRunner = null;
        fleetRunner = null;
        chartEngine = null;
        ictLibEngine = null;
        confluenceService = null;
    }

    /**
     * Get execution engine (for advanced access).
     */
    public ExecutionEngine getExecutionEngine() {
        return executionEngine;
    }

    /**
     * Get strategy (for advanced access).
     */
    public TradingStrategy getStrategy() {
        return strategy;
    }

    /**
     * Get risk engine (for advanced access).
     */
    public PropFirmRiskEngine getRiskEngine() {
        return riskEngine;
    }

    // ==================== Lifecycle Operations ====================

    /**
     * Initialize the account lifecycle for convex payoff optimization.
     */
    public void initializeLifecycle(AccountLifecycle lifecycle) {
        this.accountLifecycle = lifecycle;
        this.phaseAwareRiskCalculator = new PhaseAwareRiskCalculator();
        this.activeRiskProfile = getProfileForPhase(lifecycle.getCurrentPhase());
    }

    /**
     * Get the active account lifecycle.
     */
    public AccountLifecycle getAccountLifecycle() {
        return accountLifecycle;
    }

    /**
     * Get the active risk profile for the current phase.
     */
    public RiskProfile getActiveRiskProfile() {
        if (activeRiskProfile == null && accountLifecycle != null) {
            activeRiskProfile = getProfileForPhase(accountLifecycle.getCurrentPhase());
        }
        return activeRiskProfile;
    }

    /**
     * Get the phase-aware risk calculator.
     */
    public PhaseAwareRiskCalculator getPhaseAwareRiskCalculator() {
        return phaseAwareRiskCalculator;
    }

    /**
     * Get current account phase.
     */
    public AccountPhase getCurrentPhase() {
        return accountLifecycle != null ? accountLifecycle.getCurrentPhase() : null;
    }

    /**
     * Get current risk zone.
     */
    public RiskZone getCurrentRiskZone() {
        return accountLifecycle != null ? accountLifecycle.getCurrentRiskZone() : RiskZone.NORMAL;
    }

    /**
     * Get distance to profit target.
     */
    public double getDistanceToTarget() {
        return accountLifecycle != null ? accountLifecycle.distanceToTarget() : 0.0;
    }

    /**
     * Get drawdown usage percentage.
     */
    public double getDrawdownUsagePct() {
        return accountLifecycle != null ? accountLifecycle.drawdownUsagePct() : 0.0;
    }

    /**
     * Get target completion percentage.
     */
    public double getTargetCompletionPct() {
        return accountLifecycle != null ? accountLifecycle.targetCompletionPct() : 0.0;
    }

    /**
     * Get the risk profile for a given account phase.
     */
    private RiskProfile getProfileForPhase(AccountPhase phase) {
        // V6 05.2: Lucid profiles from config/lucid_profiles.yaml (LUCID_FLEX_50K_*).
        return RiskProfile.lucidForPhase(phase == null ? AccountPhase.EVALUATION : phase);
    }
}
