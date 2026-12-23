package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.event.EngineTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The trained setup model (docs/v7/MODEL.md), last in the chain. Skips or halves setups it rates as
 * weak; always logs {@code model.pWin}. Passes everything through when the file is missing or broken,
 * not approved by its own out-of-sample test, or not trained for this symbol.
 *
 * <p>The file ({@code model.file}, default {@code ~/topstep-trading/setup_model.json}) is read once,
 * at construction. Restart the engine to use a new one.
 */
public final class ModelAdvisor implements SignalAdvisor {

    private static final Logger log = LoggerFactory.getLogger(ModelAdvisor.class);
    private static final String P_WIN = "model.pWin";

    private final SetupModel model;
    private final String unavailable;
    private final double skipBelow;

    public ModelAdvisor() {
        this(EngineConfig.current().getString("model.file", "").trim(),
                EngineConfig.current().getDouble("model.skipBelow", 0.0));
    }

    /** @param skipOverride 0 = the value in the file */
    ModelAdvisor(String configured, double skipOverride) {
        SetupModel m = null;
        String problem = "";
        try {
            Path file = configured.isEmpty()
                    ? Path.of(System.getProperty("user.home"), "topstep-trading", "setup_model.json") : Path.of(configured);
            if (configured.isEmpty() && !Files.exists(file)) {
                problem = "no trained model";   // the normal state until the owner has trained one
            } else {
                m = SetupModel.load(file);
                log.info("setup model {}: approved={}, training labels end {}", file, m.approved, m.labelsEnd);
            }
        } catch (IOException | RuntimeException e) {
            problem = "model file unusable";
            EngineTelemetry.error("ModelAdvisor.load", e);
        }
        model = m;
        unavailable = problem;
        boolean valid = skipOverride >= 0 && skipOverride < 1;   // false for NaN
        if (!valid) EngineTelemetry.error("ModelAdvisor.skipBelow", "model.skipBelow=" + skipOverride + " is not in [0,1); using the model's own");
        skipBelow = valid && skipOverride > 0 ? skipOverride : m == null ? 0 : m.skipBelow;
    }

    @Override
    public String name() { return "model"; }

    @Override
    public Advice advise(SetupSnapshot s) {
        if (model == null) return Advice.pass(name(), unavailable, Map.of());
        if (!model.symbols.contains(s.symbol())) return Advice.pass(name(), "not trained for " + s.symbol(), Map.of());
        if (!s.decisionTime().isAfter(model.labelsEnd)) {
            return Advice.pass(name(), "setup is from the training period, a score would be look-ahead", Map.of());
        }
        double p = model.score(inputs(s));
        if (Double.isNaN(p)) return Advice.pass(name(), "too many inputs missing", Map.of());
        Map<String, Double> f = Map.of(P_WIN, p);
        String odds = String.format(Locale.ROOT, "win chance %.0f%%", p * 100);
        if (!model.approved) return Advice.pass(name(), odds + ", model not approved", f);
        if (p < skipBelow) return Advice.skip(name(), odds, f);
        if (p < model.halfBelow) return Advice.size(name(), model.multiplier, odds, f);
        return Advice.pass(name(), odds, f);
    }

    /** Snapshot features plus the derived ones; mirror of {@code derived()} in tools/train_model.py. */
    static Map<String, Double> inputs(SetupSnapshot s) {
        Map<String, Double> x = new TreeMap<>(s.features());
        double risk = Math.abs(s.entry() - s.stop());
        x.put("setup.isLong", s.isLong() ? 1.0 : 0.0);
        x.put("setup.rrFinal", risk > 0 ? Math.abs(s.finalTarget() - s.entry()) / risk : Double.NaN);
        Double delta = s.features().get("orderflow.deltaRatio");
        x.put("setup.deltaWithTrade", delta == null ? Double.NaN : s.isLong() ? delta : -delta);
        return x;
    }
}
