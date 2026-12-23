package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.orderflow.OrderFlowSnapshot;
import com.topstep.trading.orderflow.OrderFlowTracker;
import com.topstep.trading.orderflow.OrderFlowTrackers;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Confirmation at entry, not a signal: order-flow imbalance only says something about the
 * next moments. Shrinks a trade when recent aggressor volume clearly opposes it and nothing
 * (divergence, absorption) suggests that pressure is failing. Passes on missing data.
 */
public final class OrderFlowAdvisor implements SignalAdvisor {

    /** Fewer trades than this are noise: at 100 balanced trades the ratio's standard deviation is about 0.1, half the threshold. */
    static final int MIN_PRINTS = 100;

    private final Function<String, OrderFlowTracker> trackers;

    public OrderFlowAdvisor() { this(OrderFlowTrackers::find); }

    /** Backtest: the same advisor over a tracker fed from history. */
    public OrderFlowAdvisor(Function<String, OrderFlowTracker> trackers) { this.trackers = trackers; }

    @Override
    public String name() { return "orderflow"; }

    /** The stream has just been started when this is asked; a verdict needs 10 unbroken windows of trades. */
    @Override
    public String dataStatus(java.time.Instant now, java.util.Collection<String> symbols) {
        return "live trades, connecting; wait for \"[orderflow] market hub live\", first verdict about 10 minutes later";
    }

    @Override
    public Advice advise(SetupSnapshot setup) {
        EngineConfig config = EngineConfig.current();
        int window = config.getInt("orderflow.windowSeconds", 60);
        double multiplier = config.getDouble("orderflow.againstMultiplier", 0.5);
        if (window <= 0 || !(multiplier > 0 && multiplier <= 1)) {
            return Advice.pass(name(), "invalid orderflow.* settings", Map.of());
        }
        OrderFlowTracker tracker = trackers.apply(setup.symbol());
        Optional<OrderFlowSnapshot> read = tracker == null ? Optional.empty()
                : tracker.read(setup.decisionTime(), Duration.ofSeconds(window), setup.isLong(), setup.entry(), setup.stop());
        if (read.isEmpty()) return Advice.pass(name(), "no or stale order flow", Map.of());

        OrderFlowSnapshot flow = read.get();
        double ratio = flow.deltaRatio();
        Map<String, Double> f = new TreeMap<>();
        f.put("orderflow.deltaRatio", ratio);
        f.put("orderflow.divergence", flow.divergence() ? 1.0 : 0.0);
        f.put("orderflow.absorption", flow.absorption() ? 1.0 : 0.0);
        f.put("orderflow.volume", (double) flow.volume());
        f.put("orderflow.ageSeconds", flow.ageSeconds());
        if (!Double.isNaN(flow.cumDelta())) f.put("orderflow.cumDelta", flow.cumDelta());

        double withTrade = setup.isLong() ? ratio : -ratio;
        if (withTrade > -OrderFlowTracker.CLEAR_DELTA_RATIO) return Advice.pass(name(), "delta not against", f);
        if (flow.prints() < MIN_PRINTS) return Advice.pass(name(), "too few trades to judge", f);
        if (flow.divergence() || flow.absorption()) {
            return Advice.pass(name(), "delta against, but " + (flow.divergence() ? "diverging" : "absorbed"), f);
        }
        return Advice.size(name(), multiplier, String.format(java.util.Locale.ROOT, "delta %+.0f%% of volume against the trade", ratio * 100), f);
    }
}
