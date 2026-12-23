package com.topstep.trading.advice;

import java.util.Map;
import java.util.TreeMap;

/**
 * One advisor's opinion on one setup. An advisor can only make a trade SMALLER,
 * SKIP it, or pull the target CLOSER; it can never add size, widen the stop, flip
 * the side or create a trade. The compact constructor enforces the size bound and
 * {@link AdvisorChain} enforces the target bound.
 *
 * @param targetOverride NaN = keep the target
 * @param features       numbers to log and to feed to later advisors / the model
 */
public record Advice(String advisor, boolean skip, double sizeMultiplier, double targetOverride,
                     String reason, Map<String, Double> features) {

    public Advice {
        if (!(sizeMultiplier > 0.0 && sizeMultiplier <= 1.0)) {
            throw new IllegalArgumentException(advisor + ": sizeMultiplier must be in (0,1], got " + sizeMultiplier);
        }
        reason = reason == null ? "" : reason;
        features = features == null ? Map.of() : Map.copyOf(new TreeMap<>(features));
    }

    /** No opinion; also the answer when the advisor's data is missing or stale. */
    public static Advice pass(String advisor, String reason, Map<String, Double> features) {
        return new Advice(advisor, false, 1.0, Double.NaN, reason, features);
    }

    public static Advice skip(String advisor, String reason, Map<String, Double> features) {
        return new Advice(advisor, true, 1.0, Double.NaN, reason, features);
    }

    public static Advice size(String advisor, double multiplier, String reason, Map<String, Double> features) {
        return new Advice(advisor, false, multiplier, Double.NaN, reason, features);
    }
}
