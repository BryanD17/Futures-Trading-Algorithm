package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.gex.GexSnapshot;
import com.topstep.trading.gex.GexStore;
import com.topstep.trading.strategy.InstrumentCharacteristics;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Dealer gamma. Negative regime: smaller size. Positive regime with a wall between T1 and the
 * final target: the final target moves to one tick before the wall. Walls are otherwise only
 * recorded, because the evidence does not show them holding better than ordinary strikes.
 *
 * <p>Set {@code advisor.gex.mode} before building the chain: the file is loaded (and watched)
 * at construction, and only when the mode is not OFF. Data: {@code gex.file}, default
 * {@code ~/topstep-trading/gex_levels.json}; a {@code .csv} is the backtest history.
 */
public final class GexAdvisor implements SignalAdvisor {

    private final GexStore store;

    public GexAdvisor() {
        this(AdvisorChain.configuredMode("gex") == Mode.OFF ? null : GexStore.watched(configuredFile()));
    }

    /** null = no data, every setup passes. */
    public GexAdvisor(GexStore store) { this.store = store; }

    static Path configuredFile() {
        String f = EngineConfig.current().getString("gex.file", "").trim();
        return f.isEmpty() ? Path.of(System.getProperty("user.home"), "topstep-trading", "gex_levels.json") : Path.of(f);
    }

    @Override
    public String name() { return "gex"; }

    @Override
    public Advice advise(SetupSnapshot s) {
        GexSnapshot g = store == null ? null : store.at(s.symbol(), s.decisionTime());
        if (g == null) return Advice.pass(name(), "no gamma data", Map.of());
        EngineConfig cfg = EngineConfig.current();
        Duration age = Duration.between(g.asOf(), s.decisionTime());
        if (age.compareTo(Duration.ofHours(cfg.getInt("gex.maxAgeHours", 30))) > 0) {
            return Advice.pass(name(), "stale gamma data from " + g.asOf(), Map.of());
        }

        double tick = InstrumentCharacteristics.getProfile(s.symbol()).getTickSize();
        double call = g.toFutures(g.callWall());
        double put = g.toFutures(g.putWall());
        double flip = g.toFutures(g.flip());
        double atWall = cfg.getInt("gex.wallTicks", 20) * tick + 1e-9;

        Map<String, Double> f = new TreeMap<>();
        f.put("gex.netSign", Math.signum(g.netGex()));
        if (!Double.isNaN(flip)) f.put("gex.distToFlipPct", (s.entry() - flip) / flip * 100.0);
        if (!Double.isNaN(call)) f.put("gex.callWallTicks", (call - s.entry()) / tick);
        if (!Double.isNaN(put)) f.put("gex.putWallTicks", (put - s.entry()) / tick);
        if (!Double.isNaN(call) || !Double.isNaN(put)) {
            f.put("gex.entryAtWall", Math.abs(call - s.entry()) <= atWall || Math.abs(put - s.entry()) <= atWall ? 1.0 : 0.0);
        }

        if (g.netGex() < 0) {
            return Advice.size(name(), cfg.getDouble("gex.negativeMultiplier", 0.5), "negative gamma", f);
        }
        if (g.netGex() > 0) {
            double target = nearer(s, beforeWall(s, call, tick), beforeWall(s, put, tick));
            if (!Double.isNaN(target)) {
                return new Advice(name(), false, 1.0, target, "positive gamma, target before the wall", f);
            }
        }
        return Advice.pass(name(), g.netGex() > 0 ? "positive gamma" : "neutral gamma", f);
    }

    @Override
    public String dataStatus(Instant now, Collection<String> symbols) {
        int maxAge = EngineConfig.current().getInt("gex.maxAgeHours", 30);
        List<String> out = new ArrayList<>();
        for (String s : symbols) {
            if (!GexSnapshot.covers(s)) continue;
            GexSnapshot g = store == null ? null : store.at(s, now);
            if (g == null) out.add("MISSING " + s + " levels");
            else if (Duration.between(g.asOf(), now).compareTo(Duration.ofHours(maxAge)) > 0) out.add("MISSING " + s + " levels: too old, from " + g.asOf());
            else out.add(s + " levels from " + g.asOf());
        }
        return String.join(", ", out) + " (" + configuredFile() + ")";
    }

    /**
     * The last tradable price at least one tick short of the wall, or NaN unless the wall is
     * strictly between T1 and the final target and that price is not closer than T1.
     */
    private static double beforeWall(SetupSnapshot s, double wall, double tick) {
        double dir = s.isLong() ? 1 : -1;
        boolean ordered = (s.target1() - s.entry()) * dir > 0;
        boolean between = (wall - s.target1()) * dir > 0 && (s.finalTarget() - wall) * dir > 0;
        if (!ordered || !between) return Double.NaN;   // also false for NaN inputs
        double ticks = wall / tick;
        double t = (s.isLong() ? Math.floor(ticks + 1e-6) - 1 : Math.ceil(ticks - 1e-6) + 1) * tick;
        return (t - s.target1()) * dir >= 0 ? t : Double.NaN;
    }

    private static double nearer(SetupSnapshot s, double a, double b) {
        if (Double.isNaN(a)) return b;
        if (Double.isNaN(b)) return a;
        return Math.abs(a - s.entry()) <= Math.abs(b - s.entry()) ? a : b;
    }
}
