package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.event.EngineTelemetry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs the registered advisors in order and combines them. Fail-open: a missing,
 * throwing or misbehaving advisor never blocks the core strategy. With every mode
 * OFF (the default) {@link #evaluate} returns {@link Result#UNCHANGED} without
 * calling anything, so the engine behaves exactly as before V7.
 */
public final class AdvisorChain {

    /** Combined outcome. {@code quantity(q)} never returns more than q, and at least 1 unless skipped. */
    public record Result(boolean skip, double sizeMultiplier, double target, String reason,
                         List<Advice> advices, Map<String, Double> features) {
        public static final Result UNCHANGED = new Result(false, 1.0, Double.NaN, "", List.of(), Map.of());

        public int quantity(int requested) {
            if (skip) return 0;
            int q = Math.max(Math.min(1, requested), (int) Math.floor(requested * sizeMultiplier + 1e-9));
            return Math.max(0, Math.min(requested, q));   // H2 holds even for a hand-built Result
        }

        public double targetOr(double current) { return Double.isNaN(target) ? current : target; }
    }

    private final List<SignalAdvisor> advisors;
    private final Function<String, SignalAdvisor.Mode> modes;

    public AdvisorChain(List<SignalAdvisor> advisors) {
        this(advisors, AdvisorChain::configuredMode);
    }

    AdvisorChain(List<SignalAdvisor> advisors, Function<String, SignalAdvisor.Mode> modes) {
        this.advisors = List.copyOf(advisors);
        this.modes = modes;
    }

    /** {@code advisor.<name>.mode}; an unreadable value is OFF. */
    public static SignalAdvisor.Mode configuredMode(String name) {
        String raw = EngineConfig.current().getString("advisor." + name + ".mode", "OFF");
        try {
            return SignalAdvisor.Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            EngineTelemetry.error("AdvisorChain.mode", "advisor." + name + ".mode=" + raw + " is not OFF|SHADOW|ACTIVE; using OFF");
            return SignalAdvisor.Mode.OFF;
        }
    }

    /** Runner hook for completed 1m bars. Reaches OFF advisors too, so they are warm when switched on. Never throws. */
    public void onCandle(Candle candle) {
        feed("AdvisorChain.onCandle", a -> a.onCandle(candle));
    }

    /** Runner hook at startup, one completed day per call. Never throws. */
    public void seedDaily(Candle completedDay) {
        feed("AdvisorChain.seedDaily", a -> a.seedDaily(completedDay));
    }

    /** First reason of an ACTIVE advisor why no resting entry may fill now; null = none. Never throws. */
    public String entryBlock(java.time.Instant now) {
        for (SignalAdvisor a : advisors) {
            try {
                if (modes.apply(a.name()) != SignalAdvisor.Mode.ACTIVE) continue;
                String why = a.entryBlock(now);
                if (why != null) return a.name() + ": " + why;
            } catch (RuntimeException e) {
                EngineTelemetry.error("AdvisorChain.entryBlock", e);
            }
        }
        return null;
    }

    /** One line per advisor for the boot summary. Never throws. */
    public List<String> status(java.time.Instant now, java.util.Collection<String> symbols) {
        List<String> out = new ArrayList<>();
        for (SignalAdvisor a : advisors) {
            String name = "?";
            String text;
            try {
                name = a.name();
                SignalAdvisor.Mode mode = modes.apply(name);
                text = mode == SignalAdvisor.Mode.OFF ? "OFF" : String.format("%-7s %s", mode, a.dataStatus(now, symbols));
            } catch (RuntimeException e) {
                EngineTelemetry.error("AdvisorChain.status", e);
                text = "status unavailable";
            }
            out.add(String.format("%-10s %s", name, text));
        }
        return out;
    }

    private void feed(String site, Consumer<SignalAdvisor> call) {
        for (SignalAdvisor a : advisors) {
            try {
                call.accept(a);
            } catch (RuntimeException e) {
                EngineTelemetry.error(site, e);
            }
        }
    }

    public Result evaluate(SetupSnapshot setup) {
        List<Advice> out = new ArrayList<>();
        Map<String, Double> features = new TreeMap<>(setup.features());
        features.values().removeIf(java.util.Objects::isNull);   // Map.copyOf below rejects nulls
        boolean skip = false;
        double mult = 1.0;
        double target = Double.NaN;
        StringBuilder why = new StringBuilder();
        for (SignalAdvisor a : advisors) {
            SignalAdvisor.Mode mode;
            String name;
            try {
                name = a.name();
                mode = modes.apply(name);
            } catch (RuntimeException e) {
                EngineTelemetry.error("AdvisorChain.mode", e);
                continue;   // fail-open: an advisor whose mode cannot be read is OFF
            }
            if (mode == null || mode == SignalAdvisor.Mode.OFF) continue;
            Advice advice;
            try {
                advice = a.advise(setup.withFeatures(features));
                if (advice == null) advice = Advice.pass(name, "no advice", Map.of());
            } catch (RuntimeException e) {
                EngineTelemetry.error("AdvisorChain." + name, e);
                advice = Advice.pass(name, "error, passed through: " + e.getMessage(), Map.of());
            }
            out.add(advice);
            features.putAll(advice.features());
            if (mode != SignalAdvisor.Mode.ACTIVE) continue;
            skip |= advice.skip();
            mult *= advice.sizeMultiplier();
            double t = advice.targetOverride();
            if (isCloser(setup, t) && (Double.isNaN(target) || isNearer(setup, t, target))) target = t;
            if (advice.skip() || advice.sizeMultiplier() < 1.0 || !Double.isNaN(t)) {
                if (why.length() > 0) why.append("; ");
                why.append(advice.advisor()).append(": ").append(advice.reason());
            }
        }
        if (out.isEmpty()) return Result.UNCHANGED;
        return new Result(skip, mult, target, why.toString(), List.copyOf(out), Map.copyOf(features));
    }

    /** Between the entry (exclusive) and the current final target (inclusive), on the profit side. */
    private static boolean isCloser(SetupSnapshot s, double t) {
        if (Double.isNaN(t)) return false;
        return s.isLong() ? t > s.entry() && t <= s.finalTarget() : t < s.entry() && t >= s.finalTarget();
    }

    private static boolean isNearer(SetupSnapshot s, double a, double b) {
        return Math.abs(a - s.entry()) < Math.abs(b - s.entry());
    }
}
