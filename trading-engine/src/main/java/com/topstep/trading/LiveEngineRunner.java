package com.topstep.trading;

// LIVE Trading Engine - Clean Version (no duplicates)
import com.topstep.trading.connector.TradingConnector;
import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.connector.TopstepConnector;
import com.topstep.trading.connector.TopstepCredentials;
import com.topstep.trading.domain.*;
import com.topstep.trading.engine.MultiInstrumentEngine;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.execution.ExecutionEngine;
import com.topstep.trading.execution.BracketOrderManager;
import com.topstep.trading.follower.LeaderEvents;
import com.topstep.trading.follower.LucidFollower;
import com.topstep.trading.journal.TradeJournalService;
import com.topstep.trading.lifecycle.AccountLifecycle;
import com.topstep.trading.lifecycle.RiskZone;
import com.topstep.trading.risk.PhaseAwareRiskCalculator;
import com.topstep.trading.risk.PropFirmRiskEngine;
import com.topstep.trading.risk.RiskDecision;
import com.topstep.trading.risk.RiskProfile;
import com.topstep.trading.risk.TradingRiskManager;
import com.topstep.trading.strategy.DefaultStrategyContext;
import com.topstep.trading.strategy.IctHighConfluenceStrategy;
import com.topstep.trading.strategy.KillzoneClock;
import com.topstep.trading.strategy.KillzonePhase;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.SessionManager;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.InstrumentCharacteristics;
import com.topstep.trading.strategy.TradingStrategy;
import com.topstep.trading.strategy.momentum.MomentumTrader;

import java.time.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * LIVE mode engine runner for real trading with Topstep.
 *
 * SAFETY FEATURES:
 * - Kill switch for emergency stops
 * - Flatten-by-time enforcement (must be flat before market close)
 * - Daily loss limit monitoring
 * - Max loss limit monitoring
 * - Automatic position flattening on limit breach
 *
 * MULTI-INSTRUMENT AUTO-SWITCHING:
 * - Automatically switches between instruments based on optimal trading sessions
 * - NQ/MNQ/ES/MES during NY session, GC/MGC during London session
 * - Instrument-specific ICT strategy parameters (OTE zones, reliability rates)
 * - Shared correlation tracker for cross-instrument SMT divergence
 *
 * IMPORTANT: Before running LIVE:
 * 1. Follow docs/v7/TOPSTEP_SETUP.md (live.enabled, credentials file)
 * 2. Test extensively in SIM mode
 * 3. Start with small position sizes
 * 4. Monitor closely for the first few sessions
 */
public class LiveEngineRunner {

    // V5 Agent 01: configuration comes from the ONE EngineConfig (no static
    // -D reads). engine.symbol / engine.smtSymbol (legacy stdvote.symbol /
    // stdvote.smt) default to MNQ + MES; an off-registry symbol FAILS FAST in
    // StdvOteFactory unless strategy.legacyFallback=true.
    private final com.topstep.trading.config.EngineConfig config =
            com.topstep.trading.config.EngineConfig.current();
    private final String DEFAULT_SYMBOL = config.getString("engine.symbol", "MNQ");
    private final String SMT_SYMBOL = config.getString("engine.smtSymbol", "MES");

    // Multi-instrument mode flag (legacy MultiInstrumentEngine path).
    private static final boolean MULTI_INSTRUMENT_MODE = true;

    /**
     * When true (the default under stdvOte mode), use
     * {@link com.topstep.trading.strategy.stdvote.StdvOteMultiInstrumentEngine}
     * to drive MNQ + MGC concurrently with MES as SMT-only feed. When this is
     * on, the legacy {@code MultiInstrumentEngine} path above is disabled
     * (multiEngine == null), and {@link #onMarketData} routes candles to the
     * new engine instead. Override with engine.multiInstrument=false (legacy
     * stdvote.multiInstrument).
     */
    private final boolean STDV_OTE_MULTI_INSTRUMENT =
            com.topstep.trading.strategy.stdvote.StdvOteFactory.isEnabled()
                    && config.getBoolean("engine.multiInstrument", true);

    /**
     * The one strategy whose signals may become orders. Single account: {@code live.strategy}, and an unreadable value
     * throws here, before any connection. V8 fleet: the account's assignment ({@code MM} = COMBINED, {@code TSS}).
     */
    private final LiveStrategy liveStrategy;
    /** Null under {@code live.strategy=V7} and {@code TSS}. */
    private final MomentumTrader momentum;
    /** Shared size and daily limits; null unless {@code live.strategy=COMBINED}. */
    private final com.topstep.trading.risk.CombinedLimits combined;
    // V8 (docs/v8/TSS.md): live.strategy=TSS on the single account "A", or the TSS account of the fleet; both null otherwise.
    private final com.topstep.trading.strategy.tss.TssConfig tssConfig;
    private final com.topstep.trading.strategy.tss.TssTrader tss;

    // ── V8 (docs/v8/MULTI_ACCOUNT_SPEC.md): this runner as ONE account of the fleet ──
    /** The fleet this runner reports to and asks before every entry; null for the single-account engine (as before V8). */
    private final com.topstep.trading.fleet.Fleet fleet;
    /** The account this runner trades ({@code A}, {@code B}); null for the single-account engine. */
    private final com.topstep.trading.fleet.AccountConfig fleetAccount;
    /**
     * A TSS account of the fleet needs MNQ candles and the order path only: no V7 stack (its registries are one per
     * process, and the MM account owns them), no SMT feeds. The runner subscribes MNQ itself.
     */
    private final boolean lean;
    /** Only one runner per process registers with {@link EngineFacade} (the legacy single-account views). */
    private final boolean registersWithFacade;
    /** V8: the fleet core's phase tracker behind the TSS strategy; null unless this is a fleet TSS account. */
    private final com.topstep.trading.risk.PhaseTracker tssPhase;
    /** V8: the latest decision lines of this account's strategies, for the fleet views ({@code /api/strategies/today}). */
    private final java.util.Deque<com.topstep.trading.event.GateDecisionEvent> recentDecisions = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static final int RECENT_DECISIONS = 400;
    private volatile com.topstep.trading.fleet.AccountView.Decision lastDecision;

    /** V5 Agent 01 wiring check: set at the first candle this runner sees. */
    private final AtomicBoolean firstCandleSeen = new AtomicBoolean(false);
    private volatile boolean wiredBeforeFirstCandle = false;
    /** Last (state|gate) published per symbol — GateDecisionEvents are transitions. */
    private final Map<String, String> lastSetupDecision = new ConcurrentHashMap<>();

    // Timezone for Topstep (Chicago - Central Time)
    // Note: Topstep requires being flat by 3:10 PM CT
    private static final ZoneId CT_ZONE = ZoneId.of("America/Chicago");

    // Order timeout settings (hybrid approach)
    // Cancel unfilled limit orders after 90 minutes OR when killzone phase is CLOSING
    private static final long ORDER_TIMEOUT_MINUTES = 90;

    // Balance sync interval (sync with Topstep every 5 minutes)
    // This ensures local state stays aligned with actual account balance
    private static final long BALANCE_SYNC_INTERVAL_MINUTES = 5;
    /** The broker's books of a COMBINED account: how often, how long after an own fill, and how far back the first time. */
    private static final long BOOKS_SYNC_SECONDS = 60, BOOKS_SETTLE_SECONDS = 30, BOOKS_FIRST_DAYS = 30;

    private final TradingConnector connector;
    private final AccountState accountState;
    // Volatile (not final): the dashboard risk-settings endpoint can swap in
    // a tightened copy at runtime via setRiskLimits.
    private volatile RiskLimits riskLimits;
    private final PropFirmRiskEngine riskEngine;
    private final ExecutionEngine executionEngine;
    private final BracketOrderManager bracketManager;  // OCO bracket order management
    private final TradingStrategy strategy;           // Fallback single-instrument strategy
    private final MultiInstrumentEngine multiEngine;  // Multi-instrument auto-switching engine (legacy)
    private final com.topstep.trading.strategy.stdvote.StdvOteMultiInstrumentEngine stdvOteMultiEngine; // STDV+OTE multi-instrument engine
    private final EventBus eventBus;
    private final DefaultStrategyContext strategyContext;
    private final ScheduledExecutorService scheduler;

    // Track subscribed symbols for multi-instrument mode
    private final Set<String> subscribedSymbols = ConcurrentHashMap.newKeySet();

    // ── WARMUP GUARD ────────────────────────────────────────────────────
    // The startup backfill (HistoricalBackfill) replays days of history
    // through the same candle path as live data. A historical candle inside
    // a past killzone could satisfy every gate and emit a signal for a price
    // from yesterday — that signal must NEVER become an order. Two layers:
    //  1) warmupComplete: false until every initial subscription (and its
    //     synchronous backfill) has returned in start().
    //  2) lastCandleTs staleness: a signal whose symbol's most recent candle
    //     is > 5 minutes behind wall-clock is replayed/stale data. This is
    //     self-healing across reconnects and future replays.
    // Because the EventBus dispatches asynchronously (queue + worker thread),
    // a signal EMITTED during replay could be DEQUEUED after warmup ends —
    // so signals created before warmupCompletedAt are also suppressed.
    private final Map<String, Instant> lastCandleTs = new ConcurrentHashMap<>();
    private volatile boolean warmupComplete = false;
    private volatile Instant warmupCompletedAt = null;
    private static final long STALE_SIGNAL_THRESHOLD_SECONDS = 5 * 60;
    /** AGENT-05 (V5 RC-15): per-symbol readiness + timeout, candle-time based. */
    private volatile WarmupGuard.Tracker warmup;
    private final java.util.concurrent.atomic.AtomicLong warmupDrops = new java.util.concurrent.atomic.AtomicLong();
    /** AGENT-05: errors caught on the signal -> order path (never silent). */
    private final java.util.concurrent.atomic.AtomicLong orderPathErrors = new java.util.concurrent.atomic.AtomicLong();

    // ── CHART-IN-MEMORY ─────────────────────────────────────────────────
    // The bot's own 30m chart per instrument (candles + OTE overlay), fed
    // by EVERY 1m candle — backfill replay first, then live, same path.
    // Exposed to the API via EngineFacade.getChartEngine().
    private final com.topstep.trading.chart.ChartEngine chartEngine =
            new com.topstep.trading.chart.ChartEngine();

    // V4 Agent 02 — the ICT detection library, hung off the chart's candle tap
    // so it provably reads the same bars the Bot Chart draws (ONE ingest seam).
    // Observation-grade: it feeds the chart overlay, the confluence snapshot
    // and the profile simulator, and gates nothing.
    private final com.topstep.trading.ictlib.IctLibEngine ictLibEngine =
            com.topstep.trading.ictlib.IctLibEngine.attachTo(chartEngine);

    // V4 Agent 07 — the confluence stack. Pure aggregation over the chart,
    // the ICT library and the facts the strategy publishes each bar; it
    // gates nothing.
    private final com.topstep.trading.confluence.ConfluenceService confluenceService =
            new com.topstep.trading.confluence.ConfluenceService();

    // Killzone clock for stale order checking
    private final KillzoneClock killzoneClock = new KillzoneClock();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final AtomicBoolean killSwitchActive = new AtomicBoolean(false);
    private final AtomicBoolean flatteningPositions = new AtomicBoolean(false);
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);

    // Trade journal service for session summary and persistence
    private final TradeJournalService journalService;

    // EXPRESS Funded Account flag - these accounts start at $0 balance (not $50K)
    // Balance represents P&L accumulated since account creation
    private final boolean isExpressAccount;
    private final TopstepCredentials credentials;
    private final Clock clock;
    /** Ids of the orders this engine placed (crash recovery). */
    private final java.nio.file.Path orderStore;
    /** start() entered and not yet running (history loading). */
    private final AtomicBoolean starting = new AtomicBoolean(false);
    /** Why start() failed; null while it has not. */
    private volatile String startFailure;

    // === Convex Payoff Optimization: Lifecycle-aware dynamic risk sizing ===
    private final AccountLifecycle lifecycle;
    private final PhaseAwareRiskCalculator riskCalculator;
    private final RiskProfile riskProfile;
    /**
     * AGENT-05.10: the LIVE risk section (STATIC proven path unless
     * risk.phaseAware=true), the lifecycle inputs (tracked P&L since start,
     * never the broker balance) and the budget the strategy sizes from. The
     * tape harness builds the SAME object (LiveEngineRunner.newLiveRiskPath).
     */
    private final com.topstep.trading.risk.LiveRiskPath livePath;

    /**
     * Create a new LIVE engine with Topstep 50K configuration.
     * The RiskLimits profile is selected by ScalpConfig: legacy topstep50k()
     * unless -DscalpMode.enabled=true (then topstep50kScalp()).
     */
    public LiveEngineRunner() {
        this(50_000.0, com.topstep.trading.strategy.stdvote.ScalpConfig.activeRiskLimits());
    }

    /**
     * Create a new LIVE engine with custom configuration.
     */
    public LiveEngineRunner(double startingBalance, RiskLimits riskLimits) {
        this(startingBalance, riskLimits, enabledCredentials(), null, Clock.systemUTC(),
                java.nio.file.Path.of(System.getProperty("user.home"), "topstep-trading", "engine-orders.txt"), null, null, true, 0);
    }

    /** V8: where the single-account runner keeps its order store and state files. */
    static java.nio.file.Path defaultOrderStore() {
        return java.nio.file.Path.of(System.getProperty("user.home"), "topstep-trading", "engine-orders.txt");
    }

    private static TopstepCredentials enabledCredentials() {
        // V7 H5: off unless live.enabled=true, checked before any credential
        // is read or any connection is attempted.
        LiveTradingDisabledException.requireEnabled();
        // Resolve credentials once (system properties / ~/.topstep file / env)
        // so the EXPRESS check and the connector agree on the account.
        return TopstepCredentials.load();
    }

    /** Tests: the real wiring on a fake broker, a fixed clock and a temporary order store. */
    LiveEngineRunner(double startingBalance, RiskLimits riskLimits, TradingConnector fake, Clock clock,
                     java.nio.file.Path orderStore) {
        this(startingBalance, riskLimits, null, java.util.Objects.requireNonNull(fake), clock, orderStore, null, null, true, 0);
    }

    /**
     * V8: one account of the fleet ({@code FleetEngineRunner} builds one per enabled account with a strategy).
     *
     * @param connector  this account's connector (a session child of the login's connector, or a fake)
     * @param account    the account's assignment: {@code MM} runs today's COMBINED path, {@code TSS} the Tri-Session Scalp
     * @param primary    registers with the facade (legacy views) and runs the follower; exactly one runner per process
     */
    LiveEngineRunner(double startingBalance, RiskLimits riskLimits, TopstepCredentials credentials, TradingConnector connector,
                     Clock clock, java.nio.file.Path orderStore, com.topstep.trading.fleet.Fleet fleet,
                     com.topstep.trading.fleet.AccountConfig account, boolean primary) {
        this(startingBalance, riskLimits, credentials, java.util.Objects.requireNonNull(connector), clock, orderStore,
                java.util.Objects.requireNonNull(fleet), java.util.Objects.requireNonNull(account), primary, 0);
    }

    private LiveEngineRunner(double startingBalance, RiskLimits riskLimits, TopstepCredentials credentials,
                             TradingConnector injected, Clock clock, java.nio.file.Path orderStore,
                             com.topstep.trading.fleet.Fleet fleet, com.topstep.trading.fleet.AccountConfig fleetAccount, boolean primary,
                             int overloadMarker) {   // the marker only tells this constructor from the fleet one above
        this.credentials = credentials;
        this.clock = clock;
        this.orderStore = orderStore;
        this.fleet = fleet;
        this.fleetAccount = fleetAccount;
        this.registersWithFacade = primary;
        if (fleetAccount == null) {
            this.liveStrategy = LiveStrategy.fromConfig();
            this.lean = false;
        } else {
            switch (fleetAccount.strategy()) {
                case MM -> this.liveStrategy = LiveStrategy.COMBINED;
                case TSS -> this.liveStrategy = LiveStrategy.TSS;
                default -> throw new IllegalStateException("account " + fleetAccount.key() + " runs " + fleetAccount.strategy() + ": nothing to run");
            }
            this.lean = fleetAccount.strategy() == com.topstep.trading.fleet.StrategyKind.TSS;
        }
        this.journalService = injected == null ? new TradeJournalService()
                : new TradeJournalService(orderStore.resolveSibling(fleetAccount == null ? "trade_journal.json" : "trade_journal." + fleetAccount.key() + ".json"));
        String account = fleetAccount != null ? fleetAccount.key() + " (id " + fleetAccount.maskedId() + ")"
                : credentials == null ? "TEST" : credentials.accountId;

        // Express Funded Accounts start at $0
        this.isExpressAccount = fleetAccount != null
                ? fleetAccount.accountClass() == com.topstep.trading.fleet.AccountClass.XFA || fleetAccount.id().toUpperCase().contains("EXPRESS")
                : account.toUpperCase().contains("EXPRESS");

        // For Express accounts, override starting balance to $0
        // Express accounts track P&L from zero, not from a funded amount
        double effectiveStartingBalance = isExpressAccount ? 0.0 : startingBalance;

        // Initialize account
        this.accountState = new AccountState(effectiveStartingBalance);
        this.combined = liveStrategy == LiveStrategy.COMBINED ? newCombinedLimits(riskLimits.getMaxDailyLoss()) : null;
        this.riskLimits = combined == null ? riskLimits : riskLimits.toBuilder()
                .riskPerTrade(combined.settings().maxRisk())
                .maxDailyLoss(combined.settings().maxDailyLoss())
                .maxContracts(com.topstep.trading.risk.CombinedLimits.MAX_CONTRACTS)
                .build();
        // V8: TSS sizes its own trade (tss.contracts, tss.stopDollars); in LIVE the per-trade budget follows it, the account rails stay.
        this.tssConfig = liveStrategy == LiveStrategy.TSS ? com.topstep.trading.strategy.tss.TssConfig.fromConfig() : null;
        if (tssConfig != null && fleetAccount != null) {
            // Spec section 4: a TSS account of the fleet has the account's MLL and the tss.* limits, not model 1's $1,000 day.
            double day = tssConfig.maxDailyLoss() > 0 ? tssConfig.maxDailyLoss() : this.riskLimits.getMaxLossLimit();
            this.riskLimits = this.riskLimits.toBuilder().maxDailyLoss(day).build();
        }
        if (tssConfig != null) this.riskLimits = tssConfig.riskLimits(this.riskLimits);
        riskLimits = this.riskLimits;
        this.tssPhase = tssConfig != null && fleetAccount != null ? newTssPhaseTracker() : null;

        if (isExpressAccount) {
            System.out.println("═══════════════════════════════════════════════════════════════");
            System.out.println("  EXPRESS FUNDED ACCOUNT DETECTED");
            System.out.println("  Balance starts at $0 (tracks P&L, not funded amount)");
            System.out.println("  Max Loss Limit: -$" + riskLimits.getMaxLossLimit());
            System.out.println("═══════════════════════════════════════════════════════════════");
        }

        // Initialize trading components
        this.connector = injected != null ? injected : createConnector();
        this.booksNeeded = combined != null && connector instanceof TopstepConnector;
        this.ownOrders = new com.topstep.trading.execution.OwnOrders(orderStore.resolveSibling(
                fleetAccount == null ? "bot-orders.txt" : "bot-orders." + fleetAccount.key() + ".txt"));
        connector.setOrderPlacedListener(ownOrders::add);
        this.executionEngine = new ExecutionEngine(accountState);
        this.executionEngine.setSimulationEnabled(false); // live mode relies on broker fills only
        this.riskEngine = new PropFirmRiskEngine();
        this.eventBus = new EventBus();
        // AGENT-05 (V5 RC-17): every risk deny publishes a GateDecisionEvent.
        this.riskEngine.setEventBus(eventBus);
        // Publish PositionClosedEvent from any ExecutionEngine close (live
        // closes normally flow through the bracket handlers below, which
        // publish it themselves).
        this.executionEngine.setEventBus(eventBus);

        // Initialize bracket order manager for OCO SL/TP management
        if (this.connector instanceof BracketBroker) {
            this.bracketManager = new BracketOrderManager((BracketBroker) this.connector);
            this.bracketManager.setEventBus(eventBus); // AGENT-05: protective failures -> telemetry
            // AGENT-05.13: the bracket funnel lives in LiveBracketListener (unit tested).
            this.bracketManager.setListener(new LiveBracketListener(accountState, executionEngine, eventBus,
                    this::notifyPositionClosed, () -> follower, new LiveBracketListener.UnansweredCloses() {
                @Override public boolean bookIfFlat(String symbol) { return bookUnansweredClose(symbol); }
                @Override public void bookReversed(BracketOrderManager.BracketOrder b) { bookReversedClose(b); }
                @Override public void resultUnknown(String symbol) {
                    if (combined != null) combined.unknownResult(symbol + " was closed and its exit was never reported", clock.instant());
                }
            }));
            // AGENT-05.11: the stop protects the POSITION's size, never a
            // bookkeeping counter (LIVE 2026-09-29: qty 0 after a partial).
            this.bracketManager.setPositionQuantityProvider(sym -> {
                Position p = accountState.getPosition(sym);
                return p == null ? 0 : Math.abs(p.getQuantity());
            });
            // AGENT-05.14: maxContracts (observe-only adoption) and riskPerTrade
            // (adopted stop distance) come from the ACTIVE risk limits.
            this.bracketManager.setRiskLimitsProvider(() -> this.riskLimits);
        } else {
            this.bracketManager = null;
        }
        this.strategyContext = new DefaultStrategyContext(accountState);
        this.scheduler = Executors.newScheduledThreadPool(2);

        // CRITICAL: Set execution listener to track position opens/closes
        this.executionEngine.setExecutionListener(new ExecutionEngine.ExecutionListener() {
            @Override
            public void onPositionOpened(String symbol, OrderSide side, double entryPrice, int quantity) {
                System.out.println("[LIVE] Position opened: " + symbol + " " + side + " x" + quantity + " @ " + entryPrice);
                if (fleetAccount != null) syncFleetLedger();   // V8
                // If exchange callbacks are delayed or unavailable (e.g., order search 4xx), create
                // a protective bracket immediately using the strategy's recorded stop/target levels
                // so the position is never left naked.
                if (bracketManager != null && !bracketManager.hasBracket(symbol)) {
                    ExecutionEngine.EnhancedOrderLevels levels = executionEngine.getOrderLevels(symbol);
                    if (levels != null && levels.getCurrentStopPrice() > 0 && levels.getFinalTargetPrice() > 0) {
                        double stop = levels.getCurrentStopPrice();
                        double target = levels.getFinalTargetPrice();

                        boolean isLong = side == OrderSide.BUY;
                        boolean validLong = isLong && stop < entryPrice && target > entryPrice;
                        boolean validShort = !isLong && stop > entryPrice && target < entryPrice;

                        if (validLong || validShort) {
                            String fallbackOrderId = symbol + "-bracket-" + System.currentTimeMillis();
                            bracketManager.createBracket(
                                symbol,
                                fallbackOrderId,
                                entryPrice,
                                quantity,
                                side,
                                stop,
                                target
                            );
                            // SCALP mode: fallback brackets get the same
                            // +0.5R breakeven trigger as the primary path.
                            if (com.topstep.trading.strategy.stdvote.ScalpConfig.isEnabled()) {
                                double fbTickSize = InstrumentCharacteristics
                                        .getProfile(symbol).getTickSize();
                                armScalpBreakevenIfConfigured(symbol, entryPrice,
                                        stop, isLong, fbTickSize);
                            }
                        } else {
                            System.err.println("  ❌ Skipping fallback bracket for " + symbol +
                                " due to invalid prices (stop=" + stop + ", target=" + target +
                                ", entry=" + entryPrice + ")");
                        }
                    } else {
                        System.err.println("  ❌ No levels available to build fallback bracket for " + symbol);
                    }
                }
            }

            @Override
            public void onPositionClosed(String symbol, double pnl, boolean isWin) {
                System.out.println("[LIVE] Position closed: " + symbol + " | PnL: $" + String.format("%.2f", pnl) +
                                  " | " + (isWin ? "WIN" : "LOSS"));
                // Notify risk manager
                notifyPositionClosed(symbol, pnl);
            }
        });

        // STDV+OTE multi-instrument path takes precedence when enabled. The
        // legacy MultiInstrumentEngine is disabled in that case to avoid
        // double signal generation.
        if (lean) {
            // V8: a fleet TSS account. No V7 stack, no SMT feeds: MNQ candles reach the strategies through onMarketData.
            this.stdvOteMultiEngine = null;
            this.strategy = null;
            this.multiEngine = null;
            System.out.println("[LIVE] account " + fleetAccount.key() + " runs TSS only: no V7 stack, MNQ candles only");
        } else if (STDV_OTE_MULTI_INSTRUMENT) {
            this.stdvOteMultiEngine =
                    new com.topstep.trading.strategy.stdvote.StdvOteMultiInstrumentEngine(
                            connector, eventBus, strategyContext);
            this.strategy = stdvOteMultiEngine.getPrimaryStrategy();
            this.multiEngine = null;
            System.out.println("[LIVE] STDV+OTE multi-instrument enabled: active="
                    + stdvOteMultiEngine.getActiveSymbols()
                    + " smtOnly=" + stdvOteMultiEngine.getSmtOnlySymbols());
        } else {
            this.stdvOteMultiEngine = null;
            // Initialize single-instrument fallback strategy via the STDV+OTE factory.
            // Default selection is the new StdvOteRunnerStrategy; set
            // -DstdvOte.enabled=false to roll back to IctHighConfluenceStrategy.
            this.strategy = com.topstep.trading.strategy.stdvote.StdvOteFactory.build(
                    DEFAULT_SYMBOL, SMT_SYMBOL, eventBus);

            // Initialize legacy multi-instrument engine for auto-switching
            if (MULTI_INSTRUMENT_MODE) {
                this.multiEngine = new MultiInstrumentEngine(connector, eventBus, strategyContext);
                // Set up subscription callback to manage connector subscriptions
                this.multiEngine.setSubscriptionCallback(new MultiInstrumentEngine.SubscriptionCallback() {
                    @Override
                    public boolean onSubscribe(String symbol) {
                        return subscribeToMarketData(symbol);
                    }

                    @Override
                    public void onUnsubscribe(String symbol) {
                        unsubscribeFromMarketData(symbol);
                    }
                });
            } else {
                this.multiEngine = null;
            }
        }

        this.momentum = liveStrategy == LiveStrategy.V7 || liveStrategy == LiveStrategy.TSS ? null : newMomentumTrader();
        this.tss = tssConfig == null ? null : newTssTrader();   // V8

        // Chart-in-memory wiring: register tradeable instruments' tick sizes
        // (sourced from InstrumentCharacteristics — never invented values).
        for (String s : new String[] {"MNQ", "MES", "MGC"}) {
            chartEngine.registerInstrument(s,
                    InstrumentCharacteristics.getProfile(s).getTickSize());
            // V2 Agent 05: per-instrument leg thresholds via
            // -Dchart.minLegTicks.<SYM> etc.; defaults preserved, logged.
            chartEngine.applySystemPropertyTuning(s);
        }
        confluenceService.setChartEngine(chartEngine);
        confluenceService.setIctLibEngine(ictLibEngine);
        for (String s : new String[] {"MNQ", "MES", "MGC"}) {
            confluenceService.registerInstrument(s,
                    com.topstep.trading.strategy.InstrumentCharacteristics
                            .getProfile(s).getTickSize());
        }
        // In STDV+OTE multi-instrument mode the engine subscribes symbols
        // ITSELF (connector → dispatchCandle) — onMarketData never sees those
        // candles. The candle tap is therefore the funnel that keeps the
        // ChartEngine AND the warmup staleness reference (lastCandleTs) warm
        // on the real candle path in that mode.
        if (stdvOteMultiEngine != null) {
            stdvOteMultiEngine.setCandleTap(c -> {
                verifyWiringAtFirstCandle(c);
                lastCandleTs.put(c.getSymbol(), c.getTimestamp());
                WarmupGuard.Tracker w = warmup;
                if (w != null) w.onCandle(c.getSymbol(), c.getTimestamp());
                chartEngine.onCandle(c);
                entryPlanner.advisors().onCandle(c);
                publishSetupDecision(c);
                // AGENT-05 (DIAGNOSIS §5): in STDV multi mode onMarketData
                // never ran, so day rollover, executionEngine.onNewCandle and
                // the breakeven trigger were skipped. They run here now.
                if (running.get()) {
                    candleHousekeeping(c);
                }
                feedStrategies(c);
            });
            stdvOteMultiEngine.setChartEngine(chartEngine);
            stdvOteMultiEngine.setIctLibEngine(ictLibEngine);
            stdvOteMultiEngine.setConfluenceService(confluenceService);
        } else if (strategy instanceof com.topstep.trading.strategy.stdvote.StdvOteRunnerStrategy sors) {
            sors.setChartEngine(chartEngine);
            sors.setIctLibEngine(ictLibEngine);
            sors.setConfluenceService(confluenceService);
        }

        // === Convex Payoff Optimization: Initialize lifecycle-aware risk components ===
        this.livePath = newLiveRiskPath();
        this.lifecycle = livePath.lifecycle();
        this.riskProfile = livePath.profile();
        this.riskCalculator = livePath.calculator();
        // AGENT-05.10: the strategy sizes from the budget the risk engine will
        // use (null provider = static riskPerTrade = the proven path).
        this.strategyContext.setRiskBudgetProvider(combined == null ? livePath.budgetProviderOrNull()
                : (symbol, tier, staticRisk) -> this.riskLimits.getRiskPerTrade());
        if (combined != null && livePath.phaseAware()) {
            throw new IllegalStateException("live.strategy=COMBINED needs risk.phaseAware=false (it has its own trade size)");
        }

        // Register lifecycle with the facade for dashboard access
        if (registersWithFacade) EngineFacade.getInstance().initializeLifecycle(lifecycle);

        System.out.println("\n  " + livePath.bootLine(riskLimits));
        if (livePath.phaseAware()) {
            System.out.println("  CONVEX PAYOFF OPTIMIZATION: ACTIVE (risk.phaseAware=true)");
            System.out.println("  - Zone multipliers: NORMAL=1.0x, PROTECTION=0.6x, CAUTION=0.7x, DANGER=0.4x, CRUISE=0.3x");
            System.out.println("  - Quality gates: min quality " + riskProfile.getMinSetupQuality() +
                " (cruise: " + riskProfile.getCruiseMinQuality() + ")");
        }
        livePath.logZone("boot");

        // Subscribe to strategy signals
        eventBus.subscribe(StrategySignalEvent.class, this::handleStrategySignal);
        if (fleetAccount != null) eventBus.subscribe(com.topstep.trading.event.GateDecisionEvent.class, this::rememberDecision);   // V8
        // AGENT-05.3: the setup that emitted an entry ended — cancel the
        // still-unfilled entry at the broker (order TTL stays the backstop).
        // Under MOMENTUM (and V8 TSS) a V7 setup owns no order, so its end must not cancel the momentum entry.
        if (momentum == null && tss == null) eventBus.subscribe(com.topstep.trading.event.SetupCancelledEvent.class, this::handleSetupCancelled);
        if (combined != null) {
            eventBus.subscribe(com.topstep.trading.event.SetupCancelledEvent.class, e -> {
                if (v7HasTheTrade()) handleSetupCancelled(e);
            });
        }

        System.out.println("\n" + "!".repeat(60));
        System.out.println("! LIVE ENGINE INITIALIZED - account " + account + " !");
        System.out.println("!".repeat(60));
        System.out.println("  Starting Balance: $" + String.format("%.2f", startingBalance));
        System.out.println("  Daily Loss Limit: $" + String.format("%.2f", riskLimits.getDailyLossLimit()));
        System.out.println("  Max Loss Limit: $" + String.format("%.2f", riskLimits.getMaxLossLimit()));
        System.out.println("  Profit Target: $" + String.format("%.2f", riskLimits.getProfitTarget()));
        System.out.println("  Flatten-by Time: " + riskLimits.getFlattenByTime() + " CT");
        System.out.println("\n  ENHANCED FEATURES:");
        System.out.println("  - Tiered R:R: Tier 3 (1:4) | Tier 2 (1:2) | Tier 1 (1:1)");
        System.out.println("  - Partial Profit Taking: 50% at 1R, trail remaining");
        System.out.println("  - ICT Concepts: Breaker Blocks, Mitigation, Power of 3");
        System.out.println("  - Volatility Sizing: ATR-based position adjustment");
        if (MULTI_INSTRUMENT_MODE) {
            System.out.println("  - MULTI-INSTRUMENT MODE: Auto-switching based on session");
            System.out.println("    • NY Session: NQ, MNQ, ES, MES");
            System.out.println("    • London Session: GC, MGC (Gold)");
        }
    }

    /**
     * Subscribe to market data for a symbol via the connector.
     * @return true if subscription was successful, false otherwise
     */
    private boolean subscribeToMarketData(String symbol) {
        if (subscribedSymbols.contains(symbol)) {
            return true;
        }
        try {
            connector.subscribeMarketData(symbol, this::onMarketData);
            subscribedSymbols.add(symbol);
            System.out.println("✓ Subscribed to market data for " + symbol);
            return true;
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.subscribe", e);
            System.err.println("❌ Failed to subscribe to " + symbol + ": " + e.getMessage());
            // Don't add to subscribedSymbols if subscription failed
            return false;
        }
    }

    /**
     * Unsubscribe from market data for a symbol.
     */
    private void unsubscribeFromMarketData(String symbol) {
        if (!subscribedSymbols.contains(symbol)) {
            return;
        }
        try {
            connector.unsubscribeMarketData(symbol);
            subscribedSymbols.remove(symbol);
            System.out.println("✓ Unsubscribed from market data for " + symbol);
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.unsubscribe", e);
            System.err.println("❌ Failed to unsubscribe from " + symbol + ": " + e.getMessage());
        }
    }

    /** The TopstepX connector for the resolved credentials (nothing is sent until {@link #start()}). */
    private TradingConnector createConnector() {
        return new TopstepConnector(credentials.apiUrl, credentials.username,
            credentials.apiKey, credentials.accountId);
    }

    /**
     * Start the LIVE engine.
     * WARNING: This connects to real markets and uses real money!
     */
    public void start() {
        if (running.get()) {
            System.out.println("LIVE engine already running");
            return;
        }
        starting.set(true);

        // Final safety confirmation
        System.out.println("\n" + "=".repeat(60));
        System.out.println("STARTING LIVE TRADING MODE");
        System.out.println("=".repeat(60));
        System.out.println("\n⚠️  WARNING: Real money is at risk!");
        System.out.println("⚠️  Ensure you have tested in SIM mode first!");
        System.out.println();

        try {
            // Connect to Topstep
            System.out.println("Connecting to Topstep...");
            connector.connect();
            System.out.println("✓ Connected to Topstep");

            // Sync account balance
            double liveBalance = connector.getAccountBalance();
            accountState.setCurrentBalance(liveBalance);

            // For EXPRESS accounts: The live balance represents P&L accumulated since account creation.
            // We need to set highestEndOfDayBalance to this value so MLL calculates correctly.
            // Without this, we'd compare against $0 which would give wrong drawdown calculations.
            if (isExpressAccount && liveBalance > 0) {
                accountState.updateHighestEndOfDayBalance(liveBalance);
                System.out.println("✓ EXPRESS account P&L synced: $" + String.format("%.2f", liveBalance));
                System.out.println("  Highest EOD balance set to: $" + String.format("%.2f", liveBalance));
                System.out.println("  MLL threshold: -$" + String.format("%.2f", riskLimits.getMaxLossLimit()));
                System.out.println("  Max drawdown to: -$" + String.format("%.2f",
                    riskLimits.getMaxLossLimit() - liveBalance));
            } else {
                // The max-loss line trails the REAL balance: a practice account
                // starts at $150K, and against the 50K default the $2,000 limit
                // could never trigger. Only ever raises the mark.
                accountState.updateHighestEndOfDayBalance(liveBalance);
                System.out.println("✓ Account balance synced: $" + String.format("%.2f", liveBalance));
            }

            // V7: only now, for an account that was accepted. NONE (nothing is built) while follower.enabled=false.
            if (follower == LeaderEvents.NONE && (fleetAccount == null || registersWithFacade)) follower = LucidFollower.fromConfig();

            // Start the EventBus to process trading signals
            eventBus.start();
            System.out.println("✓ EventBus started");

            // AGENT-05.11: restart safety — adopt any broker position the
            // engine does not track (protective stop verified / placed at
            // breakeven) BEFORE any signal can trade.
            if (bracketManager != null) {
                ladders().recoverOnStartup();   // first: no leftover limit may fill after its position was adopted
                try {
                    bracketManager.reconcileOnStartup();
                } catch (Exception e) {
                    com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.reconcileOnStartup", e);
                    System.err.println("❌ ERROR startup broker reconciliation failed: " + e.getMessage()
                            + " — periodic reconciliation will retry");
                }
                if (combined != null) resumeCombined();
                syncAccountBooks();
                syncFollower();
            }

            // Register with facade (V8: the primary runner of a fleet only; the others report through the Fleet)
            if (registersWithFacade) {
                EngineFacade.getInstance().initialize(
                    EngineFacade.Mode.LIVE,
                    accountState,
                    executionEngine,
                    riskLimits,
                    strategy,
                    riskEngine
                );
                EngineFacade.getInstance().setLiveRunner(this);
                EngineFacade.getInstance().setChartEngine(chartEngine);
                EngineFacade.getInstance().setIctLibEngine(ictLibEngine);
                EngineFacade.getInstance().setConfluenceService(confluenceService);
            }

            // V5 Agent 01 (D-14): every handler must be subscribed and the bus
            // running BEFORE the connector can deliver its first candle (the
            // historical backfill replays synchronously inside the subscribes).
            assertWiredForCandles();

            // Start the appropriate engine mode. STDV+OTE multi-instrument
            // wins if enabled; otherwise legacy multi-instrument; otherwise
            // single-symbol fallback.
            java.util.List<String> required;
            if (stdvOteMultiEngine != null) {
                required = stdvOteMultiEngine.symbolsForSubscription();
            } else if (lean) {
                required = java.util.List.of(MomentumTrader.SYMBOL);
            } else if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
                required = java.util.List.of();
            } else {
                required = java.util.List.of(DEFAULT_SYMBOL, SMT_SYMBOL);
            }
            warmup = new WarmupGuard.Tracker(required,
                    com.topstep.trading.risk.RiskConfig.warmupTimeoutSeconds());
            if (stdvOteMultiEngine != null) {
                System.out.println("\n[STDV+OTE MULTI-INSTRUMENT] Starting engine...");
                stdvOteMultiEngine.start();
                for (String s : stdvOteMultiEngine.symbolsForSubscription()) {
                    subscribedSymbols.add(s);
                }
                System.out.println("✓ Active: " + stdvOteMultiEngine.getActiveSymbols());
                System.out.println("✓ SMT feeds: " + stdvOteMultiEngine.getSmtOnlySymbols());
            } else if (lean) {
                // V8: the TSS account of the fleet; the connector shares the login's one MNQ poll and replays its history.
                connector.subscribeMarketData(MomentumTrader.SYMBOL, this::onMarketData);
                subscribedSymbols.add(MomentumTrader.SYMBOL);
                System.out.println("✓ Subscribed to market data for " + MomentumTrader.SYMBOL + " (TSS, account " + fleetAccount.key() + ")");
            } else if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
                // Multi-instrument mode: start the auto-switching engine
                System.out.println("\n[MULTI-INSTRUMENT] Starting auto-switching engine...");
                multiEngine.start();
                System.out.println("✓ Multi-instrument engine started");
                System.out.println("✓ Session-based auto-switching ACTIVE");
                System.out.println("  Current: " + multiEngine.getSessionInfo());
            } else {
                // Single-instrument mode: initialize strategy and subscribe directly
                strategy.initialize();
                System.out.println("✓ Strategy initialized (single-instrument mode)");

                // Subscribe to market data for primary symbol (NQ) - this is what we trade
                connector.subscribeMarketData(DEFAULT_SYMBOL, this::onMarketData);
                subscribedSymbols.add(DEFAULT_SYMBOL);
                System.out.println("✓ Subscribed to market data for " + DEFAULT_SYMBOL + " (TRADING)");

                // Subscribe to market data for SMT symbol (ES) - used for divergence detection
                connector.subscribeMarketData(SMT_SYMBOL, this::onMarketData);
                subscribedSymbols.add(SMT_SYMBOL);
                System.out.println("✓ Subscribed to market data for " + SMT_SYMBOL + " (SMT)");
            }

            // All initial subscriptions have returned — and the historical
            // backfill runs synchronously inside startMarketDataPolling, so
            // replay is finished. Real-time signals may now create orders.
            // AGENT-05 (V5 RC-15): backfill replay done -> later candles are
            // LIVE. Warmup completes when every required feed delivered one
            // live candle, or after warmup.timeoutSeconds with a WARN naming
            // the missing symbol.
            entryPlanner.seedDaily(required);
            startOrderFlow();
            seedMomentum();
            printBootSummary();
            warmup.beginLive();
            warmupCompletedAt = Instant.now();
            warmupComplete = true;
            System.out.println("✓ Historical replay done — signals trade once every feed is live (required="
                    + required + ", timeout=" + com.topstep.trading.risk.RiskConfig.warmupTimeoutSeconds() + "s)");
            scheduler.scheduleAtFixedRate(() -> {
                WarmupGuard.Tracker w = warmup;
                if (w != null) w.poll();
            }, 5, 5, TimeUnit.SECONDS);

            // Schedule flatten-by-time check (every minute)
            scheduler.scheduleAtFixedRate(
                this::checkFlattenByTime,
                0, 60, TimeUnit.SECONDS
            );

            // Schedule risk monitoring (every 5 seconds)
            scheduler.scheduleAtFixedRate(
                this::monitorRisk,
                5, 5, TimeUnit.SECONDS
            );

            if (momentum != null) {
                scheduler.scheduleAtFixedRate(this::checkMomentumFeed, 30, 30, TimeUnit.SECONDS);
            }
            if (tss != null) scheduler.scheduleAtFixedRate(this::checkTssClock, 30, 30, TimeUnit.SECONDS);   // V8

            // Schedule stale order cleanup (every 30 seconds)
            // Cancels orders older than 90 minutes OR when killzone is CLOSING
            scheduler.scheduleAtFixedRate(
                this::checkStaleOrders,
                30, 30, TimeUnit.SECONDS
            );

            // AGENT-05.11: broker-verified bracket reconciliation (every 30 s):
            // position without a stop -> re-place; stop size != position ->
            // fix; untracked broker position -> adopt.
            if (bracketManager != null) {
                scheduler.scheduleAtFixedRate(() -> {
                    try {
                        bracketManager.reconcileWithBroker();
                        syncFollower();
                    } catch (Exception e) {
                        com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.reconcileBrackets", e);
                        System.err.println("❌ ERROR bracket reconciliation failed: " + e.getMessage());
                    }
                }, 30, 30, TimeUnit.SECONDS);
                System.out.println("✓ Bracket broker reconciliation scheduled (every 30s)");
            }

            // Schedule account balance sync with Topstep (every 5 minutes)
            // Ensures local state stays aligned with actual account balance
            scheduler.scheduleAtFixedRate(
                this::syncAccountBalance,
                BALANCE_SYNC_INTERVAL_MINUTES, BALANCE_SYNC_INTERVAL_MINUTES, TimeUnit.MINUTES
            );
            if (combined != null) scheduler.scheduleWithFixedDelay(this::syncAccountBooks, BOOKS_SYNC_SECONDS, BOOKS_SYNC_SECONDS, TimeUnit.SECONDS);
            System.out.println("✓ Account balance sync scheduled (every " + BALANCE_SYNC_INTERVAL_MINUTES + " minutes)");

            running.set(true);
            starting.set(false);
            if (killSwitchActive.get()) {
                // Stop / kill switch requested while history was still loading.
                stop();
                return;
            }

            System.out.println("\n" + "✓".repeat(60));
            System.out.println("✓ LIVE ENGINE STARTED - TRADING ACTIVE ✓");
            System.out.println("✓".repeat(60) + "\n");

            // Keep running until stopped
            shutdownLatch.await();

        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.start", e);
            System.err.println("\n❌ FATAL ERROR: " + e.getMessage());
            boolean neverRan = !running.get();
            emergencyShutdown("Fatal error during startup");
            if (neverRan) {
                // stop() is a no-op before running: release the threads here.
                scheduler.shutdownNow();
                eventBus.stop();
                stopOrderFlow();
                connector.disconnect();
                follower.shutdown();
            }
            startFailure = e.getMessage() != null ? e.getMessage() : e.toString();
            starting.set(false);
        }
    }

    /**
     * Handle incoming market data candle.
     * Routes to either multi-instrument engine or single-instrument strategy.
     */
    private void onMarketData(Candle candle) {
        if (!running.get() || killSwitchActive.get()) {
            return;
        }

        try {
            verifyWiringAtFirstCandle(candle);
            // Chart-in-memory FIRST: the internal 30m chart must see every
            // candle this runner processes (backfill replay and live alike).
            chartEngine.onCandle(candle);
            entryPlanner.advisors().onCandle(candle);

            // Warmup guard: record the most recent candle timestamp per
            // symbol BEFORE any strategy dispatch (staleness reference).
            lastCandleTs.put(candle.getSymbol(), candle.getTimestamp());

            WarmupGuard.Tracker w = warmup;
            if (w != null) w.onCandle(candle.getSymbol(), candle.getTimestamp());

            candleHousekeeping(candle);
            if (lean) feedStrategies(candle);   // V8: what the STDV candle tap does for the full runner

            // Feed to appropriate engine (only if not paused and not flattening)
            if (!paused.get() && !flatteningPositions.get()) {
                if (stdvOteMultiEngine != null) {
                    // STDV+OTE multi-instrument mode: route via the new engine.
                    stdvOteMultiEngine.dispatchCandle(candle);
                } else if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
                    // Legacy multi-instrument mode
                    multiEngine.onMarketData(candle);
                } else if (strategy == null) {
                    // V8 lean runner: the strategies above are the only ones
                } else {
                    // Single-instrument mode: use fallback strategy. The
                    // signal inherits this candle's MARKET time (RC-15).
                    com.topstep.trading.event.SignalCandleClock.set(candle.getTimestamp());
                    try {
                        strategy.onCandle(candle, strategyContext);
                    } finally {
                        com.topstep.trading.event.SignalCandleClock.clear();
                    }
                }
            }
            if (!lean) publishSetupDecision(candle);   // the V7 setups belong to the MM runner

        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.onMarketData", e);
            System.err.println("Error processing candle for " + candle.getSymbol() + ": " + e.getMessage());
        }
    }

    /**
     * AGENT-05: per-candle housekeeping shared by EVERY candle path (single
     * mode onMarketData and the STDV multi-instrument candle tap): context
     * time, trading-day rollover + lifecycle sync, execution-engine candle
     * (prices / unrealized P&amp;L), the price-based breakeven trigger and the
     * 14:45 CT flatten safety net.
     */
    private void candleHousekeeping(Candle candle) {
        // Update context time
        strategyContext.setCurrentTime(candle.getTimestamp());

        // === Lifecycle inputs (AGENT-05.10): CT-day rollover, equity from the
        // engine's TRACKED P&L since start on the profile baseline (never the
        // broker balance), intraday P&L; zone changes are logged with inputs.
        livePath.onCandle(candle.getTimestamp(), accountState);

        // Process through execution engine first (fills, stops, targets)
        executionEngine.onNewCandle(candle);

        // Check price-based breakeven trigger for single-contract runner positions
        // (e.g., 1 MGC contract running to full tier target, needs breakeven at 1R)
        if (bracketManager != null) {
            String symbol = candle.getSymbol();
            double tickSize = InstrumentCharacteristics.getProfile(symbol).getTickSize();
            // AGENT-05.14: last price = side reference for adopted stops.
            bracketManager.onLastPrice(symbol, candle.getClose());
            follower.onPrice(symbol, candle.getClose(), candle.getTimestamp().plusSeconds(60));   // stamped at its open
            ladders().onCandle(candle);
            bracketManager.checkPriceBreakevenTrigger(symbol, candle.getClose(), tickSize);
        }

        // 14:45–17:00 CT safety net (defence in depth, SACRED): a LIVE
        // candle inside the block with an open position flattens it.
        WarmupGuard.Tracker wg = warmup;
        if (wg != null && wg.isComplete()
                && com.topstep.trading.risk.RiskConfig.inNoEntryBlock(candle.getTimestamp())
                && !flatteningPositions.get()
                && accountState.hasPosition(candle.getSymbol())) {
            com.topstep.trading.event.EngineTelemetry.publish(eventBus, new com.topstep.trading.event.GateDecisionEvent(
                    candle.getSymbol(), candle.getTimestamp(), null, "IN_POSITION", "FLATTEN",
                    "FLATTEN: 14:45 CT execution safety net (candle " + candle.getTimestamp() + ")",
                    Double.NaN, Double.NaN));
            flattenAllPositions("14:45 CT safety net");
        }
    }

    /**
     * Momentum, TSS and the COMBINED limits see every MNQ candle (replayed ones build their bars; only a live one can
     * lead to an order). The STDV candle tap calls this for the full runner, {@link #onMarketData} for the lean one.
     */
    private void feedStrategies(Candle c) {
        if (combined != null && isLive(c.getTimestamp()) && MomentumTrader.SYMBOL.equals(c.getSymbol()) && !c.isPartial()) {
            enforceCombinedLimits(c);   // first, so that a decision of the same candle sees an ended day
        }
        if (momentum != null) momentum.onCandle(c);   // replayed ones too: they build today's bars
        if (tss != null) tss.onCandle(c);             // V8: same, replayed candles build the 5m bars only
        if (fleetAccount != null && !c.isPartial()) syncFleetLedger();
    }

    /**
     * Release the strategy's post-emission latch when a signal dies without
     * an order or position (2026-07-27 no-trade fix). The STDV+OTE core
     * enters IN_TRADE (and the scalp runner sets positionOpen=true) the
     * moment it EMITS — before this engine decides whether an order is
     * actually placed. Every suppressed/vetoed/rejected signal therefore
     * used to leave the symbol latched forever: no position would ever
     * close, so the re-arm engine's positionOpen guard blocked all future
     * setups until a process restart. The release publishes a synthetic
     * PositionClosedEvent (pnl 0), whose ONLY subscriber is the strategy
     * runner — it clears the latch and starts the normal re-arm cooldown.
     * NOT used when a real order/position exists (duplicate-pending and
     * existing-position skips): their genuine close events arrive later.
     */
    private void releaseUnexecutedSignal(StrategySignalEvent signal, String why) {
        if (combined != null && signal.getStrategy() == LiveStrategy.MOMENTUM) return;   // the latch is V7's
        System.out.println("[SignalRelease] " + signal.getSymbol() + ": " + why
                + " — releasing strategy latch (no order/position created)");
        publishSignalDecision(signal, why);
        eventBus.publish(new com.topstep.trading.event.PositionClosedEvent(
                signal.getSymbol(), 0.0, false, Instant.now()));
    }

    // ── V7: follower, order flow, boot summary ──────────────────────────
    /** Hears of confirmed fills only. {@link LeaderEvents#NONE} unless {@code follower.enabled=true}. */
    private volatile LeaderEvents follower = LeaderEvents.NONE;
    private volatile boolean followerSynced;
    private volatile AutoCloseable orderFlow = () -> { };

    void setFollowerForTest(LeaderEvents f) { this.follower = f; }

    /** Tell the follower what the BROKER holds. Until that worked once it copies nothing; retried with each reconciliation. */
    private void syncFollower() {
        if (followerSynced || follower == LeaderEvents.NONE || !(connector instanceof BracketBroker broker)) return;
        try {
            BracketBroker.BrokerSnapshot snap = broker.fetchBrokerSnapshot();
            if (snap == null) return;
            Map<String, Integer> signed = new java.util.HashMap<>();
            snap.positions.forEach(p -> signed.merge(p.symbol, p.isLong ? p.size : -p.size, Integer::sum));
            follower.onLeaderSynced(signed);
            followerSynced = true;
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.syncFollower", e);
        }
    }

    /** An entry filled in one go (no ladder): copy it once its bracket exists with a stop. */
    private void followPlainEntry(String symbol, int quantity, double fillPrice) {
        BracketOrderManager.BracketOrder b = bracketManager == null ? null : bracketManager.getBracket(symbol);
        if (b == null || b.canceled || b.stopOrderId == null) return;
        follower.onFill(symbol, b.isLong(), quantity, b.totalQuantity, fillPrice, b.stopPrice, b.firstTarget(), Instant.now());
    }

    /** Never fails the start: without the stream the order-flow advisor passes every setup. */
    private void startOrderFlow() {
        if (!(connector instanceof TopstepConnector topstep)) return;
        try {
            orderFlow = topstep.startOrderFlow(stdvOteMultiEngine != null ? stdvOteMultiEngine.getActiveSymbols() : subscribedSymbols);
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.startOrderFlow", e.getClass().getSimpleName());
        }
    }

    private void stopOrderFlow() {
        try {
            orderFlow.close();
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.stopOrderFlow", e.getClass().getSimpleName());
        }
    }

    private void printBootSummary() {
        System.out.println(BootSummary.of(
                connector instanceof TopstepConnector t ? t.describeAccount() : connector.getName(),
                combined != null ? combined.status(clock.instant(), riskLimits.getRiskPerTrade()) + ", momentum: " + momentum.history().replaceFirst("\\)", "")
                        : tss != null ? tss.status()   // V8
                        : momentum == null ? liveStrategy.name() : momentum.status(), entryPlanner.settings(),
                entryPlanner.advisors().status(clock.instant(),
                        stdvOteMultiEngine != null ? stdvOteMultiEngine.getActiveSymbols() : List.of(DEFAULT_SYMBOL)),
                follower != LeaderEvents.NONE));
    }

    // ── live.strategy=MOMENTUM and COMBINED ──────────────────────────────────────────

    private MomentumTrader newMomentumTrader() {
        if (stdvOteMultiEngine == null || !stdvOteMultiEngine.getActiveSymbols().contains(MomentumTrader.SYMBOL)
                || !(connector instanceof BracketBroker)) {
            throw new IllegalStateException("live.strategy=" + liveStrategy + " needs engine.multiInstrument=true with "
                    + MomentumTrader.SYMBOL + " in stdvote.symbols.active");
        }
        if (com.topstep.trading.strategy.stdvote.ScalpConfig.isEnabled()) {
            throw new IllegalStateException("live.strategy=" + liveStrategy + " needs scalp.enabled=false (scalp mode moves the stop to breakeven)");
        }
        if (combined != null) return MomentumTrader.forCombined(new MomentumEngine());
        return new MomentumTrader(new MomentumEngine(), config.getBoolean("momentum.profitLock", false),
                config.getDouble("momentum.maxDailyProfit", 0), orderStore.resolveSibling("momentum.state"));
    }

    // ── V8: live.strategy=TSS (docs/v8/TSS.md) ──────────────────────────

    /** Built like the momentum trader: the same engine view, the same preconditions, state next to the order store. */
    private com.topstep.trading.strategy.tss.TssTrader newTssTrader() {
        if (com.topstep.trading.strategy.stdvote.ScalpConfig.isEnabled()) {
            throw new IllegalStateException("live.strategy=TSS needs scalp.enabled=false (scalp mode moves the stop to breakeven)");
        }
        java.nio.file.Path dir = orderStore.toAbsolutePath().getParent();
        if (fleetAccount != null) {
            // V8 fleet: the hedge interlock is the entry gate, the fleet core's PhaseTracker keeps the phase.
            if (!(connector instanceof BracketBroker)) throw new IllegalStateException("account " + fleetAccount.key() + ": TSS needs a bracket broker");
            com.topstep.trading.fleet.EntryGate gate = fleet.gate();
            String key = fleetAccount.key();
            return new com.topstep.trading.strategy.tss.TssTrader(new MomentumEngine(), tssConfig, key, dir,
                    (k, root, side) -> gate.allow(k, root, side), new TssPhaseAdapter(tssPhase));
        }
        if (stdvOteMultiEngine == null || !stdvOteMultiEngine.getActiveSymbols().contains(com.topstep.trading.strategy.tss.TssTrader.SYMBOL)
                || !(connector instanceof BracketBroker)) {
            throw new IllegalStateException("live.strategy=TSS needs engine.multiInstrument=true with "
                    + com.topstep.trading.strategy.tss.TssTrader.SYMBOL + " in stdvote.symbols.active");
        }
        return new com.topstep.trading.strategy.tss.TssTrader(new MomentumEngine(), tssConfig, "A", dir);
    }

    /** V8 fleet: the phase of a TSS account in the fleet core's tracker ({@code tss-phase.<key>.state}); the day limits stay TSS's own. */
    private com.topstep.trading.risk.PhaseTracker newTssPhaseTracker() {
        java.nio.file.Path dir = orderStore.toAbsolutePath().getParent();
        String key = fleetAccount.key();
        double dayLoss = tssConfig.maxDailyLoss() > 0 ? tssConfig.maxDailyLoss() : riskLimits.getMaxLossLimit();
        double dayWin = tssConfig.maxDailyProfit() > 0 ? tssConfig.maxDailyProfit() : Double.POSITIVE_INFINITY;
        var limits = new com.topstep.trading.risk.PhaseTracker.Limits(fleetAccount.phase(), dayWin, dayLoss,
                com.topstep.trading.strategy.tss.TssPhaseState.TARGET);
        return new com.topstep.trading.risk.PhaseTracker("TSS " + key, "accounts." + key + ".phase", limits,
                com.topstep.trading.risk.PhaseTracker.stateFile(dir, TSS_PHASE_PREFIX, key), accountState::startNewTradingDay);
    }

    /** V8: {@code tss-phase.<key>.state}; {@code tss.<key>.state} is the strategy's own day file. */
    static final String TSS_PHASE_PREFIX = "tss-phase";

    /** V8: the TSS strategy asks its phase questions of the fleet core's {@link com.topstep.trading.risk.PhaseTracker}. */
    private final class TssPhaseAdapter implements com.topstep.trading.strategy.tss.TssPhaseTracker {
        private final com.topstep.trading.risk.PhaseTracker tracker;

        TssPhaseAdapter(com.topstep.trading.risk.PhaseTracker tracker) { this.tracker = tracker; }

        /** Noon New York of the trading day: its session date is that day, whatever the wall clock says. */
        private Instant on(java.time.LocalDate day) {
            return day == null ? clock.instant() : day.atTime(12, 0).atZone(com.topstep.trading.strategy.tss.TssConfig.NEW_YORK).toInstant();
        }

        @Override public void booked(double pnl, java.time.LocalDate day) { tracker.booked(pnl, on(day)); }
        @Override public double phaseProfit() { return tracker.snapshot(clock.instant()).phaseProfit(); }
        @Override public String blocked() {
            var s = tracker.snapshot(clock.instant());
            return s.finished() ? tracker.blocked(clock.instant()) : null;   // the day limits are TSS's own
        }
        @Override public String status() { return tracker.status(clock.instant()); }
        @Override public void dayEnded(String why, java.time.LocalDate day) { tracker.endDay(why, on(day)); }
        @Override public void exposed(boolean open) { tracker.exposed(open); }
    }

    void checkTssClock() {
        try {
            if (running.get()) tss.tick();
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.tssClock", e);
        }
    }

    // ── live.strategy=COMBINED ──────────────────────────────────────────

    private com.topstep.trading.risk.CombinedLimits newCombinedLimits(double accountDailyLoss) {
        com.topstep.trading.risk.CombinedLimits limits;
        if (fleetAccount == null) {
            limits = new com.topstep.trading.risk.CombinedLimits(
                    com.topstep.trading.risk.CombinedLimits.Settings.fromConfig(accountDailyLoss),
                    orderStore.resolveSibling(com.topstep.trading.risk.CombinedLimits.STATE_FILE), accountState::startNewTradingDay);
        } else {
            // V8 fleet: the account's own phase, its own state file (combined.<key>.state; today's combined.state becomes A's once).
            String key = fleetAccount.key();
            java.nio.file.Path dir = orderStore.toAbsolutePath().getParent();
            java.nio.file.Path file = com.topstep.trading.risk.PhaseTracker.stateFile(dir, "combined", key);
            if (com.topstep.trading.fleet.AccountRegistry.DEFAULT_KEY.equals(key)) {
                file = com.topstep.trading.risk.PhaseTracker.migrateLegacy(dir.resolve(com.topstep.trading.risk.CombinedLimits.STATE_FILE), file);
            }
            limits = new com.topstep.trading.risk.CombinedLimits(
                    com.topstep.trading.risk.CombinedLimits.Settings.fromConfig(
                            com.topstep.trading.risk.CombinedLimits.Phase.of(fleetAccount.phase()), accountDailyLoss),
                    file, accountState::startNewTradingDay, "accounts." + key + ".phase");
        }
        final com.topstep.trading.risk.CombinedLimits l = limits;
        accountState.setRealizedListener(pnl -> l.booked(pnl, clock.instant()));
        return limits;
    }

    /** V7 opened the current (or latest) trade. An adopted position of unknown origin is left to momentum, which closes it. */
    private boolean v7HasTheTrade() { return combined != null && combined.owner() == LiveStrategy.V7; }

    /** The position or entry order that keeps every new entry out, or null. */
    private String openTrade() {
        for (Position p : accountState.getPositions().values()) {
            if (!p.isFlat()) return "a trade is open (" + p.getSymbol() + " " + p.getQuantity() + ")";
        }
        return ladders().isActive(MomentumTrader.SYMBOL) || !executionEngine.getActiveOrders().isEmpty() ? "an entry order rests" : null;
    }

    private boolean isLive(Instant candleTime) {
        WarmupGuard.Tracker w = warmup;
        return running.get() && w != null && w.dropReason(candleTime, null) == null
                && !WarmupGuard.isStaleSignal(candleTime, clock.instant(), STALE_SIGNAL_THRESHOLD_SECONDS);
    }

    /**
     * The shared daily limits and the phase target. While a limit is hit, every call cancels what rests and closes what is
     * open, so a close that failed is repeated with the next candle; its stop stays until the broker accepted the close.
     *
     * @param c the MNQ candle to value the open position with, null = the last price
     */
    private void enforceCombinedLimits(Candle c) {
        if (!combinedResumed) resumeCombined();
        String why = combined.check(clock.instant(), openPnl(c, true), openPnl(c, false));
        if (why != null) {
            if (ladders().isActive(MomentumTrader.SYMBOL)) ladders().cancelAll(why);
            if (accountState.getPositions().keySet().stream().anyMatch(this::isManaged)) flattenAllPositions("COMBINED " + why);
        }
        if (combinedResumed) combined.exposed(openTrade() != null || unbookedCloses.get() > 0);
    }

    private volatile boolean combinedResumed;

    /** Is the trade that was open at the last stop still there? Asked again while the broker's view is not available. */
    private void resumeCombined() {
        BracketBroker.BrokerSnapshot view = brokerView();
        if (view == null) return;
        combined.afterStart(!view.positions.isEmpty(), clock.instant());
        combinedResumed = true;
    }

    /** Orders this program sent, so that a trade made by hand can be told from its own. */
    private final com.topstep.trading.execution.OwnOrders ownOrders;
    /** The connector can read the broker's books: then no entry before they were read once. */
    private final boolean booksNeeded;
    private volatile boolean booksRead;

    /**
     * What the account really made replaces what the engine booked: the owner's own trades and all fees count for the day
     * limits and for what is left to the phase target. Only while the account is flat; a failed read changes nothing and
     * is repeated a minute later.
     */
    void syncAccountBooks() {
        if (combined == null || !combinedResumed || openTrade() != null || unbookedCloses.get() > 0) return;
        try {
            Instant now = clock.instant();
            com.topstep.trading.risk.PhaseTracker tracker = combined.tracker();
            var point = tracker.syncPoint(now);
            if (now.isBefore(point.lastBooked().plusSeconds(BOOKS_SETTLE_SECONDS))) return;   // the broker's books may lag behind the fill
            var books = readBooks(point, now);
            if (books == null || !books.settled()) return;

            var start = com.topstep.trading.connector.AccountBooks.combineStart(books.accountName());
            Double phaseNet = null;
            if (start.isPresent() && combined.settings().phase() == com.topstep.trading.risk.CombinedLimits.Phase.EVAL) {
                if (!(books.balance() > 0)) throw new IllegalStateException("no usable balance for the account: " + books.balance());
                phaseNet = books.balance() - start.getAsDouble();
            }
            var hand = books.sum(point.dayStart(), id -> !ownOrders.contains(id));
            Map<java.time.LocalDate, double[]> days = new java.util.TreeMap<>();
            books.days().forEach((d, v) -> days.put(d, new double[] {v.net(), v.closes()}));
            var sync = new com.topstep.trading.risk.PhaseTracker.BrokerSync(phaseNet, books.netSince(point.since()), books.netSince(point.dayStart()),
                    hand.net(), hand.closes(), days, now);
            if (openTrade() != null || !tracker.reconcile(point, sync, clock.instant())) return;
            booksRead = true;
            if (Double.isFinite(books.balance())) accountState.setCurrentBalance(books.balance());
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.syncAccountBooks", e);
            System.err.println("[ACCOUNT] TopstepX's trades could not be read: " + e.getMessage()
                    + (booksRead ? " (the last numbers stay)" : " (no entries until they are)"));
        }
    }

    /** The first time a month, so that the dashboard has the earlier days; a venue that refuses the range still gives today. */
    private com.topstep.trading.connector.AccountBooks readBooks(com.topstep.trading.risk.PhaseTracker.SyncPoint point, Instant now) throws Exception {
        if (!booksRead) {
            Instant month = now.minus(java.time.Duration.ofDays(BOOKS_FIRST_DAYS));
            try {
                return connector.fetchAccountBooks(month.isBefore(point.since()) ? month : point.since());
            } catch (java.io.IOException e) {
                System.err.println("[ACCOUNT] the last " + BOOKS_FIRST_DAYS + " days could not be read (" + e.getMessage() + "): trying the current day");
            }
        }
        return connector.fetchAccountBooks(point.since());
    }

    /** False for an observe-only position: the owner's own trade. */
    private boolean isManaged(String symbol) {
        BracketOrderManager.BracketOrder b = bracketManager.getBracket(symbol);
        return b == null || !b.observeOnly;
    }

    /** $ of the open positions at the best or worst price of the candle, before fees. */
    private double openPnl(Candle c, boolean best) {
        double sum = 0;
        for (Position p : accountState.getPositions().values()) {
            String symbol = p.getSymbol();
            if (p.isFlat() || !isManaged(symbol)) continue;
            double price = c == null || !symbol.equals(c.getSymbol()) ? executionEngine.getLastPrice(symbol)
                    : p.isLong() == best ? c.getHigh() : c.getLow();
            if (price > 0) sum += calculatePnl(symbol, p.getAvgEntryPrice(), price, Math.abs(p.getQuantity()), p.getSide());
        }
        return sum;
    }

    private final Object combinedEntryLock = new Object();

    /**
     * May this signal become an entry? The caller holds {@link #combinedEntryLock} until the entry is sent.
     *
     * @return the signal at its COMBINED size, or null (logged, never queued)
     */
    private StrategySignalEvent admitCombined(StrategySignalEvent signal) {
        String why = combinedResumed ? combined.check(clock.instant(), 0, 0) : "the broker's positions are not known yet";
        if (why == null && booksNeeded && !booksRead) why = "TopstepX's own profit of this account is not read yet";
        if (why != null) return refuseCombined(signal, "DAY_LIMIT", why, true);

        why = openTrade();
        if (why != null) {
            // A V7 setup whose own trade is open keeps waiting for the end of that trade.
            return refuseCombined(signal, "POSITION", "one position at a time: " + why, !v7HasTheTrade());
        }
        BracketBroker.BrokerSnapshot view = brokerView();
        if (view == null) return refuseCombined(signal, "POSITION", "the broker's view is not available", true);
        if (!view.positions.isEmpty() || !view.ordersFor(signal.getSymbol()).isEmpty()) {
            return refuseCombined(signal, "POSITION", "one position at a time: the broker still shows " + view.positions + " "
                    + view.ordersFor(signal.getSymbol()), true);
        }
        if (signal.getStrategy() == LiveStrategy.MOMENTUM) return signal;   // sized by MomentumTrader

        double points = Math.abs(signal.getEntryPrice() - signal.getStopPrice());
        double risk = riskLimits.getRiskPerTrade();
        int contracts = com.topstep.trading.risk.CombinedLimits.contracts(points, risk);
        if (contracts < 1) {
            return refuseCombined(signal, "SIZE", String.format("SIZE: a stop of %.2f points risks more than $%.0f with one contract", points, risk), true);
        }
        return signal.withQuantity(contracts);
    }

    private StrategySignalEvent refuseCombined(StrategySignalEvent signal, String gate, String why, boolean release) {
        System.out.println("\n⏭ " + signal.getStrategy() + " " + signal.getSide() + " " + signal.getSymbol() + " SKIPPED: " + why);
        publishGate(signal, gate, why, signal.getEntryPrice(), signal.getStopPrice());
        if (release) releaseLatch(signal, gate);
        return null;
    }

    /** The day limits are checked by {@link com.topstep.trading.risk.CombinedLimits}; the risk engine keeps every other check. */
    private RiskLimits combinedRiskLimits() {
        RiskLimits l = riskLimits;
        // Room for one full trade until the day limit is hit: the tested size does not shrink on a losing day.
        // Profit target 0 = off: the phase target counts from the start of the phase, not of the engine.
        return l.toBuilder().maxDailyLoss(l.getMaxDailyLoss() + l.getRiskPerTrade()).profitTarget(0).build();
    }

    /** The narrow view of this runner that the momentum strategy works with; V8: TSS gets the same view. */
    private final class MomentumEngine implements MomentumTrader.Engine, com.topstep.trading.strategy.tss.TssTrader.Engine {
        private static final String SYMBOL = MomentumTrader.SYMBOL;

        @Override public Instant now() { return clock.instant(); }

        @Override public void telemetry(com.topstep.trading.event.GateDecisionEvent event) {   // V8
            com.topstep.trading.event.EngineTelemetry.publish(eventBus, event);
        }

        @Override public boolean isLive(Instant candleTime) { return LiveEngineRunner.this.isLive(candleTime); }

        @Override public String otherTrade() {
            String open = v7HasTheTrade() ? openTrade() : null;
            return open == null ? null : "V7 was first, " + open;
        }

        @Override public boolean stopped() { return combined != null && combined.blocked(clock.instant()) != null; }

        @Override public int position() {
            if (v7HasTheTrade()) return 0;
            BracketOrderManager.BracketOrder b = bracketManager.getBracket(SYMBOL);
            Position p = accountState.getPosition(SYMBOL);
            return p == null || (b != null && b.observeOnly) ? 0 : p.getQuantity();   // observe-only: the owner's own trade
        }

        @Override public boolean entryResting() { return !v7HasTheTrade() && anyEntryResting(); }

        private boolean anyEntryResting() {
            return ladders().isActive(SYMBOL) || !executionEngine.getActiveOrdersList(SYMBOL).isEmpty();
        }

        @Override public String busy() {
            if (accountState.hasPosition(SYMBOL) || bracketManager.hasBracket(SYMBOL)) return "a position is still open";
            if (anyEntryResting()) return "an order still rests";
            BracketBroker.BrokerSnapshot snap = brokerView();
            if (snap == null) return "the broker's view is not available";
            if (snap.position(SYMBOL) != null) return "the broker still shows " + snap.position(SYMBOL);
            return snap.ordersFor(SYMBOL).isEmpty() ? null : "the broker still shows orders " + snap.ordersFor(SYMBOL);
        }

        @Override public double riskPerTrade() { return riskLimits.getRiskPerTrade(); }

        @Override public void enter(StrategySignalEvent signal) { eventBus.publish(signal); }

        @Override public void cancelEntry(String why, Instant candleTime) {
            handleSetupCancelled(new com.topstep.trading.event.SetupCancelledEvent(SYMBOL, why, candleTime));
        }

        @Override public double entryPrice() {
            Position p = accountState.getPosition(SYMBOL);
            return p == null ? Double.NaN : p.getAvgEntryPrice();
        }

        @Override public double realizedPnl() { return accountState.getRealizedPnL(); }

        @Override public void close(String why) { flattenAllPositions(why); }
    }

    /** A closing order that failed without a clear answer: the broker may have executed it all the same. */
    private record UnansweredClose(Position position, BracketOrderManager.BracketOrder bracket, double price, Instant at, String reason) {}

    private final Map<String, UnansweredClose> unansweredCloses = new ConcurrentHashMap<>();

    private BracketBroker.BrokerSnapshot brokerView() {
        try {
            BracketBroker.BrokerSnapshot view = ((BracketBroker) connector).fetchBrokerSnapshot();
            feedFleetLedger(view);   // V8
            return view;
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.brokerView", e);
            return null;
        }
    }

    // V8 (docs/v8/FLEET_CORE.md): this account's broker view reaches the fleet ledger; the fleet-wide reconcile of
    // every account under the login is wired in PR 4. Nothing here decides anything.
    private void feedFleetLedger(BracketBroker.BrokerSnapshot view) {
        if (view == null) return;
        String id;
        com.topstep.trading.fleet.Fleet f;
        if (fleetAccount != null) {
            id = fleetAccount.id();
            f = fleet;
        } else {
            if (credentials == null || !(connector instanceof com.topstep.trading.connector.TopstepConnector)) return;
            id = credentials.accountId;
            f = EngineFacade.getInstance().getFleet();
        }
        try {
            var summary = new com.topstep.trading.connector.TopstepConnector.AccountSummary(id, id, true, true, Double.NaN);
            f.ledger().reconcileOne(
                    com.topstep.trading.connector.TopstepConnector.toSnapshot(summary, view.positions, view.openOrders, clock.instant()), clock.instant());
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.feedFleetLedger", e);
        }
    }

    // ── V8: this account in the fleet (docs/v8/MULTI_ACCOUNT_SPEC.md) ──

    /** Working entry ids this runner told the ledger about, so a gone one is withdrawn. */
    private final java.util.Set<String> ledgerEntries = ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> ledgerRoots = ConcurrentHashMap.newKeySet();
    /** Side and size of the latest entry sent, per symbol: what a resting ladder of ours would open. */
    private final Map<String, StrategySignalEvent> lastEntrySignal = new ConcurrentHashMap<>();

    /**
     * What this account holds and what entry rests, into the fleet ledger at once (between the API reconciles). Called
     * after every entry, fill, close and candle; cheap, and idempotent.
     */
    synchronized void syncFleetLedger() {
        if (fleetAccount == null) return;
        try {
            com.topstep.trading.fleet.FleetLedger ledger = fleet.ledger();
            String id = fleetAccount.id();
            Instant now = clock.instant();
            // What the ledger shows for this account now (its own fills or the last API read): the runner is the authority
            // for its account between two API reads, so a position it closed leaves the ledger at once.
            com.topstep.trading.fleet.FleetLedger.AccountSnapshot shown = ledger.snapshot(id);
            java.util.Set<String> openRoots = new java.util.HashSet<>();
            for (Position p : accountState.getPositions().values()) {
                if (p.isFlat()) continue;
                String root = com.topstep.trading.fleet.FleetLedger.normalizeRoot(p.getSymbol());
                openRoots.add(root);
                ledger.position(id, root, com.topstep.trading.fleet.Side.ofLong(p.isLong()), Math.abs(p.getQuantity()), p.getAvgEntryPrice(), now);
            }
            java.util.Set<String> toClear = new java.util.HashSet<>(ledgerRoots);
            if (shown != null) for (var lp : shown.positions()) toClear.add(lp.root());
            for (String root : toClear) if (!openRoots.contains(root)) ledger.flat(id, root, now);
            ledgerRoots.clear();
            ledgerRoots.addAll(openRoots);

            java.util.Set<String> working = new java.util.HashSet<>();
            for (Order o : executionEngine.getActiveOrders().values()) {
                if (!o.isActive() || o.getOrderId() == null || o.getOrderId().isEmpty()) continue;
                working.add(o.getOrderId());
                ledger.workingEntry(id, o.getOrderId(), o.getSymbol(), com.topstep.trading.fleet.Side.of(o.getSide()), o.getQuantity(), now);
            }
            var lm = ladders;
            for (Map.Entry<String, StrategySignalEvent> e : lastEntrySignal.entrySet()) {
                if (lm == null || !lm.isActive(e.getKey())) continue;
                String oid = "ladder:" + e.getKey();
                working.add(oid);
                ledger.workingEntry(id, oid, e.getKey(), com.topstep.trading.fleet.Side.of(e.getValue().getSide()), e.getValue().getQuantity(), now);
            }
            java.util.Set<String> gone = new java.util.HashSet<>(ledgerEntries);
            if (shown != null) for (var lo : shown.workingEntries()) gone.add(lo.orderId());
            for (String oid : gone) if (!working.contains(oid)) ledger.entryDone(id, oid, now);
            ledgerEntries.clear();
            ledgerEntries.addAll(working);
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.syncFleetLedger", e);
        }
    }

    /** The latest decision lines of this account, for the fleet views. */
    private void rememberDecision(com.topstep.trading.event.GateDecisionEvent e) {
        String state = e.getState() == null ? "" : e.getState();
        if (!(state.equals("SIGNAL") || state.equals("TSS") || state.equals("MOMENTUM") || state.equals("IN_POSITION"))) return;
        recentDecisions.addLast(e);
        while (recentDecisions.size() > RECENT_DECISIONS) recentDecisions.pollFirst();
        lastDecision = new com.topstep.trading.fleet.AccountView.Decision(e.getTimestamp(), e.getGate() + ": " + e.getReason());
    }

    /** Newest last. */
    public List<com.topstep.trading.event.GateDecisionEvent> recentDecisions() { return new ArrayList<>(recentDecisions); }

    /** V8: the account this runner trades, or null for the single-account engine. */
    public com.topstep.trading.fleet.AccountConfig fleetAccount() { return fleetAccount; }

    /** V8: TSS shadow trades booked since the start (empty in LIVE or without TSS). */
    public List<Trade> tssShadowTrades() { return tss == null ? List.of() : tss.shadowTrades(); }

    /** V8: {@code SHADOW} for a TSS account in shadow mode, else {@code LIVE}. */
    public String fleetMode() { return tssConfig != null && tssConfig.shadow() ? "SHADOW" : "LIVE"; }

    /** V8: the day and phase of this account's strategy, or null. */
    public com.topstep.trading.risk.PhaseTracker phaseTracker() {
        return combined != null ? combined.tracker() : tssPhase;
    }

    /** Closes the position and cancels the entries of THIS account (the fleet's per-account Flatten). */
    public void flattenAccount(String reason) {
        var lm = ladders();
        if (lm != null) lm.cancelAll(reason);
        for (Order order : new ArrayList<>(executionEngine.getActiveOrders().values())) {
            try {
                if (order.getOrderId() != null && !order.getOrderId().isEmpty()) connector.cancelOrder(order.getOrderId());
                executionEngine.removeOrderById(order.getSymbol(), order.getOrderId());
            } catch (Exception e) {
                com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.flattenAccount", e);
            }
        }
        flattenAllPositions(reason);
        syncFleetLedger();
    }

    /** What this account tells the fleet (balance, P&amp;L, position, phase, how to flatten). */
    public com.topstep.trading.fleet.AccountFeed fleetFeed() {
        return new com.topstep.trading.fleet.AccountFeed() {
            @Override public double startingBalance() { return accountState.getStartingBalance(); }
            @Override public double balance() { return accountState.getCurrentBalance(); }
            @Override public double todayPnl() { return accountState.getNetDailyPnl() - accountState.getUnrealizedPnL(); }
            @Override public double openPnl() { return accountState.getUnrealizedPnL(); }
            @Override public com.topstep.trading.risk.PhaseTracker phaseTracker() { return LiveEngineRunner.this.phaseTracker(); }
            @Override public com.topstep.trading.fleet.AccountView.PositionView position() {
                for (Position p : accountState.getPositions().values()) {
                    if (p.isFlat()) continue;
                    return new com.topstep.trading.fleet.AccountView.PositionView(p.getSymbol(),
                            com.topstep.trading.fleet.Side.ofLong(p.isLong()), Math.abs(p.getQuantity()), p.getAvgEntryPrice(), p.getOpenedAt());
                }
                return null;
            }
            @Override public int workingOrders() {
                int n = executionEngine.getActiveOrders().size();
                var lm = ladders;
                if (lm != null && lm.isActive(MomentumTrader.SYMBOL)) n++;
                if (bracketManager != null && bracketManager.hasBracket(MomentumTrader.SYMBOL)) n += 2;
                return n;
            }
            @Override public String notFlatReason() {
                com.topstep.trading.fleet.AccountView.PositionView p = position();
                if (p != null) return p.side() + " " + p.qty() + " " + p.symbol() + " open";
                return openTrade();
            }
            @Override public com.topstep.trading.fleet.AccountView.Decision lastDecision() { return lastDecision; }
            @Override public void flatten(String reason) { flattenAccount(reason); }
            @Override public String mode() { return fleetMode(); }
            @Override public Instant asOf() { return clock.instant(); }
        };
    }

    /** V8: the day and phase limits of this account; null unless {@code live.strategy=COMBINED}. */
    public com.topstep.trading.risk.CombinedLimits getCombinedLimits() { return combined; }

    /**
     * Every flatten under MOMENTUM: the stop is cancelled only after the broker ACCEPTED the closing order, so a close
     * that fails, however often, never leaves the position without its stop. (V7 cancels first.)
     *
     * @return true when the position is closed and may leave the engine's books
     */
    private boolean closeKeepingTheStop(Position position, String reason) {
        String symbol = position.getSymbol();
        UnansweredClose earlier = unansweredCloses.get(symbol);
        if (earlier != null && earlier.position != position) earlier = null;   // of a trade that is over
        BracketBroker.BrokerSnapshot view = brokerView();
        if (earlier != null && (view == null || Duration.between(earlier.at, clock.instant()).toMillis() < BracketOrderManager.STOP_ACK_GRACE_MS)) {
            System.err.println("  ❌ " + symbol + ": an earlier close got no answer and the broker's view is "
                    + (view == null ? "not available" : "too fresh to trust") + " — not sent twice, the stop stays");
            return false;
        }
        BracketBroker.BrokerPosition held = view == null ? null : view.position(symbol);
        if (view != null && (held == null || held.isLong != position.isLong())) {
            System.err.println("  ⚠ " + symbol + ": the broker does not hold this position any more — nothing sent");
            OrderSide exit = position.isLong() ? OrderSide.SELL : OrderSide.BUY;
            // Its stop still works, so it was the unanswered close. Otherwise the stop filled and its report is on the way.
            boolean tracked = bracketManager.hasBracket(symbol);
            if (held == null && (!tracked || !view.stopsFor(symbol, exit).isEmpty()) && !bookUnansweredClose(symbol) && !tracked) {
                System.err.println("[LIVE] ERROR " + symbol + " released: nobody reported how it was closed, P&L unknown");
                accountState.closePosition(symbol);
                if (combined != null) combined.unknownResult(symbol + " was closed and its exit was never reported", clock.instant());
            }
            return false;
        }
        try {
            submitClose(position, reason);
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.flattenClose", e);
            System.err.println("  ❌ Failed to close " + symbol + ": " + e.getMessage() + " — its stop keeps working");
            unansweredCloses.put(symbol, new UnansweredClose(position, bracketManager.getBracket(symbol),
                    executionEngine.getLastPrice(symbol), clock.instant(), reason));
            return false;
        }
        unansweredCloses.remove(symbol);
        bracketManager.cancelBracket(symbol, "Position flattened: " + reason);
        return true;
    }

    /**
     * The broker is flat and a close of ours got no answer: that close did it. Its fill price is unknown, so the last
     * price at that moment is booked; without it the loss limits would not see the trade. The balance sync sets the
     * balance to the broker's figure and does not add to booked P&L, so nothing counts twice.
     *
     * @return false when there is no such close
     */
    private boolean bookUnansweredClose(String symbol) {
        UnansweredClose u = unansweredCloses.remove(symbol);   // whoever removes it books it
        if (u == null || accountState.getPosition(symbol) != u.position) return false;
        System.err.println("[LIVE] " + symbol + " close got no answer but was executed: booking an ESTIMATE at the last price " + u.price);
        accountState.closePosition(symbol);
        if (bracketManager.hasBracket(symbol)) bracketManager.cancelBracket(symbol, "Position flattened: " + u.reason);
        executionEngine.clearOrderLevelsIfIdle(symbol);
        bookFlatten(u.position, u.position.getOpenedAt(), u.price, u.reason + " (estimated price)");
        return true;
    }

    /**
     * The close was executed, and then its still resting stop filled too: the broker was reversed. Stop fill and buy-back
     * are booked and cancel each other out; the close itself is added here. The stop counted the trade already.
     */
    private void bookReversedClose(BracketOrderManager.BracketOrder bracket) {
        UnansweredClose u = unansweredCloses.get(bracket.symbol);
        if (u == null || u.bracket != bracket || !unansweredCloses.remove(bracket.symbol, u)) return;
        double pnl = calculatePnl(bracket.symbol, bracket.entryPrice, u.price, bracket.totalQuantity, bracket.entrySide);
        System.err.println("[LIVE] " + bracket.symbol + " close got no answer but was executed: booking an ESTIMATE of $" + pnl
                + " at the last price " + u.price);
        accountState.recordRealizedPnL(pnl);
    }

    /** Never fails the start: without the history momentum does not trade, and the boot summary says so. */
    private void seedMomentum() {
        if (momentum == null) return;
        try {
            momentum.seed(connector.fetchThirtyMinuteBars(MomentumTrader.SYMBOL, MomentumTrader.HISTORY_CALENDAR_DAYS));
        } catch (Exception e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.seedMomentum", e);
            System.err.println("❌ ERROR momentum history not loaded: " + e.getMessage());
        }
    }

    void checkMomentumFeed() {
        try {
            if (running.get()) momentum.checkFeed();
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.momentumFeed", e);
        }
    }

    // ── V7: advisors + entry ladder ─────────────────────────────────────
    private final com.topstep.trading.entry.EntryPlanner entryPlanner = new com.topstep.trading.entry.EntryPlanner();
    private com.topstep.trading.execution.LadderEntryManager ladders;

    /** Null only without a bracket broker. Idle, and without any broker call, while no ladder exists. */
    private synchronized com.topstep.trading.execution.LadderEntryManager ladders() {
        if (ladders == null && bracketManager != null) {
            ladders = new com.topstep.trading.execution.LadderEntryManager((BracketBroker) connector, bracketManager,
                    executionEngine,
                    new LiveLadderHost(accountState, executionEngine, eventBus,
                            (signal, price) -> {
                                if (multiEngine != null) {
                                    multiEngine.getRiskManager().recordPositionOpened(signal.getSymbol(),
                                            signal.getSide() == OrderSide.BUY, price);
                                }
                                if (fleetAccount != null) syncFleetLedger();   // V8: the fill reaches the fleet ledger at once
                            },
                            (signal, b) -> {
                                if (com.topstep.trading.strategy.stdvote.ScalpConfig.isEnabled()) {
                                    armScalpBreakevenIfConfigured(b.symbol, b.entryPrice, b.stopPrice, b.isLong(),
                                            getTickSize(b.symbol));
                                }
                            },
                            this::releaseUnexecutedSignal, this::notifyPositionClosed,
                            (symbol, why) -> activateKillSwitch(symbol + ": " + why)),
                    new com.topstep.trading.execution.OrderStore(orderStore), clock::millis);
            ladders.setEntryBlock(entryPlanner.advisors()::entryBlock);
        }
        return ladders;
    }

    /** Test hook: ready for signals without {@link #start()} (which runs on the wall clock). */
    void openForSignals(WarmupGuard.Tracker ready) {
        this.warmup = ready;
        this.running.set(true);
        eventBus.start();
        ladders();
    }

    EventBus getEventBusForTest() { return eventBus; }

    void handleStrategySignal(StrategySignalEvent signal) {
        publishSignalDecision(signal, "SIGNAL received");
        // ── WARMUP GUARD (V5 RC-15, deterministic): every required feed live
        // (or timeout + WARN), and the signal's CANDLE time not before the
        // warmup-completion candle. Dropped signals publish + count.
        WarmupGuard.Tracker w = warmup;
        String warmupDrop = (w == null)
                ? "WARMUP: engine not started"
                : w.dropReason(signal.getCandleTime(), signal.getTimestamp());
        if (warmupDrop == null) {
            // Staleness (LIVE only): the signal's candle (or, for a legacy
            // signal without one, its symbol's latest candle) must be recent
            // vs wall clock — never "no candle for some OTHER symbol".
            Instant ref = signal.getCandleTime() != null
                    ? signal.getCandleTime() : lastCandleTs.get(signal.getSymbol());
            if (WarmupGuard.isStaleSignal(ref, clock.instant(), STALE_SIGNAL_THRESHOLD_SECONDS)) {
                warmupDrop = "WARMUP: stale signal (candle " + ref + " older than "
                        + STALE_SIGNAL_THRESHOLD_SECONDS + "s vs wall clock)";
            }
        }
        if (warmupDrop != null) {
            warmupDrops.incrementAndGet();
            WarmupGuard.recordDrop();
            System.out.println("[Warmup] dropping " + signal.getSignalType() + " " + signal.getSymbol()
                    + " — " + warmupDrop);
            publishGate(signal, "WARMUP", warmupDrop,
                    signal.getCandleTime() == null ? Double.NaN : signal.getCandleTime().getEpochSecond(),
                    (w == null || w.completionCandleTime() == null) ? Double.NaN
                            : w.completionCandleTime().getEpochSecond());
            releaseLatch(signal, "warmup suppression");
            return;
        }

        // Only the strategy named by live.strategy trades; what the other one wanted is logged.
        boolean mayTrade = combined != null ? MomentumTrader.SYMBOL.equals(signal.getSymbol()) : signal.getStrategy() == liveStrategy;
        if (!mayTrade) {
            String why = "SHADOW: live.strategy=" + liveStrategy + ", " + signal.getStrategy() + " signal not executed ("
                    + signal.getSide() + " " + signal.getQuantity() + " @ " + signal.getEntryPrice() + ")";
            System.out.println("\n👁 " + signal.getSymbol() + " " + why);
            publishGate(signal, "SHADOW", why, signal.getEntryPrice(), signal.getStopPrice());
            releaseLatch(signal, "shadow signal");
            return;
        }

        // ── FLATTEN / NO-ENTRY safety net (SACRED): no new entry inside
        // 14:45–17:00 CT whatever the session gate said.
        Instant entryTime = signal.getCandleTime() != null ? signal.getCandleTime() : Instant.now();
        if (com.topstep.trading.risk.RiskConfig.inNoEntryBlock(entryTime)) {
            String why = "FLATTEN: no new entries 14:45-17:00 CT (signal candle " + entryTime + ")";
            System.out.println("\n❌ LIVE Signal DENIED: " + why);
            publishGate(signal, "FLATTEN", why, entryTime.getEpochSecond(), Double.NaN);
            releaseLatch(signal, "no-entry block");
            return;
        }

        if (paused.get() || killSwitchActive.get() || flatteningPositions.get()) {
            System.out.println("\n⏸ Signal ignored (paused/kill/flattening): " + signal.getReason());
            publishGate(signal, "PAUSED", "ENGINE: paused / kill switch / flattening — signal not executed",
                    Double.NaN, Double.NaN);
            releaseLatch(signal, "paused/kill/flattening");
            return;
        }

        // V8: a TSS entry takes the momentum path (one limit through the market, no ladder, no advisor).
        boolean isMomentum = signal.getStrategy() == LiveStrategy.MOMENTUM || signal.getStrategy() == LiveStrategy.TSS;
        // V7 setups get the news pause from their advisors; momentum and COMBINED use none, so the pause is asked here.
        String newsPause = isMomentum || combined != null ? entryPlanner.advisors().entryBlock(clock.instant()) : null;
        if (newsPause != null) {
            System.out.println("\n❌ LIVE Signal DENIED: " + newsPause);
            publishGate(signal, "NEWS", newsPause, Double.NaN, Double.NaN);
            releaseLatch(signal, "news pause");
            return;
        }

        // V8 spec 3.2: every entry asks the hedge interlock first; a block skips the signal (exits never ask).
        if (fleetAccount != null) {
            com.topstep.trading.fleet.HedgeInterlock.Decision gate = fleet.interlock().check(fleetAccount.key(), signal.getSymbol(),
                    com.topstep.trading.fleet.Side.of(signal.getSide()));
            if (!gate.allowed()) {
                String why = "HEDGE: " + gate.reason();
                System.out.println("\n⏭ " + signal.getStrategy() + " " + signal.getSide() + " " + signal.getSymbol() + " SKIPPED (account "
                        + fleetAccount.key() + "): " + why);
                publishGate(signal, "HEDGE", why, signal.getEntryPrice(), signal.getStopPrice());
                releaseLatch(signal, "hedge interlock");
                return;
            }
        }

        if (combined == null) {
            placeEntry(signal, isMomentum);
            return;
        }
        // Signals arrive on several threads: the second of two simultaneous ones must see the order of the first.
        synchronized (combinedEntryLock) {
            StrategySignalEvent admitted = admitCombined(signal);
            if (admitted != null) placeEntry(admitted, isMomentum);
        }
    }

    private void placeEntry(StrategySignalEvent signal, boolean isMomentum) {
        String symbol = signal.getSymbol();
        TradeTier newTier = signal.getTier();

        // V7: a resting ladder is ONE pending entry with the same tier-upgrade rule.
        if (ladders() != null && ladders().isActive(symbol) && !ladders().makeWay(symbol, newTier)) {
            System.out.println("\n⏭ Signal SKIPPED - a laddered entry already exists for " + symbol);
            return;
        }

        // STEP 0: Check for duplicate orders - but allow higher-tier signals to replace lower-tier pending orders
        java.util.List<Order> existingOrders = executionEngine.getActiveOrdersList(symbol);
        if (!existingOrders.isEmpty()) {
            // Get the tier of the existing pending order
            ExecutionEngine.EnhancedOrderLevels existingLevels = executionEngine.getOrderLevels(symbol);
            TradeTier existingTier = (existingLevels != null) ? existingLevels.getTier() : TradeTier.TIER_1;

            // Compare tiers - higher tier level = better quality signal
            if (newTier.getLevel() > existingTier.getLevel()) {
                // NEW SIGNAL IS HIGHER TIER - Cancel existing and allow new one
                System.out.println("\n🔄 TIER UPGRADE: Cancelling " + existingTier + " for " + newTier);
                System.out.println("  Symbol: " + symbol);

                // Cancel all existing orders for this symbol
                for (Order pending : existingOrders) {
                    try {
                        String orderId = pending.getOrderId();
                        if (orderId != null && !orderId.isEmpty()) {
                            connector.cancelOrder(orderId);
                            System.out.println("  ✓ Cancelled pending order: " + orderId +
                                " (" + pending.getSide() + " @ " + String.format("%.5f", pending.getLimitPrice()) + ")");
                        }
                    } catch (Exception e) {
                        com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.cancelOnTierUpgrade", e);
                        System.err.println("  ❌ Failed to cancel order: " + e.getMessage());
                        // Even if cancel fails, we'll continue - the old order may have already filled
                    }
                }

                // Remove from execution engine
                executionEngine.removeOrder(symbol);
                System.out.println("  Proceeding with higher-tier signal...");

                // Continue to process the new higher-tier signal
            } else {
                // EXISTING ORDER IS EQUAL OR HIGHER TIER - Keep it
                System.out.println("\n⏭ Signal SKIPPED - pending order already exists for " + symbol);
                System.out.println("  Pending tier: " + existingTier + " | New signal tier: " + newTier);
                System.out.println("  (Only higher-tier signals can replace lower-tier pending orders)");
                for (Order pending : existingOrders) {
                    System.out.println("    - " + pending.getSide() + " @ " +
                        String.format("%.5f", pending.getLimitPrice()) + " (status: " + pending.getStatus() + ")");
                }
                return;
            }
        }

        // Also check if we already have a position (belt and suspenders)
        if (accountState.hasPosition(symbol)) {
            Position existingPos = accountState.getPosition(symbol);
            if (!existingPos.isFlat()) {
                System.out.println("\n⏭ Signal SKIPPED - already have position in " + symbol);
                System.out.println("  Current: " + existingPos);
                return;
            }
        }

        // An entry whose stop the market has already reached would fill and be stopped out at once.
        double lastPrice = executionEngine.getLastPrice(signal.getSymbol());
        if ((entryPlanner.settings().ladder() || combined != null) && com.topstep.trading.entry.EntryPlanner.stopAlreadyReached(signal.getSide(), signal.getStopPrice(), lastPrice)) {
            String why = "PRICE: last price " + lastPrice + " is already at or beyond the stop " + signal.getStopPrice();
            System.out.println("\n❌ Signal DENIED: " + why);
            publishGate(signal, "PRICE", why, lastPrice, signal.getStopPrice());
            releaseLatch(signal, "price beyond the stop");
            return;
        }

        // STEP 1: Validate with TradingRiskManager (correlation, consecutive loss, position limits)
        if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
            RiskDecision riskManagerDecision = multiEngine.validateSignalWithRiskManager(signal);
            if (!riskManagerDecision.isApproved()) {
                System.out.println("\n❌ LIVE Signal BLOCKED by TradingRiskManager: " + signal.getReason());
                System.out.println("  Reason: " + riskManagerDecision.getReason());
                publishGate(signal, "RISK", "RISK: TradingRiskManager — " + riskManagerDecision.getReason(),
                        Double.NaN, Double.NaN);
                releaseLatch(signal, "TradingRiskManager block");
                return;
            }

            // Check market conditions
            String conditionIssue = multiEngine.checkMarketConditions(signal);
            if (conditionIssue != null) {
                System.out.println("\n❌ LIVE Signal SKIPPED: " + signal.getReason());
                System.out.println("  Reason: " + conditionIssue);
                publishGate(signal, "MARKET", "MARKET: " + conditionIssue, Double.NaN, Double.NaN);
                releaseLatch(signal, "market conditions");
                return;
            }
        }

        // STEP 2 + 3 (AGENT-05.10): the ONE risk section, shared with the tape
        // harness. risk.phaseAware=false (default) = the proven path:
        // riskEngine.evaluate(signal, accountState, riskLimits) with the static
        // riskPerTrade. risk.phaseAware=true = PhaseAwareRiskCalculator (quality
        // gate, zone x quality budget) then riskEngine.evaluate(..., dynamicRisk).
        // risk.haltOnProfitTarget (LIVE true) refuses entries once the TRACKED
        // realized P&L since engine start reaches the profit target.
        com.topstep.trading.risk.LiveRiskPath.Decision riskStep =
                livePath.evaluate(signal, accountState, combined == null ? riskLimits : combinedRiskLimits(), riskEngine);
        if (riskStep.deniedBeforeEngine()) {
            String layer = riskStep.deniedBy() == com.topstep.trading.risk.LiveRiskPath.DeniedBy.PHASE_AWARE_GATE
                    ? "PhaseAwareRiskCalculator" : "profit-target halt";
            System.out.println("\n❌ Signal DENIED by " + layer + ": " + signal.getReason());
            System.out.println("  Reason: " + riskStep.reason());
            publishGate(signal, "RISK", riskStep.reason(), riskStep.effectiveBudget(), Double.NaN);
            releaseLatch(signal, layer + " deny");
            return;
        }
        RiskDecision decision = riskStep.riskDecision();

        if (decision.isAllowed()) {
            System.out.println("\n✓ LIVE Signal APPROVED: " + signal.getReason());
            System.out.println("  Tier: " + signal.getTier() + " | R:R: 1:" + signal.getRiskRewardRatio());
            System.out.println("  Risk path " + riskStep.path() + ": per-trade budget $"
                + String.format("%.2f", riskStep.effectiveBudget()) +
                " (zone=" + riskStep.zone() + ", quality=" + riskStep.setupQuality() + ")");
            System.out.println("  Quantity: " + signal.getQuantity() + " | " + decision.getReason());

            // COMBINED sends the tested size: no ladder, and no advisor changes size or target.
            com.topstep.trading.entry.EntryPlanner.Decision entry = combined != null
                    ? new com.topstep.trading.entry.EntryPlanner.Decision(false, decision.getOrder(), null,
                            com.topstep.trading.advice.AdvisorChain.Result.UNCHANGED)
                    : entryPlanner.plan(signal, decision.getOrder(),
                    riskStep.effectiveBudget(), accountState, riskLimits);
            if (!entry.advice().advices().isEmpty()) {
                System.out.println("  " + entry.advisorSummary());
                publishGate(signal, "ADVISOR", entry.advisorSummary(), entry.advice().sizeMultiplier(), entry.advice().target());
            }
            if (entry.skip()) {
                releaseLatch(signal, "advisor skip");
                return;
            }
            // A momentum entry is a ladder of ONE limit: that path survives a crash, a lost response and a fill that
            // races its cancel. One target means no partial and no breakeven.
            com.topstep.trading.entry.LadderPlan plan = isMomentum || combined != null
                    ? com.topstep.trading.entry.EntryPlanner.singleRung(signal, entry.order()) : entry.plan();
            if (plan != null && ladders() != null) {
                executionEngine.recordSignalContext(symbol, newTier, parseConfluenceFromReason(signal.getReason()));
                publishSignalDecision(signal, "APPROVED: ladder " + plan.rungs());
                lastEntrySignal.put(symbol, signal);
                if (combined != null) combined.opening(signal.getStrategy());
                ladders().submit(signal, plan, isMomentum ? MomentumTrader.ENTRY_TTL_MINUTES : entryPlanner.settings().ttlMinutes());
                if (fleetAccount != null) syncFleetLedger();   // V8: the other account sees this entry at once
                if (paused.get() || killSwitchActive.get()) ladders().cancelAll("paused / kill switch");   // pressed meanwhile
                if (combined != null && combined.blocked(clock.instant()) instanceof String why) ladders().cancelAll(why);
                printAccountStatus();
                return;
            }

            try {
                Order order = entry.order();

                // CRITICAL: Register order with execution engine FIRST (before connector)
                // This prevents race condition where connector callback fires before order is tracked
                executionEngine.submitOrderEnhanced(
                    order,
                    signal.getStopPrice(),
                    signal.getTargetPrice(),
                    signal.getTier(),
                    signal.getPartialProfitTargets()
                );

                // Record signal context for trade journal enrichment
                List<String> confluenceFactors = parseConfluenceFromReason(signal.getReason());
                executionEngine.recordSignalContext(signal.getSymbol(), signal.getTier(), confluenceFactors);

                // THEN submit to live market via connector. AGENT-05.12: this
                // is the one place an order is KNOWN to be a new entry, so it
                // goes through submitEntryOrder, which refuses an entry on a
                // calendar-guessed contract the broker cannot confirm.
                // Protective / closing orders keep using submitOrder.
                String orderId = connector.submitEntryOrder(order, (id, status, fillPrice, fillQty) -> {
                    handleOrderUpdate(id, status, fillPrice, fillQty, order, signal);
                });

                order.setOrderId(orderId);
                System.out.println("  Order submitted: " + orderId);
                publishSignalDecision(signal, "APPROVED: " + decision.getReason());
                if (fleetAccount != null) syncFleetLedger();   // V8

                printAccountStatus();

            } catch (Exception e) {
                com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.submitOrder", e);
                orderPathErrors.incrementAndGet();
                System.err.println("❌ ERROR Order submission failed: " + e.getMessage());
                publishGate(signal, "ORDER", "ORDER: submission failed — " + e.getMessage(),
                        Double.NaN, Double.NaN);
                // The order never reached the market — free the strategy.
                executionEngine.removeOrder(signal.getSymbol());
                releaseLatch(signal, "order submission failed");
            }

        } else {
            System.out.println("\n❌ Signal DENIED by PropFirmRiskEngine: " + signal.getReason());
            System.out.println("  Reason: " + decision.getReason());
            // PropFirmRiskEngine already published RISK/SIZE with its numbers.
            releaseLatch(signal, "PropFirmRiskEngine deny: " + decision.getReason());
        }
    }

    // ── V5 Agent 01: wiring assertions + runtime gate telemetry ─────────

    /** Throws when the candle path's handler is missing or the bus is not running. */
    void assertWiredForCandles() {
        if (eventBus.handlerCount(StrategySignalEvent.class) == 0) {
            throw new IllegalStateException("LIVE wiring: no StrategySignalEvent handler subscribed before the first candle");
        }
        if (!eventBus.isRunning()) {
            throw new IllegalStateException("LIVE wiring: EventBus not running before the first candle");
        }
    }

    /** Records (once) whether the wiring was complete when the first candle arrived. */
    private void verifyWiringAtFirstCandle(Candle candle) {
        if (!firstCandleSeen.compareAndSet(false, true)) return;
        boolean ok = eventBus.handlerCount(StrategySignalEvent.class) > 0 && eventBus.isRunning();
        wiredBeforeFirstCandle = ok;
        if (!ok) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.wiring",
                    "first candle " + candle.getSymbol() + " @ " + candle.getTimestamp()
                            + " arrived before the signal handler / EventBus were ready");
        }
    }

    /** True when the first candle found every handler subscribed and the bus running. */
    boolean wasWiredBeforeFirstCandle() {
        return wiredBeforeFirstCandle;
    }

    /**
     * One GateDecisionEvent per setup TRANSITION for a candle whose symbol
     * has a live setup: which gate holds it now. numberA = candle close,
     * numberB = setup raid score.
     */
    private void publishSetupDecision(Candle candle) {
        try {
            var s = com.topstep.trading.strategy.stdvote.StdvOteRegistry.get(candle.getSymbol());
            if (s.isEmpty()) return;
            var ctx = s.get().getSetupContext();
            String state = ctx.state == null ? "IDLE" : ctx.state.name();
            String gate = ctx.lastGateFailed;
            if ("IDLE".equals(state) && gate == null) {
                lastSetupDecision.remove(candle.getSymbol());
                return;
            }
            String keyNow = state + "|" + gate;
            if (keyNow.equals(lastSetupDecision.put(candle.getSymbol(), keyNow))) return;
            com.topstep.trading.event.EngineTelemetry.publish(eventBus,
                    new com.topstep.trading.event.GateDecisionEvent(candle.getSymbol(),
                            candle.getTimestamp(), com.topstep.trading.event.EngineTelemetry.sessionOf(candle.getTimestamp()),
                            state, gate == null ? "SETUP-" + state : "SETUP",
                            gate == null ? "setup progressing (no gate failed)" : gate,
                            candle.getClose(), ctx.raidScore));
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.publishSetupDecision", e);
        }
    }

    /**
     * One GateDecisionEvent per signal outcome (received / warmup drop /
     * pause / risk deny / approved). numberA = signal R:R, numberB = signal
     * quantity; the reason carries the deciding component's text.
     */
    private void publishSignalDecision(StrategySignalEvent signal, String why) {
        String w = why == null ? "" : why;
        String lw = w.toLowerCase(java.util.Locale.ROOT);
        String gate = lw.startsWith("signal") ? "SIGNAL"
                : lw.startsWith("approved") ? "RISK-APPROVED"
                : lw.contains("warm") || lw.contains("stale") ? "WARMUP"
                : lw.contains("pause") ? "PAUSED"
                : lw.contains("broker") || lw.contains("submission") || lw.contains("unfilled") ? "EXEC"
                : "RISK";
        // AGENT-05 (RC-15): candle time when the signal carries one (D-01 fixed).
        Instant t = signal.getCandleTime() != null ? signal.getCandleTime() : signal.getTimestamp();
        com.topstep.trading.event.EngineTelemetry.publish(eventBus,
                new com.topstep.trading.event.GateDecisionEvent(signal.getSymbol(), t,
                        com.topstep.trading.event.EngineTelemetry.sessionOf(t), "SIGNAL", gate, w,
                        signal.getRiskRewardRatio(), signal.getQuantity()));
    }

    /**
     * Handle order status updates from the connector.
     * CRITICAL: Updates order status to prevent ExecutionEngine from double-processing fills.
     */
    private void handleOrderUpdate(String orderId, OrderStatus status, Double fillPrice, Integer fillQty,
                                   Order order, StrategySignalEvent signal) {
        System.out.println("Order Update: " + orderId + " -> " + status);

        // V7 (H3): an entry that fills in parts is protected increment by increment. fillQty is what
        // filled since the previous update; an order filled in one go takes the path below as before.
        if (signal != null && ladders() != null) {
            if (status == OrderStatus.PARTIALLY_FILLED && !ladders().isActive(order.getSymbol())) {
                order.setOrderId(orderId);
                ladders().takeOver(signal, order, com.topstep.trading.entry.EntryPlanner.singleRung(signal, order),
                        (int) ORDER_TIMEOUT_MINUTES);
            }
            if (ladders().onForeignUpdate(orderId, status, fillPrice, fillQty)) {
                return;
            }
        }

        // CRITICAL: Update order status FIRST to prevent ExecutionEngine from double-filling
        order.updateStatus(status);

        if (status == OrderStatus.FILLED && fillQty != null) {
            double effectiveFill = (fillPrice != null && fillPrice > 0)
                ? fillPrice
                : (order.getLimitPrice() != null && order.getLimitPrice() > 0 ? order.getLimitPrice() : signal.getEntryPrice());

            System.out.println("  Filled at $" + String.format("%.5f", effectiveFill) + " x " + fillQty);

            // CRITICAL: Record the fill on the order to mark it as not active
            order.recordFill(fillQty, effectiveFill);

            // Remove order from ExecutionEngine's active orders to prevent double-processing
            executionEngine.removeOrderById(order.getSymbol(), orderId);

            // Update position in account state
            Position position = accountState.getPosition(order.getSymbol());
            if (position == null) {
                position = new Position(order.getSymbol(), order.getSide());
                accountState.addPosition(position);
            }

            // FIX: Apply signed quantity - Position expects positive for BUY, negative for SELL
            int signedFillQty = (order.getSide() == OrderSide.BUY) ? fillQty : -fillQty;
            position.updateWithFill(signedFillQty, effectiveFill);
            System.out.println("  Position updated: " + position);

            // Record position opened in TradingRiskManager (NOW that order is actually filled)
            if (MULTI_INSTRUMENT_MODE && multiEngine != null && signal != null) {
                boolean isBullish = signal.getSide() == OrderSide.BUY;
                multiEngine.getRiskManager().recordPositionOpened(
                    signal.getSymbol(), isBullish, fillPrice
                );
            }

            // CRITICAL: Submit stop loss and take profit orders to the exchange
            // This provides protection even if the bot crashes
            if (signal != null && connector instanceof BracketBroker) {
                submitProtectiveOrders(signal, fillQty, effectiveFill, orderId);
                followPlainEntry(order.getSymbol(), fillQty, effectiveFill);
            }
        }

        if (status == OrderStatus.REJECTED) {
            System.err.println("  ❌ ORDER REJECTED!");
            // Remove rejected order from ExecutionEngine
            executionEngine.removeOrderById(order.getSymbol(), orderId);
            // No position will ever exist for this entry — free the strategy.
            if (order.getFilledQuantity() == 0 && signal != null) {
                releaseUnexecutedSignal(signal, "entry order REJECTED by broker");
            }
        }

        if (status == OrderStatus.CANCELED) {
            // Remove cancelled order from ExecutionEngine
            executionEngine.removeOrderById(order.getSymbol(), orderId);
            // AGENT-05.3: a cancel WE requested because the setup ended —
            // the strategy already released its latch; releasing again
            // could invalidate the NEXT setup.
            boolean setupCancel = orderId != null && setupCancelledOrderIds.remove(orderId);
            // A cancel with zero fill means the entry died unexecuted.
            if (!setupCancel && order.getFilledQuantity() == 0 && signal != null) {
                releaseUnexecutedSignal(signal, "entry order CANCELED unfilled");
            }
        }
    }

    /**
     * Submit protective stop loss and take profit orders after entry is filled.
     * Uses BracketOrderManager for OCO (One Cancels Other) management.
     * CRITICAL: These orders are placed on the exchange for protection even if bot crashes.
     *
     * Directional rules:
     * - LONG position: SL = Sell Stop Market (below entry), TP = Sell Limit (above entry)
     * - SHORT position: SL = Buy Stop Market (above entry), TP = Buy Limit (below entry)
     */
    private void submitProtectiveOrders(StrategySignalEvent signal, int quantity, double fillPrice, String entryOrderId) {
        if (bracketManager == null) {
            System.err.println("  ❌ ERROR BracketOrderManager not available - position is UNPROTECTED!");
            emergencyFlattenUnprotected(signal, quantity, fillPrice, "no bracket manager");
            return;
        }

        String symbol = signal.getSymbol();
        double stopPrice = signal.getStopPrice();
        double targetPrice = signal.getTargetPrice();

        // Fallback: if strategy prices are missing (should not happen), pull from execution engine
        ExecutionEngine.EnhancedOrderLevels levels = executionEngine.getOrderLevels(symbol);
        if ((stopPrice <= 0 || targetPrice <= 0) && levels != null) {
            stopPrice = levels.getCurrentStopPrice();
            targetPrice = levels.getFinalTargetPrice();
        }

        // AGENT-05: the early returns below leave a FILLED position without a
        // bracket (DIAGNOSIS_V5 §5 LiveEngineRunner:1080-1137) — execution-path
        // safety net (flatten / protective stop + ERROR counter) is Agent 05's.
        if (stopPrice <= 0 || targetPrice <= 0) {
            System.err.println("  ❌ ERROR Invalid bracket prices for " + symbol + " (stop=" + stopPrice + ", target=" + targetPrice + ")");
            emergencyFlattenUnprotected(signal, quantity, fillPrice, "invalid bracket prices");
            return;
        }

        double tickSize = getTickSize(symbol);

        double roundedStop = roundToTick(stopPrice, tickSize);
        double roundedTarget = roundToTick(targetPrice, tickSize);

        if (Math.abs(stopPrice - roundedStop) > 1e-9 || Math.abs(targetPrice - roundedTarget) > 1e-9) {
            System.out.println("  [TICK ALIGN] " + symbol + " stop " + stopPrice + " -> " + roundedStop +
                ", target " + targetPrice + " -> " + roundedTarget + " (tick=" + tickSize + ")");
        }

        stopPrice = roundedStop;
        targetPrice = roundedTarget;

        // Validate bracket order prices based on direction
        boolean isLong = signal.getSide() == OrderSide.BUY;

        if (isLong) {
            // LONG: stopPrice < fillPrice < targetPrice
            if (stopPrice >= fillPrice) {
                System.err.println("  ❌ ERROR Invalid LONG bracket: stop (" + stopPrice + ") >= fill (" + fillPrice + ")");
                emergencyFlattenUnprotected(signal, quantity, fillPrice, "invalid LONG bracket geometry");
                return;
            }
            if (targetPrice <= fillPrice) {
                System.err.println("  ❌ ERROR Invalid LONG bracket: target (" + targetPrice + ") <= fill (" + fillPrice + ")");
                emergencyFlattenUnprotected(signal, quantity, fillPrice, "invalid LONG bracket geometry");
                return;
            }
        } else {
            // SHORT: targetPrice < fillPrice < stopPrice
            if (stopPrice <= fillPrice) {
                System.err.println("  ❌ ERROR Invalid SHORT bracket: stop (" + stopPrice + ") <= fill (" + fillPrice + ")");
                emergencyFlattenUnprotected(signal, quantity, fillPrice, "invalid SHORT bracket geometry");
                return;
            }
            if (targetPrice >= fillPrice) {
                System.err.println("  ❌ ERROR Invalid SHORT bracket: target (" + targetPrice + ") >= fill (" + fillPrice + ")");
                emergencyFlattenUnprotected(signal, quantity, fillPrice, "invalid SHORT bracket geometry");
                return;
            }
        }

        System.out.println("  Bracket validated: " + (isLong ? "LONG" : "SHORT") +
            " | Stop: " + stopPrice + " | Entry: " + fillPrice + " | Target: " + targetPrice);

        // Get tick size for breakeven calculation is on line 707
        

        // Use enhanced tiered bracket if quantity > 1 (multiple contracts enable partial profits)
        // Otherwise use legacy single-level bracket
        TradeTier tier = signal.getTier();

        // SCALP MODE (SA3): exactly ONE take-profit at the signal target —
        // never the tier TP ladder (its 2R/3R/5R levels would rest beyond a
        // 1R-capped scalp target). Single OCO bracket via the legacy
        // createBracket path, plus an optional breakeven trigger at +0.5R.
        if (com.topstep.trading.strategy.stdvote.ScalpConfig.isEnabled()) {
            System.out.println("  Using SCALP bracket: single TP @ " + targetPrice
                + " (" + quantity + " contracts)");
            bracketManager.createBracket(
                symbol,
                entryOrderId,
                fillPrice,
                quantity,
                signal.getSide(),
                stopPrice,
                targetPrice
            );
            armScalpBreakevenIfConfigured(symbol, fillPrice, stopPrice, isLong, tickSize);
            return;
        }

        if (quantity > 1 && tier != null) {
            // ENHANCED: Multi-level take profits with breakeven after first partial
            System.out.println("  Using TIERED bracket: " + tier + " with " + quantity + " contracts");
            bracketManager.createBracketWithPartials(
                symbol,
                entryOrderId,
                fillPrice,
                quantity,
                signal.getSide(),
                stopPrice,
                targetPrice,
                tier,
                tickSize
            );
        } else {
            // LEGACY: Single take profit level (for 1 contract or no tier)
            bracketManager.createBracket(
                symbol,
                entryOrderId,
                fillPrice,
                quantity,
                signal.getSide(),
                stopPrice,
                targetPrice
            );
        }
    }

    /**
     * SCALP mode breakeven: when {@code scalp.breakevenAtHalfR} is true
     * (the default), arm the existing BracketOrderManager price trigger so
     * the stop moves to entry once price reaches +0.5R in the trade's favor.
     */
    private void armScalpBreakevenIfConfigured(String symbol, double entryPrice,
                                               double stopPrice, boolean isLong,
                                               double tickSize) {
        if (bracketManager == null) return;
        if (!com.topstep.trading.strategy.stdvote.ScalpConfig.breakevenAtHalfR()) return;
        double risk = Math.abs(entryPrice - stopPrice);
        if (risk <= 0) return;
        double halfR = risk * com.topstep.trading.strategy.stdvote.ScalpConfig.BREAKEVEN_TRIGGER_R;
        double trigger = isLong ? (entryPrice + halfR) : (entryPrice - halfR);
        bracketManager.armPriceBreakevenTrigger(symbol, roundToTick(trigger, tickSize));
    }

    /**
     * Calculate PnL for a closed position.
     */
    static double calculatePnl(String symbol, double entryPrice, double exitPrice, int quantity, OrderSide entrySide) {
        double tickValue = getTickValue(symbol);
        double priceDiff = (entrySide == OrderSide.BUY)
            ? (exitPrice - entryPrice)
            : (entryPrice - exitPrice);
        // AGENT-05 (V5 RC-17): points / tickSize * tickValue (was points * tickValue).
        return priceDiff / getTickSize(symbol) * quantity * tickValue;
    }

    /**
     * Get tick value for a symbol.
     */
    static double getTickValue(String symbol) {
        switch (symbol.toUpperCase()) {
            case "ES": return 12.50;
            case "MES": return 1.25;
            case "NQ": return 5.00;
            case "MNQ": return 0.50;
            case "GC": case "NG": return 10.00;
            case "MGC": return 1.00;
            case "SI": return 25.00;
            default: return 12.50;
        }
    }

    /**
     * Get the tick size (minimum price increment) for a symbol. (Other in on line 786)
     */
    static double getTickSize(String symbol) {
        switch (symbol.toUpperCase()) {
            case "ES":
            case "MES":
                return 0.25;
            case "NQ":
            case "MNQ":
                return 0.25;
            case "GC":
            case "MGC":
                return 0.10;
            case "NG":
                return 0.001;
            case "SI":
                return 0.005;
            default:
                return 0.25;
        }
    }

    /**
     * Round a price to the nearest valid tick increment to satisfy exchange requirements.
     */
    private double roundToTick(double price, double tickSize) {
        double ticks = Math.round(price / tickSize);
        double rounded = ticks * tickSize;

        int decimals = getDecimalPlaces(tickSize);
        double multiplier = Math.pow(10, decimals);
        return Math.round(rounded * multiplier) / multiplier;
    }

    /**
     * Determine decimal places for rounding based on tick size (e.g., 0.00005 -> 5 decimals).
     */
    private int getDecimalPlaces(double tickSize) {
        String tickStr = String.valueOf(tickSize);
        int index = tickStr.indexOf('.') >= 0 ? tickStr.length() - tickStr.indexOf('.') - 1 : 0;
        while (index > 0 && tickStr.endsWith("0")) {
            tickStr = tickStr.substring(0, tickStr.length() - 1);
            index--;
        }
        return Math.max(index, 0);
    }

    /**
     * Notify risk manager and lifecycle when a position is closed.
     * Should be called when a trade completes (stop hit or target hit).
     */
    public void notifyPositionClosed(String symbol, double pnl) {
        if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
            multiEngine.notifyPositionClosed(symbol, pnl);
        }

        // === Lifecycle (AGENT-05.10: shared with the tape harness) ===
        livePath.onPositionClosed(pnl);
        if (fleetAccount != null) syncFleetLedger();   // V8
    }

    /**
     * Check if it's time to flatten all positions.
     * Uses Central Time (CT) since Topstep is Chicago-based.
     */
    void checkFlattenByTime() {
        if (!running.get() || flatteningPositions.get()) {
            return;
        }

        if ((momentum != null || tss != null) && killSwitchActive.get() && !accountState.getPositions().isEmpty()) {
            flattenAllPositions("Kill switch, repeated: the first close failed");
            return;
        }

        ZonedDateTime ct = clock.instant().atZone(CT_ZONE);
        LocalTime now = ct.toLocalTime();
        DayOfWeek day = ct.getDayOfWeek();

        // Only check on trading days
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return;
        }

        // Get flatten-by time from risk limits (in CT). AGENT-05 (V5, SACRED
        // 14:45–17:00 CT block): the EARLIER of RiskLimits.flattenByTime and
        // the 14:45 CT safety net, through 17:00 CT (Globex reopen).
        LocalTime flattenByTime = riskLimits.getFlattenByTime();
        if (com.topstep.trading.risk.RiskConfig.FLATTEN_SAFETY_NET_CT.isBefore(flattenByTime)) {
            flattenByTime = com.topstep.trading.risk.RiskConfig.FLATTEN_SAFETY_NET_CT;
        }

        // Check if we need to flatten (between flattenByTime and 5 PM CT)
        if (!now.isBefore(flattenByTime) && now.isBefore(com.topstep.trading.risk.RiskConfig.NO_ENTRY_END_CT)) {
            if (!accountState.getPositions().isEmpty()) {
                System.out.println("\n⏰ FLATTEN-BY-TIME TRIGGERED!");
                System.out.println("  Time: " + now + " CT");
                System.out.println("  Flatten Limit: " + flattenByTime + " CT");
                System.out.println("  Flattening all positions...");
                flattenAllPositions("Flatten-by-time");
            }
        }
    }

    /**
     * Monitor risk limits and take action if breached.
     */
    private void monitorRisk() {
        if (!running.get()) {
            return;
        }
        try {
            if (ladders() != null) ladders().poll();
        } catch (RuntimeException e) {
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.ladderPoll", e);
        }

        // Check daily loss limit
        double dailyPnl = accountState.getNetDailyPnl();
        if (combined != null) {
            // The candles do this once a minute; here for a loss booked in between. It ends the day, not the engine.
            if (dailyPnl <= -riskLimits.getDailyLossLimit()) enforceCombinedLimits(null);
        } else if (dailyPnl <= -riskLimits.getDailyLossLimit()) {
            System.out.println("\n❌ DAILY LOSS LIMIT BREACHED!");
            System.out.println("  Daily PnL: $" + String.format("%.2f", dailyPnl));
            System.out.println("  Limit: $" + String.format("%.2f", riskLimits.getDailyLossLimit()));
            activateKillSwitch("Daily loss limit breached");
            return;
        }

        // Check max loss limit
        double drawdown = accountState.getHighestEndOfDayBalance() - accountState.getEquity();
        if (drawdown >= riskLimits.getMaxLossLimit()) {
            System.out.println("\n❌ MAX LOSS LIMIT BREACHED!");
            System.out.println("  Drawdown: $" + String.format("%.2f", drawdown));
            System.out.println("  Limit: $" + String.format("%.2f", riskLimits.getMaxLossLimit()));
            activateKillSwitch("Max loss limit breached");
            return;
        }

        // Warning at 80% of daily limit
        if (dailyPnl <= -riskLimits.getDailyLossLimit() * 0.8 && dailyPnl > -riskLimits.getDailyLossLimit()) {
            System.out.println("\n⚠️  WARNING: Approaching daily loss limit (80%)");
            System.out.println("  Daily PnL: $" + String.format("%.2f", dailyPnl));
        }

        // Check for profit target
        if (combined == null && riskEngine.hasMetProfitTarget(accountState, riskLimits)) {
            System.out.println("\n🎉 PROFIT TARGET REACHED!");
            System.out.println("  Total PnL: $" + String.format("%.2f", accountState.getRealizedPnL()));
            // Don't stop - just notify. User can decide to stop.
        }
    }

    /**
     * Sync account balance with Topstep.
     *
     * This method periodically fetches the actual account balance from Topstep
     * to ensure our local state stays aligned. This catches:
     * - Manual trades made outside the bot
     * - Commission fees
     * - Any discrepancies from order execution
     *
     * If a significant discrepancy is found (> $50), it logs a warning.
     *
     * EXPRESS ACCOUNTS: Balance represents P&L starting from $0 (not $50K).
     * Valid range: -$2500 (below MLL buffer) to any positive amount.
     *
     * REGULAR ACCOUNTS: Balance should be >= $1000.
     */
    void syncAccountBalance() {
        if (!running.get() || killSwitchActive.get()) {
            return;
        }

        try {
            // Fetch live balance from Topstep
            double liveBalance = connector.getAccountBalance();
            double localBalance = accountState.getCurrentBalance();

            // Validate balance based on account type
            if (isExpressAccount) {
                // EXPRESS accounts: balance is P&L from $0, can be negative down to MLL
                // Valid range: >= -$2500 (buffer below $2000 MLL for $50K account)
                if (liveBalance < -2500) {
                    System.err.println("[BALANCE SYNC] EXPRESS: Rejected invalid balance from API: $" +
                        String.format("%.2f", liveBalance) + " (below MLL threshold)");
                    return;
                }
                System.out.println("[BALANCE SYNC] EXPRESS account P&L: $" + String.format("%.2f", liveBalance));
            } else {
                // Regular accounts: balance should be >= $1000
                if (liveBalance < 1000) {
                    System.err.println("[BALANCE SYNC] Rejected invalid balance from API: $" +
                        String.format("%.2f", liveBalance) + " (keeping local: $" +
                        String.format("%.2f", localBalance) + ")");
                    return;
                }
            }

            double discrepancy = Math.abs(liveBalance - localBalance);

            // Log sync result
            if (discrepancy > 50.0) {
                // Significant discrepancy detected
                System.out.println("\n⚠️  BALANCE DISCREPANCY DETECTED");
                System.out.println("  Topstep Balance: $" + String.format("%.2f", liveBalance));
                System.out.println("  Local Balance:   $" + String.format("%.2f", localBalance));
                System.out.println("  Discrepancy:     $" + String.format("%.2f", discrepancy));

                // Update local state to match Topstep (source of truth)
                accountState.setCurrentBalance(liveBalance);
                System.out.println("  ✓ Local balance updated to match Topstep");
            } else if (discrepancy > 10.0) {
                // Minor discrepancy - just sync silently
                accountState.setCurrentBalance(liveBalance);
            }
            // If discrepancy <= $10, no action needed (likely just unrealized PnL timing)

        } catch (Exception e) {
            // Don't crash on sync failure - log at ERROR, count, continue
            com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.balanceSync", e);
            System.err.println("[BALANCE SYNC] Failed to sync balance: " + e.getMessage());
        }
    }

    /**
     * Check for stale (expired) pending orders and cancel them.
     *
     * HYBRID APPROACH:
     * Cancel unfilled limit orders if EITHER condition is true:
     * 1. Order is older than ORDER_TIMEOUT_MINUTES (90 minutes by default)
     * 2. Current killzone phase is CLOSING (end of optimal trading window)
     *
     * This ensures signals remain fresh and aligned with ICT methodology.
     * Stale limit orders tie up capital and may fill at prices no longer valid.
     */
    private void checkStaleOrders() {
        if (!running.get() || flatteningPositions.get()) {
            return;
        }

        Instant now = clock.instant();
        Duration timeoutDuration = Duration.ofMinutes(ORDER_TIMEOUT_MINUTES);

        // Check current killzone phase
        KillzonePhase currentPhase = killzoneClock.getKillzonePhase(now);
        // Killzones are a V7 rule; a momentum (or V8 TSS) entry ends after a few candles anyway.
        boolean killzoneRule = (momentum == null && tss == null) || v7HasTheTrade();
        boolean isKillzoneClosing = killzoneRule && (currentPhase == KillzonePhase.CLOSING);
        boolean isOutsideKillzone = killzoneRule && !killzoneClock.isInKillzone(now);

        // Get all active orders across all symbols
        Map<String, Order> activeOrders = executionEngine.getActiveOrders();
        if (activeOrders.isEmpty()) {
            return;
        }

        String blocked = entryPlanner.advisors().entryBlock(now);   // V7 news pause; ladders are asked more often, in poll()

        // Collect orders to cancel (avoid concurrent modification)
        List<Order> ordersToCancel = new ArrayList<>();
        List<String> cancelReasons = new ArrayList<>();

        for (Order order : activeOrders.values()) {
            if (!order.isActive()) {
                continue;
            }

            Instant orderCreatedAt = order.getCreatedAt();
            Duration orderAge = Duration.between(orderCreatedAt, now);

            String cancelReason = null;

            // Check timeout (90 minutes)
            if (orderAge.compareTo(timeoutDuration) > 0) {
                cancelReason = "TIMEOUT: Order age " + orderAge.toMinutes() + " min > " + ORDER_TIMEOUT_MINUTES + " min limit";
            }
            else if (blocked != null) {
                cancelReason = blocked;
            }
            // Check killzone closing
            else if (isKillzoneClosing) {
                cancelReason = "KILLZONE CLOSING: Cancelling to avoid late fills outside optimal window";
            }
            // Check if we're now outside killzone entirely
            else if (isOutsideKillzone && orderAge.toMinutes() >= 30) {
                // Only cancel if order is at least 30 min old and we're outside killzone
                cancelReason = "OUTSIDE KILLZONE: Order placed during killzone but killzone has ended";
            }

            if (cancelReason != null) {
                ordersToCancel.add(order);
                cancelReasons.add(cancelReason);
            }
        }

        // Cancel stale orders
        for (int i = 0; i < ordersToCancel.size(); i++) {
            Order order = ordersToCancel.get(i);
            String reason = cancelReasons.get(i);
            if (ladders() != null && ladders().isActive(order.getSymbol())) {
                ladders().cancel(order.getSymbol(), reason, true);
                continue;
            }

            try {
                String orderId = order.getOrderId();
                String symbol = order.getSymbol();

                System.out.println("\n⏱ STALE ORDER CANCELLED: " + symbol);
                System.out.println("  Order: " + order.getSide() + " @ " + String.format("%.5f", order.getLimitPrice()));
                System.out.println("  Reason: " + reason);
                System.out.println("  Age: " + Duration.between(order.getCreatedAt(), now).toMinutes() + " minutes");

                if (orderId != null && !orderId.isEmpty()) {
                    connector.cancelOrder(orderId);
                    // Check if it was a server-assigned ID (numeric) or client-generated
                    try {
                        Long.parseLong(orderId);
                        System.out.println("  ✓ Cancelled on exchange: " + orderId);
                    } catch (NumberFormatException e) {
                        // not an error: a non-numeric id means a local-only order (logged)
                        System.out.println("  ⚠ Removed from local tracking (no server ID): " + orderId);
                    }
                } else {
                    System.out.println("  ⚠ Order had no ID - removed from local tracking only");
                }

                // Remove from execution engine
                executionEngine.removeOrderById(symbol, orderId);

            } catch (Exception e) {
                com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.cancelStaleOrder", e);
                System.err.println("  ❌ Failed to cancel stale order: " + e.getMessage());
            }
        }
    }

    /**
     * Activate kill switch - emergency stop all trading.
     */
    public void activateKillSwitch(String reason) {
        if (killSwitchActive.get()) {
            return;
        }

        System.out.println("\n" + "!".repeat(60));
        System.out.println("! KILL SWITCH ACTIVATED !");
        System.out.println("! Reason: " + reason);
        System.out.println("!".repeat(60));

        killSwitchActive.set(true);
        follower.onKillSwitch(reason);
        cancelPendingOrders();   // a resting entry must not fill after the kill switch
        flattenAllPositions("Kill switch: " + reason);

        System.out.println("\n⛔ All new orders blocked until manual reset");
    }

    /**
     * Flatten all open positions.
     * IMPORTANT: Also cancels any active bracket orders (SL/TP) to avoid
     * duplicate exits or orphaned orders.
     */
    public void flattenAllPositions(String reason) {
        follower.onFlattenAll(reason);
        var lm = ladders();
        if (lm == null) {
            flattenOpenPositions(reason);
            return;
        }
        // An entry fill is booked either completely before or completely after the flatten.
        synchronized (lm.lock()) {
            lm.beforeFlatten("flatten: " + reason);
            flattenOpenPositions(reason);
            follower.onFlattenAll(reason);   // again: a fill may have been reported while this waited for the lock
        }
    }

    private void flattenOpenPositions(String reason) {
        if (flatteningPositions.getAndSet(true)) {
            return; // Already flattening
        }

        try {
            System.out.println("\n📤 Flattening all positions: " + reason);

            // Collect symbols to flatten (avoid concurrent modification)
            java.util.List<String> symbolsToFlatten = new java.util.ArrayList<>();

            for (Position position : accountState.getPositions().values()) {
                if (position.getQuantity() != 0) {
                    String symbol = position.getSymbol();
                    if (momentum != null || tss != null) {   // V8: TSS closes the same way, the stop stays until the close is accepted
                        if (closeKeepingTheStop(position, reason)) symbolsToFlatten.add(symbol);
                        continue;
                    }

                    // CRITICAL: Cancel any active brackets first to avoid orphaned orders
                    if (bracketManager != null && bracketManager.hasBracket(symbol)) {
                        bracketManager.cancelBracket(symbol, "Position flattened: " + reason);
                    }

                    try {
                        submitClose(position, reason);

                        // Track symbol for removal after orders submitted
                        symbolsToFlatten.add(symbol);

                    } catch (Exception e) {
                        com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.flattenClose", e);
                        System.err.println("  ❌ Failed to close " + symbol + ": " + e.getMessage());
                    }
                }
            }

            // CRITICAL: Clear flattened positions from account state
            // Market orders are fire-and-forget on the exchange - they will fill
            // We can't wait for fill detection during shutdown, so clear now
            for (String symbol : symbolsToFlatten) {
                accountState.closePosition(symbol);
                System.out.println("  ✓ Removed " + symbol + " from account state");
            }

        } finally {
            flatteningPositions.set(false);
        }
    }

    /** Closing orders the broker accepted whose fill has not been reported yet. */
    private final java.util.concurrent.atomic.AtomicInteger unbookedCloses = new java.util.concurrent.atomic.AtomicInteger();
    private static final long BOOK_ON_STOP_MS = 6_000;

    /** Before the connection goes: the result of the last close belongs into the saved day. Fills are polled every 2 s. */
    private void saveDayOnStop() {
        if (momentum == null && tss == null) return;
        try {
            for (long end = System.nanoTime() + BOOK_ON_STOP_MS * 1_000_000; unbookedCloses.get() > 0 && System.nanoTime() < end; ) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (tss != null) {   // V8
            tss.onStop();
            return;
        }
        momentum.saveDay();
        if (combinedResumed) combined.exposed(openTrade() != null || unbookedCloses.get() > 0);
    }

    /** One market order for the whole position; its fill is booked when the broker reports it. */
    private void submitClose(Position position, String reason) throws Exception {
        String symbol = position.getSymbol();
        // Create market order to close position
        OrderSide closeSide = position.getQuantity() > 0 ? OrderSide.SELL : OrderSide.BUY;
        // Captured now: the position leaves the account state before the fill callback.
        int closedQty = Math.abs(position.getQuantity());
        Position closed = new Position(symbol, position.getQuantity(), position.getAvgEntryPrice());
        Instant openedAt = position.getOpenedAt();
        Order closeOrder = new Order(symbol, closeSide, OrderType.MARKET, closedQty, 0.0 /* no price */);
        unbookedCloses.incrementAndGet();
        String orderId;
        try {
            orderId = connector.submitOrder(closeOrder, (id, status, price, qty) -> {
                if (status == OrderStatus.FILLED && price != null) {
                    System.out.println("  ✓ Closed " + symbol + " at $" + price);
                    bookFlatten(closed, openedAt, price, reason);
                    unbookedCloses.decrementAndGet();
                }
            });
        } catch (Exception e) {
            unbookedCloses.decrementAndGet();
            throw e;
        }
        System.out.println("  Closing " + symbol + " x " + position.getQuantity() + " (Order: " + orderId + ")");
    }

    /**
     * Book P&L and journal the trade: flatten fills bypass both ExecutionEngine and the bracket manager,
     * so nothing else records them.
     */
    private void bookFlatten(Position closed, Instant openedAt, double price, String reason) {
        int quantity = Math.abs(closed.getQuantity());
        double pnl = calculatePnl(closed.getSymbol(), closed.getAvgEntryPrice(), price, quantity, closed.getSide());
        accountState.recordRealizedPnL(pnl);
        accountState.recordTradeCompleted(pnl);
        executionEngine.recordExternalTrade(com.topstep.trading.domain.Trade.builder()
                .symbol(closed.getSymbol())
                .side(closed.getSide())
                .quantity(quantity)
                .entryPrice(closed.getAvgEntryPrice())
                .exitPrice(price)
                .entryTime(openedAt)
                .exitTime(Instant.now())
                .realizedPnL(pnl)
                .notes("Flattened: " + reason)
                .build());
    }

    /**
     * Cancel all pending orders.
     */
    private void cancelPendingOrders() {
        if (ladders() != null) ladders().shutdown();
        Map<String, Order> activeOrders = executionEngine.getActiveOrders();

        if (activeOrders.isEmpty()) {
            System.out.println("  No pending orders to cancel");
            return;
        }

        System.out.println("  Found " + activeOrders.size() + " pending order(s) to cancel");

        for (Order order : activeOrders.values()) {
            try {
                String orderId = order.getOrderId();
                if (orderId != null && !orderId.isEmpty()) {
                    connector.cancelOrder(orderId);
                    executionEngine.removeOrder(order.getSymbol());
                    System.out.println("  ✓ Cancelled order: " + orderId + " (" + order.getSymbol() + ")");
                }
            } catch (Exception e) {
                com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.flattenCancel", e);
                System.err.println("  ❌ Failed to cancel order " + order.getOrderId() + ": " + e.getMessage());
            }
        }
    }

    /**
     * Pause the LIVE engine.
     */
    public void pause() {
        if (!running.get()) {
            System.out.println("LIVE engine not running");
            return;
        }

        paused.set(true);
        if (ladders() != null) ladders().cancelAll("engine paused");
        System.out.println("\n⏸ LIVE engine PAUSED");
        System.out.println("  No new signals will be processed");
        System.out.println("  Existing positions and orders remain active");
    }

    /**
     * Resume the LIVE engine.
     */
    public void resume() {
        if (!running.get()) {
            System.out.println("LIVE engine not running");
            return;
        }

        if (killSwitchActive.get()) {
            System.out.println("Cannot resume - kill switch is active");
            System.out.println("  Call resetKillSwitch() to clear");
            return;
        }

        paused.set(false);
        System.out.println("\n▶ LIVE engine RESUMED");
    }

    /**
     * Reset the kill switch (requires confirmation).
     */
    public void resetKillSwitch() {
        if (!killSwitchActive.get()) {
            System.out.println("Kill switch is not active");
            return;
        }

        System.out.println("\n⚠️  Resetting kill switch...");
        System.out.println("  Please review the cause before continuing trading.");

        killSwitchActive.set(false);
        follower.onKillSwitchReset();
        System.out.println("  Kill switch reset. Trading can resume.");
    }

    /**
     * Stop the LIVE engine.
     */
    public void stop() {
        if (!running.get()) {
            System.out.println("LIVE engine not running");
            return;
        }

        System.out.println("\n" + "=".repeat(60));
        System.out.println("STOPPING LIVE MODE");
        System.out.println("=".repeat(60));

        running.set(false);

        // Cancel pending orders
        System.out.println("Cancelling pending orders...");
        cancelPendingOrders();
        saveDayOnStop();

        // Cancel any working brackets and clear tracked positions instead of
        // submitting new market orders during shutdown.
        if (!accountState.getPositions().isEmpty()) {
            System.out.println("⚠️  Positions still open - cancelling protection and clearing state (no flatten orders)");
            if (momentum != null || tss != null) {
                System.err.println("❌ A position could not be closed. Its stop stays at the broker: close it in TopstepX.");
            } else if (bracketManager != null) {
                bracketManager.cancelAllBrackets("Engine shutdown");
            }
            accountState.clearAllPositions();
        }

        // Shutdown scheduler
        scheduler.shutdown();
        try {
            scheduler.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Stop EventBus
        eventBus.stop();

        // Finalize any in-progress HTF candles before shutdown
        if (stdvOteMultiEngine != null) {
            stdvOteMultiEngine.stop();
        } else if (MULTI_INSTRUMENT_MODE && multiEngine != null) {
            multiEngine.onSessionEnd();
            multiEngine.stop();
        } else if (strategy != null) {
            strategy.onSessionEnd();
            strategy.shutdown();
        }

        // Disconnect from market
        stopOrderFlow();
        connector.disconnect();

        // Print and persist the session journal
        List<Trade> sessionTrades = executionEngine.getCompletedTrades();
        if (tss != null && !tss.shadowTrades().isEmpty()) {   // V8: shadow trades go to the journal too, marked SHADOW
            sessionTrades = new ArrayList<>(sessionTrades);
            sessionTrades.addAll(tss.shadowTrades());
        }
        journalService.onSessionEnd(sessionTrades);

        // V7: last, because it waits up to 20 s for its own exits.
        follower.shutdown();

        // Print final stats
        printFinalStats();

        // Release shutdown latch
        shutdownLatch.countDown();

        System.out.println("\n✓ LIVE engine stopped");
    }

    /**
     * Emergency shutdown - immediate stop with position flattening.
     */
    public void emergencyShutdown(String reason) {
        System.out.println("\n" + "!".repeat(60));
        System.out.println("! EMERGENCY SHUTDOWN: " + reason);
        System.out.println("!".repeat(60));

        activateKillSwitch(reason);
        stop();
    }

    /**
     * Print current account status.
     */
    private void printAccountStatus() {
        System.out.println("  Account Status:");
        System.out.println("    Balance: $" + String.format("%.2f", accountState.getCurrentBalance()));
        System.out.println("    Equity: $" + String.format("%.2f", accountState.getEquity()));
        System.out.println("    Daily PnL: $" + String.format("%.2f", accountState.getNetDailyPnl()));
        System.out.println("    Open Positions: " + accountState.getPositions().size());
    }

    /**
     * Print final statistics.
     */
    private void printFinalStats() {
        System.out.println("\nFinal Statistics:");
        System.out.println("  Starting Balance: $" + String.format("%.2f", accountState.getStartingBalance()));
        System.out.println("  Ending Balance: $" + String.format("%.2f", accountState.getCurrentBalance()));
        System.out.println("  Ending Equity: $" + String.format("%.2f", accountState.getEquity()));
        System.out.println("  Total Realized PnL: $" + String.format("%.2f", accountState.getRealizedPnL()));
        System.out.println("  Total Unrealized PnL: $" + String.format("%.2f", accountState.getUnrealizedPnL()));
        System.out.println("  Completed Trades: " + executionEngine.getCompletedTrades().size());
        System.out.println("  Open Positions: " + accountState.getPositions().size());
    }

    // === Convex Payoff Optimization getters ===
    /** Entry order ids cancelled because their setup ended (their CANCELED callback must not release a latch). */
    private final java.util.Set<String> setupCancelledOrderIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * AGENT-05.3 — cancel every still-unfilled entry order for the symbol
     * whose setup ended (invalidated / expired / re-armed). Publishes a
     * GateDecisionEvent "ORDER: cancelled — setup &lt;reason&gt;" per order. The
     * strategy already released its latch, so the broker's CANCELED callback
     * for these ids does NOT publish a synthetic PositionClosedEvent.
     */
    void handleSetupCancelled(com.topstep.trading.event.SetupCancelledEvent evt) {
        if (ladders() != null && ladders().isActive(evt.getSymbol())) {
            ladders().cancel(evt.getSymbol(), "setup " + evt.getReason(), false);   // the strategy released itself
            return;
        }
        for (Order order : executionEngine.getActiveOrdersList(evt.getSymbol())) {
            if (order.getFilledQuantity() > 0) continue; // partially filled: a position exists
            String orderId = order.getOrderId();
            String why = "ORDER: cancelled — setup " + evt.getReason();
            try {
                if (orderId != null && !orderId.isEmpty()) {
                    setupCancelledOrderIds.add(orderId);
                    connector.cancelOrder(orderId);
                }
                executionEngine.removeOrderById(evt.getSymbol(), orderId);
                System.out.println("[LIVE] " + why + " (" + evt.getSymbol() + " " + order.getSide()
                        + " " + order.getQuantity() + " @ " + order.getLimitPrice() + ", id " + orderId + ")");
                com.topstep.trading.event.EngineTelemetry.publish(eventBus, new com.topstep.trading.event.GateDecisionEvent(
                        evt.getSymbol(), evt.getCandleTime(),
                        com.topstep.trading.event.EngineTelemetry.sessionOf(evt.getCandleTime()),
                        "ORDER_RESTING", "ORDER", why, order.getQuantity(),
                        order.getLimitPrice() == null ? Double.NaN : order.getLimitPrice()));
            } catch (Exception e) {
                setupCancelledOrderIds.remove(orderId);
                com.topstep.trading.event.EngineTelemetry.error("LiveEngineRunner.cancelOnSetupEnd", e);
                System.err.println("  ❌ Failed to cancel entry for ended setup: " + e.getMessage()
                        + " (order TTL remains the backstop)");
            }
        }
    }

    private void publishGate(StrategySignalEvent signal, String gate, String reason, double a, double b) {
        Instant t = signal.getCandleTime() != null ? signal.getCandleTime() : signal.getTimestamp();
        com.topstep.trading.event.EngineTelemetry.publish(eventBus, new com.topstep.trading.event.GateDecisionEvent(
                signal.getSymbol(), t, com.topstep.trading.event.EngineTelemetry.sessionOf(t),
                "SIGNAL", gate, reason, a, b));
    }

    /**
     * AGENT-05: release the strategy latch when the denying gate already
     * published its own GateDecisionEvent (with numbers) — no duplicate row.
     */
    private void releaseLatch(StrategySignalEvent signal, String why) {
        if (combined != null && signal.getStrategy() == LiveStrategy.MOMENTUM) return;   // the latch is V7's
        System.out.println("[SignalRelease] " + signal.getSymbol() + ": " + why
                + " — releasing strategy latch (no order/position created)");
        eventBus.publish(new com.topstep.trading.event.PositionClosedEvent(
                signal.getSymbol(), 0.0, false, Instant.now()));
    }

    /**
     * AGENT-05 (V5 RC-17): a filled entry that cannot get a bracket is NEVER
     * left unprotected — close it by MARKET, book the P&amp;L, publish the
     * close + a GateDecisionEvent "BRACKET", log at ERROR.
     */
    private void emergencyFlattenUnprotected(StrategySignalEvent signal, int quantity, double fillPrice, String why) {
        orderPathErrors.incrementAndGet();
        String symbol = signal.getSymbol();
        System.err.println("[LIVE] ERROR " + symbol + " position UNPROTECTED (" + why + ") — flattening " + quantity + " by MARKET");
        publishGate(signal, "BRACKET", "BRACKET: position unprotected (" + why + ") — flattened by market",
                quantity, fillPrice);
        if (quantity <= 0) return;
        final OrderSide entrySide = signal.getSide();
        OrderSide closeSide = entrySide == OrderSide.BUY ? OrderSide.SELL : OrderSide.BUY;
        try {
            Order close = new Order(symbol, closeSide, OrderType.MARKET, quantity, 0.0);
            connector.submitOrder(close, (id, status, price, qty) -> {
                if (status == OrderStatus.FILLED && price != null) {
                    double pnl = calculatePnl(symbol, fillPrice, price, quantity, entrySide);
                    accountState.recordRealizedPnL(pnl);
                    accountState.recordTradeCompleted(pnl);
                    accountState.closePosition(symbol);
                    eventBus.publish(new com.topstep.trading.event.PositionClosedEvent(
                            symbol, pnl, pnl > 0, Instant.now()));
                }
            });
        } catch (Exception e) {
            System.err.println("[LIVE] CRITICAL emergency flatten FAILED for " + symbol + ": " + e.getMessage()
                    + " — MANUAL INTERVENTION REQUIRED");
            activateKillSwitch("unprotected position could not be flattened: " + symbol);
        }
    }

    /** Signals dropped by the warmup guard (AGENT-01: expose on /api/status). */
    public long getWarmupDroppedSignals() { return warmupDrops.get(); }

    /** Errors caught on the signal -> order path. */
    public long getOrderPathErrorCount() { return orderPathErrors.get(); }

    /** True once every required feed is live (or the warmup timeout fired). */
    public boolean isWarmupComplete() {
        WarmupGuard.Tracker w = warmup;
        return w != null && w.poll();
    }

    public AccountLifecycle getLifecycle() { return lifecycle; }
    public PhaseAwareRiskCalculator getRiskCalculator() { return riskCalculator; }
    public RiskProfile getRiskProfile() { return riskProfile; }
    /** AGENT-05.10: the LIVE risk section (STATIC / PHASE_AWARE). */
    public com.topstep.trading.risk.LiveRiskPath getLiveRiskPath() { return livePath; }

    /**
     * AGENT-05.10: the LIVE runner's risk-path wiring. The tape harness calls
     * the same factory, so the two decide with the same calculator, profile,
     * lifecycle and flags.
     */
    public static com.topstep.trading.risk.LiveRiskPath newLiveRiskPath() {
        return com.topstep.trading.risk.LiveRiskPath.topstep50kLive(System.out::println);
    }
    /** The runner's in-memory chart (30m candles + OTE overlay per symbol). */
    public com.topstep.trading.chart.ChartEngine getChartEngine() { return chartEngine; }

    // Getters for facade access
    public AccountState getAccountState() { return accountState; }
    public ExecutionEngine getExecutionEngine() { return executionEngine; }
    public RiskLimits getRiskLimits() { return riskLimits; }
    /** Swap in updated limits (tighten-only validation lives in EngineFacade.updateRiskSettings). */
    public void setRiskLimits(RiskLimits limits) {
        this.riskLimits = limits;
        if (combined != null) combined.tightenDailyLoss(limits.getMaxDailyLoss());
    }
    public boolean isRunning() { return running.get(); }
    /** start() is still connecting / loading history. */
    public boolean isStarting() { return starting.get(); }
    /** Why start() failed, or null. */
    public String getStartFailure() { return startFailure; }

    /** Wait until the broker accepted login + account, start failed, or the time is up. */
    void awaitConnectedOrFailed(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        try {
            while (startFailure == null && !connector.isConnected() && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    public boolean isPaused() { return paused.get(); }
    public boolean isKillSwitchActive() { return killSwitchActive.get(); }
    public MultiInstrumentEngine getMultiEngine() { return multiEngine; }
    public boolean isMultiInstrumentMode() { return MULTI_INSTRUMENT_MODE && multiEngine != null; }

    /**
     * Get current multi-instrument status.
     */
    public String getMultiInstrumentStatus() {
        if (!isMultiInstrumentMode()) {
            return "Single-instrument mode (NQ/ES only)";
        }
        return multiEngine.getDetailedStatus();
    }

    /**
     * Print current session and active instruments.
     */
    public void printSessionStatus() {
        if (isMultiInstrumentMode()) {
            System.out.println(multiEngine.getDetailedStatus());
        } else {
            System.out.println("Single-instrument mode: Trading " + DEFAULT_SYMBOL + " with " + SMT_SYMBOL + " for SMT");
        }
    }

    /**
     * Force switch to specific instruments (manual override).
     */
    public void forceInstruments(String... symbols) {
        if (!isMultiInstrumentMode()) {
            System.out.println("Cannot force instruments in single-instrument mode");
            return;
        }
        multiEngine.forceActivateInstruments(symbols);
    }

    /**
     * Parse confluence factors from the signal reason string.
     * The reason string contains confluence details separated by common delimiters.
     */
    private List<String> parseConfluenceFromReason(String reason) {
        if (reason == null || reason.isBlank()) return List.of("Unknown");
        return Arrays.stream(reason.split("[|,;]+"))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toList());
    }

    /**
     * Main entry point for LIVE mode.
     */
    public static void run() {
        LiveEngineRunner runner = new LiveEngineRunner();

        // Add shutdown hook for emergency shutdown and journal save
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nReceived shutdown signal...");
            System.out.println("[Journal] Shutdown hook triggered - saving journal...");
            runner.journalService.onSessionEnd(runner.executionEngine.getCompletedTrades());
            runner.emergencyShutdown("System shutdown signal");
        }));

        // Start the engine
        runner.start();
        if (runner.getStartFailure() != null) {
            throw new IllegalStateException(runner.getStartFailure());
        }
    }
}
