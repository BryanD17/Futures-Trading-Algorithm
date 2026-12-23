package com.topstep.trading.backtest.v7;

import com.topstep.trading.LiveEngineRunner;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.SetupCancelledEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.event.SynchronousEventBus;
import com.topstep.trading.execution.ExecutionEngine;
import com.topstep.trading.orderflow.DatabentoTradesCsv;
import com.topstep.trading.orderflow.OrderFlowTrackers;
import com.topstep.trading.risk.LiveRiskPath;
import com.topstep.trading.risk.PropFirmRiskEngine;
import com.topstep.trading.strategy.DefaultStrategyContext;
import com.topstep.trading.strategy.TradingSessionCalendar;
import com.topstep.trading.strategy.session.SessionClassifier;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import com.topstep.trading.strategy.stdvote.SetupContext;
import com.topstep.trading.strategy.stdvote.StdvOteRunnerStrategy;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Drives the REAL strategy ({@link StdvOteRunnerStrategy} + effective config + LIVE risk path) over the
 * bars, the way GoldenSignalExport does, and records every approved setup.
 *
 * <p>The strategy needs feedback (is a position open?) to decide when it may look for the next setup.
 * It gets it from the same {@link ExecutionEngine} the golden export uses. That engine only paces the
 * strategy; no result is taken from it. So all entry variants and advisor scenarios are judged on ONE
 * identical list of setups.
 *
 * <p>The pacing account starts every trading day at full loss room. Otherwise three years of its P&L
 * would silently switch the strategy off after the first $2,000 drawdown. The account rules are applied
 * per variant in {@link AccountSim}.
 */
final class SignalReplay {

    static final List<String> ADVISORS = List.of("news", "trend", "orderflow", "gex", "model");

    /** {@code advisors} label such as "news=ACTIVE,gex=SHADOW" -> mode per advisor name. */
    record Scenario(String label, Map<String, String> modes) {
        static Scenario parse(String s) {
            Map<String, String> m = new TreeMap<>();
            for (String part : s.split(",")) {
                String[] kv = part.trim().split("=");
                if (kv.length != 2 || !ADVISORS.contains(kv[0].trim())
                        || !List.of("ACTIVE", "SHADOW").contains(kv[1].trim().toUpperCase(java.util.Locale.ROOT))) {
                    throw new IllegalArgumentException("--advisors wants name=ACTIVE|SHADOW with names " + ADVISORS + ", got '" + part + "'");
                }
                m.put(kv[0].trim(), kv[1].trim().toUpperCase(java.util.Locale.ROOT));
            }
            StringBuilder label = new StringBuilder();
            m.forEach((k, v) -> label.append(label.isEmpty() ? "" : "+").append(k).append('=').append(v));
            return new Scenario(label.toString(), m);
        }
    }

    record Result(List<Setup> setups, int denied, long barsFed, long nanos) {}

    private final BarSeries bars;
    private final BarSeries smt;
    private final int warmupDays;
    private final int ttlMinutes;
    private final AdvisorChain chain;
    private final List<Scenario> scenarios;
    private final DatabentoTradesCsv trades;
    private final List<Setup> setups = new ArrayList<>();
    private int denied;
    private long fed;

    SignalReplay(BarSeries bars, BarSeries smt, int warmupDays, int ttlMinutes, AdvisorChain chain, List<Scenario> scenarios) {
        this(bars, smt, warmupDays, ttlMinutes, chain, scenarios, null);
    }

    /** @param trades history of the traded symbol for the order-flow advisor, or null */
    SignalReplay(BarSeries bars, BarSeries smt, int warmupDays, int ttlMinutes, AdvisorChain chain, List<Scenario> scenarios,
                 DatabentoTradesCsv trades) {
        this.trades = trades;
        this.bars = bars;
        this.smt = smt;
        this.warmupDays = warmupDays;
        this.ttlMinutes = ttlMinutes;
        this.chain = chain;
        this.scenarios = scenarios;
    }

    Result run() {
        long t0 = System.nanoTime();
        int from = 0;
        while (from < bars.n) {
            int to = from;
            while (to < bars.n && bars.seg[to] == bars.seg[from]) to++;
            segment(from, to);
            from = to;
        }
        return new Result(setups, denied, fed, System.nanoTime() - t0);
    }

    /** One contract: bars [from, to) at real prices, after a warm-up on shifted earlier bars. */
    private void segment(int from, int to) {
        int seg = bars.seg[from];
        int warm = from == 0 ? 0 : bars.firstAtOrAfter(bars.ts[from] - warmupDays * 86400L);
        int si = smt.firstAtOrAfter(bars.ts[warm]);
        if (warm == 0) si = 0;
        int smtSeg = smt.seg[Math.min(smt.firstAtOrAfter(bars.ts[from]), smt.n - 1)];

        SynchronousEventBus bus = new SynchronousEventBus();
        AccountState account = new AccountState(50_000.0);
        RiskLimits limits = ScalpConfig.activeRiskLimits();
        PropFirmRiskEngine risk = new PropFirmRiskEngine();
        LiveRiskPath path = LiveEngineRunner.newLiveRiskPath();
        ExecutionEngine exec = new ExecutionEngine(account);
        exec.setEventBus(bus);
        exec.setFlattenSafetyNet(true);
        exec.setOrderTtlBars(ttlMinutes);
        Setup[] last = {null};
        boolean[] filled = {false};
        exec.setExecutionListener(new ExecutionEngine.ExecutionListener() {
            @Override public void onPositionOpened(String s, OrderSide side, double px, int q) { filled[0] = true; }
            @Override public void onPositionClosed(String s, double pnl, boolean win) { path.onPositionClosed(pnl); }
        });
        DefaultStrategyContext context = new DefaultStrategyContext(account);
        context.setRiskBudgetProvider(path.budgetProviderOrNull());
        ArrayDeque<StrategySignalEvent> signals = new ArrayDeque<>();
        bus.subscribe(StrategySignalEvent.class, signals::add);
        int[] at = {0};
        bus.subscribe(SetupCancelledEvent.class, e -> {
            if (last[0] != null && !filled[0] && last[0].cancelBar == Integer.MAX_VALUE) last[0].cancelBar = at[0];
        });
        StdvOteRunnerStrategy strategy = new StdvOteRunnerStrategy(bars.root, smt.root, bus);
        strategy.initialize();
        restateDailyCloses(warm, seg);
        int day = Integer.MIN_VALUE;
        for (int i = warm; i < to; i++) {
            at[0] = i;
            Candle c = bars.candle(i, bars.shift(bars.seg[i], seg));
            // Both feeds are open-stamped, so an SMT bar with the same stamp closed at the same moment.
            for (; si < smt.n && smt.ts[si] <= bars.ts[i]; si++) {
                Candle other = smt.candle(si, smt.shift(smt.seg[si], smtSeg));
                chain.onCandle(other);
                strategy.onCandle(other, context);
            }
            // Advisors see every completed bar before the decision on it, as the live runner feeds them.
            chain.onCandle(c);
            if (bars.day[i] != day) {
                day = bars.day[i];
                freshDay(account, LocalDate.ofEpochDay(day));
            }
            context.setCurrentTime(c.getTimestamp());
            path.onCandle(c.getTimestamp(), account);
            exec.onNewCandle(c);
            strategy.onCandle(c, context);
            fed++;
            StrategySignalEvent sig;
            while ((sig = signals.poll()) != null) {
                LiveRiskPath.Decision d = path.evaluate(sig, account, limits, risk);
                if (d.allowed()) {
                    Order o = d.riskDecision().getOrder();
                    exec.submitOrder(o, sig.getStopPrice(), sig.getTargetPrice());
                    filled[0] = false;
                    last[0] = null;
                    if (i >= from) {
                        last[0] = record(i, sig, strategy.getSetupContext());
                        setups.add(last[0]);
                    }
                } else {
                    if (i >= from) denied++;
                    bus.publish(new PositionClosedEvent(bars.root, 0.0, false, c.getTimestamp()));
                }
            }
        }
        strategy.shutdown();
    }

    /**
     * Advisors keep daily history (the trend advisor: closes of completed days) across rolls. Before a
     * contract's bars are fed, every earlier day's close is restated on that contract's price scale, as
     * the contract's own history would show it. Otherwise a roll gap would sit in the history as a move.
     * Only bars before {@code warm} are used, so nothing here is later than the first bar fed next.
     */
    private void restateDailyCloses(int warm, int seg) {
        int day = Integer.MIN_VALUE;
        for (int i = warm - 1; i >= 0; i--) {
            if (bars.day[i] == day || TradingSessionCalendar.inMaintenanceBreak(bars.time(i))) continue;
            day = bars.day[i];
            chain.onCandle(bars.candle(i, bars.shift(bars.seg[i], seg)));
        }
    }

    /** Realized P&L to 0 and balance = high-water mark: full daily and total loss room, nothing carried over. */
    private static void freshDay(AccountState a, LocalDate day) {
        a.recordRealizedPnL(-a.getRealizedPnL());
        a.startNewTradingDay(day);
        a.setCurrentBalance(a.getHighestEndOfDayBalance());
    }

    private Setup record(int i, StrategySignalEvent sig, SetupContext ctx) {
        SetupSnapshot snap = java.util.Objects.requireNonNull(sig.getSnapshot(), "signal without a snapshot");   // what live scores too
        if (trades != null) trades.advanceTo(snap.decisionTime(), OrderFlowTrackers.forSymbol(bars.root));
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("session", SessionClassifier.classify(bars.time(i)).name());
        tags.put("pd_array", ctx.pdArrayKind == null ? "" : ctx.pdArrayKind);
        tags.put("entry_model", ctx.oteEntryModel == null ? "" : ctx.oteEntryModel);
        tags.put("contract", bars.contracts.get(bars.seg[i]));
        Map<String, AdvisorChain.Result> advice = new LinkedHashMap<>();
        for (Scenario s : scenarios) advice.put(s.label(), advise(s, snap));
        return new Setup(i, snap, sig.getTier(), ctx.t2, tags, advice);
    }

    /** Runs at the decision bar, before any later bar is read. Modes are the real advisor.&lt;name&gt;.mode keys. */
    private AdvisorChain.Result advise(Scenario s, SetupSnapshot snap) {
        Map<String, String> before = new TreeMap<>();
        for (String a : ADVISORS) {
            String key = "advisor." + a + ".mode";
            String old = System.getProperty(key);
            if (old != null) before.put(key, old);
            System.setProperty(key, s.modes().getOrDefault(a, "OFF"));
        }
        try {
            return chain.evaluate(snap);
        } finally {
            for (String a : ADVISORS) System.clearProperty("advisor." + a + ".mode");
            before.forEach(System::setProperty);
        }
    }
}
