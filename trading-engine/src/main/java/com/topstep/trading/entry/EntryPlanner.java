package com.topstep.trading.entry;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.Advisors;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.BarAggregationManager.Timeframe;
import com.topstep.trading.strategy.HtfSeriesRegistry;
import com.topstep.trading.strategy.stdvote.SetupSnapshots;
import com.topstep.trading.strategy.stdvote.StdvOteSizer;

import java.util.List;

/**
 * V7: from a risk-approved order to what is actually sent, shared by LIVE and SIM. Runs the
 * advisors once, then splits the entry when the ladder is on. It can only shrink what the risk
 * engine approved. With every V7 key at its default the approved order is returned untouched.
 */
public final class EntryPlanner {

    /** {@code entry.ladder.*}, read and validated ONCE at boot: a bad value never surfaces mid-trade. */
    public record Settings(boolean ladder, int[] weights, int ttlMinutes, int maxContracts) {

        public Settings {
            if (weights == null || weights.length != 3) {
                throw new IllegalArgumentException("entry.ladder.weights needs exactly three numbers, e.g. 3,2,1");
            }
            int sum = 0;
            for (int w : weights) {
                if (w < 0) throw new IllegalArgumentException("entry.ladder.weights must not be negative");
                sum += w;
            }
            if (sum == 0) throw new IllegalArgumentException("entry.ladder.weights must not all be 0");
            if (ttlMinutes < 1) throw new IllegalArgumentException("entry.ladder.ttlMinutes must be >= 1");
            if (maxContracts < 1) throw new IllegalArgumentException("entry.ladder.maxContracts must be >= 1");
            weights = weights.clone();
        }

        public static Settings fromConfig() {
            EngineConfig c = EngineConfig.current();
            return new Settings(c.getBoolean("entry.ladder.enabled", false),
                    parseWeights(c.getString("entry.ladder.weights", "3,2,1")),
                    c.getInt("entry.ladder.ttlMinutes", 90),
                    c.getInt("entry.ladder.maxContracts", 6));
        }

        static int[] parseWeights(String csv) {
            String[] parts = csv.split(",", -1);
            int[] w = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                try {
                    w[i] = Integer.parseInt(parts[i].trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("entry.ladder.weights='" + csv + "' is not three whole numbers", e);
                }
            }
            return w;
        }
    }

    /**
     * @param skip  an ACTIVE advisor vetoed the setup
     * @param order the single order to send when {@code plan} is null (the approved instance when nothing changed)
     * @param plan  non-null: send these rungs with their shared stop and targets instead of {@code order}
     */
    public record Decision(boolean skip, Order order, LadderPlan plan, AdvisorChain.Result advice) {
        /** What the advisors said, for the log; empty when all are OFF. */
        public String advisorSummary() {
            if (advice.advices().isEmpty()) return "";
            StringBuilder sb = new StringBuilder("ADVISOR: ").append(skip ? "skip" : "x" + advice.sizeMultiplier());
            advice.advices().forEach(a -> sb.append(" | ").append(a.advisor()).append(": ").append(a.reason()));
            return sb.toString();
        }
    }

    private final Settings settings;
    private final AdvisorChain advisors;

    public EntryPlanner() {
        this(Settings.fromConfig(), Advisors.defaultChain());
    }

    public EntryPlanner(Settings settings, AdvisorChain advisors) {
        this.settings = settings;
        this.advisors = advisors;
    }

    public Settings settings() { return settings; }

    /** The runner's one advisor chain: it must see every completed bar, so feed it next to the chart. */
    public AdvisorChain advisors() { return advisors; }

    /** After the higher-timeframe seed: hand the completed days to the advisors. */
    public void seedDaily(Iterable<String> symbols) {
        for (String s : symbols) {
            HtfSeriesRegistry.get(s).ifPresent(m ->
                    m.getCandlesSnapshot(Timeframe.D1, 60).forEach(advisors::seedDaily));
        }
    }

    /** Stop and targets for an ordinary single-limit entry that fills in parts. */
    public static LadderPlan singleRung(StrategySignalEvent signal, Order order) {
        double tick = ContractSpecs.tickSize(order.getSymbol());
        List<EntryLadder.Rung> rung = List.of(new EntryLadder.Rung(order.getLimitPrice(), order.getQuantity()));
        double t1 = signal.getSnapshot() == null ? Double.NaN : signal.getSnapshot().target1();
        return shared(signal, rung, signal.getTargetPrice(), t1, tick);
    }

    private static LadderPlan shared(StrategySignalEvent s, List<EntryLadder.Rung> rungs, double finalTarget,
                                     double firstTarget, double tick) {
        double target = round(finalTarget, tick);
        double t1 = Double.isNaN(firstTarget) ? target : round(firstTarget, tick);
        boolean usable = beyondRungs(s.getSide(), rungs, t1, tick)
                && (s.getSide() == OrderSide.BUY ? t1 < target : t1 > target);
        return new LadderPlan(s.getSide(), round(s.getStopPrice(), tick), usable ? t1 : target, target, rungs);
    }

    /** @param perTradeBudget the per-trade $ the risk engine evaluated with, before the DLL / MLL room caps */
    public Decision plan(StrategySignalEvent signal, Order approved, double perTradeBudget,
                         AccountState account, RiskLimits limits) {
        SetupSnapshot snap = signal.getSnapshot();
        if (snap == null) return new Decision(false, approved, null, AdvisorChain.Result.UNCHANGED);
        AdvisorChain.Result advice = advisors.evaluate(snap);
        if (advice.skip()) return new Decision(true, approved, null, advice);

        int quantity = advice.quantity(approved.getQuantity());
        double tick = ContractSpecs.tickSize(approved.getSymbol());
        double line = approved.getLimitPrice();
        List<EntryLadder.Rung> rungs = List.of(new EntryLadder.Rung(line, quantity));
        if (settings.ladder()) {
            List<EntryLadder.Rung> split = EntryLadder.plan(signal.getSide(), line,
                    snap.zoneLow(), snap.zoneHigh(), snap.oteLow(), snap.oteHigh(), signal.getStopPrice(),
                    Math.min(settings.maxContracts(), quantity), settings.weights(), tick,
                    ContractSpecs.tickValue(approved.getSymbol()), budget(snap, perTradeBudget, account, limits));
            // Empty = the zone reaches past the stop: keep the approved entry at the line.
            rungs = split.isEmpty()
                    ? List.of(new EntryLadder.Rung(line, Math.min(settings.maxContracts(), quantity))) : split;
        }
        double target = usableTarget(signal, rungs, advice.target(), tick);
        if (!settings.ladder() && target == signal.getTargetPrice()) {
            return new Decision(false, resized(approved, quantity), null, advice);
        }
        return new Decision(false, approved, shared(signal, rungs, target, snap.target1(), tick), advice);
    }

    /**
     * True when the market already trades at or through the stop: a resting limit would fill at once and be
     * stopped out at once. An unknown price (0 / NaN) blocks nothing.
     */
    public static boolean stopAlreadyReached(OrderSide side, double stop, double lastPrice) {
        return lastPrice > 0 && (side == OrderSide.BUY ? lastPrice <= stop : lastPrice >= stop);
    }

    /** The budget the risk engine used, times the share the setup's own machine was allowed. */
    private static double budget(SetupSnapshot snap, double perTrade, AccountState a, RiskLimits l) {
        double b = StdvOteSizer.riskBudget(perTrade, l.getMaxDailyLoss() + a.getNetDailyPnl(),
                l.getMaxLossLimit() - (a.getHighestEndOfDayBalance() - a.getEquity()));
        double fraction = snap.features().getOrDefault(SetupSnapshots.RISK_FRACTION, 1.0);
        return fraction > 0 && fraction < 1 ? b * fraction : b;
    }

    /** An override at or inside a resting limit would close a rung at or below its own price: ignored. */
    private static double usableTarget(StrategySignalEvent s, List<EntryLadder.Rung> rungs, double override, double tick) {
        if (Double.isNaN(override) || !beyondRungs(s.getSide(), rungs, round(override, tick), tick)) {
            return s.getTargetPrice();
        }
        return override;
    }

    private static boolean beyondRungs(OrderSide side, List<EntryLadder.Rung> rungs, double price, double tick) {
        for (EntryLadder.Rung r : rungs) {
            double gain = side == OrderSide.BUY ? price - r.price() : r.price() - price;
            if (!(gain >= tick - 1e-9)) return false;
        }
        return true;
    }

    private static Order resized(Order o, int quantity) {
        if (quantity == o.getQuantity()) return o;
        return Order.builder().symbol(o.getSymbol()).side(o.getSide()).type(o.getType())
                .quantity(quantity).limitPrice(o.getLimitPrice()).build();
    }

    private static double round(double p, double tick) { return Math.round(p / tick) * tick; }
}
