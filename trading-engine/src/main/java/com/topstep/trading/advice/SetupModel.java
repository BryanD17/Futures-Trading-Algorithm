package com.topstep.trading.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The JSON model written by {@code tools/train_model.py}, checked completely on load so that scoring
 * cannot fail or loop. {@link #score} mirrors {@code score()} in that file; the shared test vectors in
 * {@code src/test/resources/model} pin both to 1e-9.
 */
final class SetupModel {

    static final String FORMAT = "v7-setup-model";
    static final int VERSION = 1;

    /** One tree in flat arrays; feature -1 marks a leaf. Children come after their parent, so a walk always ends. */
    private record Tree(int[] feature, double[] threshold, int[] left, int[] right, double[] value) {
        double leaf(double[] x) {
            int n = 0;
            // scikit-learn compares the single-precision input with the double threshold.
            while (feature[n] >= 0) n = (float) x[feature[n]] <= threshold[n] ? left[n] : right[n];
            return value[n];
        }
    }

    final boolean approved;
    final Set<String> symbols;
    /** Last market time any training label used: earlier setups were, or could have been, training data. */
    final Instant labelsEnd;
    final double skipBelow;
    final double halfBelow;
    final double multiplier;

    private final List<String> features;
    private final double[] impute;
    private final double maxMissingShare;
    private final double intercept;
    private final double[] mean;
    private final double[] scale;
    private final double[] coef;
    private final List<Tree> trees = new ArrayList<>();
    private final double a;
    private final double b;

    static SetupModel load(Path file) throws IOException {
        JsonNode root = new ObjectMapper().readTree(Files.readAllBytes(file));
        if (root == null) throw new IllegalArgumentException("empty model file");
        return new SetupModel(root);
    }

    /** @throws IllegalArgumentException when anything is missing, of another version or out of range */
    SetupModel(JsonNode m) {
        require(FORMAT.equals(m.path("format").asText()), "not a " + FORMAT + " file");
        require(m.path("version").isInt() && m.path("version").intValue() == VERSION,
                "version " + m.path("version") + ", this engine reads " + VERSION);
        require(m.path("approved").isBoolean(), "approved must be true or false");
        approved = m.path("approved").booleanValue();
        symbols = Set.copyOf(new HashSet<>(texts(m, "symbols")));
        features = List.copyOf(texts(m, "features"));
        int n = features.size();
        require(new HashSet<>(features).size() == n, "duplicate feature");
        impute = numbers(m, "impute", n);
        maxMissingShare = share(m, "maxMissingShare");
        intercept = number(m, "intercept");
        a = number(m.path("calibration"), "a");
        b = number(m.path("calibration"), "b");
        skipBelow = share(m, "skipBelow");
        halfBelow = share(m.path("sizing"), "halfBelow");
        multiplier = share(m.path("sizing"), "multiplier");
        require(multiplier > 0, "sizing.multiplier must be above 0");
        try {
            labelsEnd = Instant.parse(m.path("training").path("labelsEnd").asText());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("training.labelsEnd is not a time", e);
        }
        switch (m.path("type").asText()) {
            case "logistic" -> {
                mean = numbers(m, "mean", n);
                scale = numbers(m, "scale", n);
                coef = numbers(m, "coef", n);
                for (double s : scale) require(s > 0, "scale must be above 0");
            }
            case "trees" -> {
                mean = scale = coef = null;
                require(m.path("trees").isArray() && !m.path("trees").isEmpty(), "no trees");
                for (JsonNode t : m.path("trees")) trees.add(tree(t, n));
            }
            default -> throw new IllegalArgumentException("unknown type " + m.path("type"));
        }
    }

    /** P(T1 before the stop), or NaN when more inputs are missing than the training allowed. */
    double score(Map<String, Double> values) {
        double[] x = new double[features.size()];
        int missing = 0;
        for (int i = 0; i < x.length; i++) {
            Double v = values.get(features.get(i));
            boolean known = v != null && Double.isFinite(v);
            x[i] = known ? v : impute[i];
            if (!known) missing++;
        }
        if ((double) missing / x.length > maxMissingShare) return Double.NaN;
        double z = intercept;
        if (coef != null) {
            for (int i = 0; i < x.length; i++) z += coef[i] * ((x[i] - mean[i]) / scale[i]);
        } else {
            for (Tree t : trees) z += t.leaf(x);
        }
        return 1.0 / (1.0 + Math.exp(-(a * z + b)));
    }

    private static Tree tree(JsonNode t, int features) {
        int n = t.path("feature").size();
        require(n > 0, "empty tree");
        Tree tree = new Tree(ints(t, "feature", n), numbers(t, "threshold", n), ints(t, "left", n),
                ints(t, "right", n), numbers(t, "value", n));
        for (int i = 0; i < n; i++) {
            if (tree.feature[i] < 0) continue;
            require(tree.feature[i] < features && tree.left[i] > i && tree.left[i] < n
                    && tree.right[i] > i && tree.right[i] < n, "broken tree node " + i);
        }
        return tree;
    }

    private static List<String> texts(JsonNode m, String key) {
        List<String> out = new ArrayList<>();
        for (JsonNode v : m.path(key)) {
            require(v.isTextual() && !v.textValue().isBlank(), key + " must be names");
            out.add(v.textValue());
        }
        require(!out.isEmpty(), key + " is missing");
        return out;
    }

    private static double[] numbers(JsonNode m, String key, int n) {
        JsonNode list = m.path(key);
        require(list.isArray() && list.size() == n, key + " must have " + n + " values");
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = finite(list.get(i), key);
        return out;
    }

    private static int[] ints(JsonNode m, String key, int n) {
        JsonNode list = m.path(key);
        require(list.isArray() && list.size() == n, key + " must have " + n + " values");
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            require(list.get(i).isInt(), key + " must be whole numbers");
            out[i] = list.get(i).intValue();
        }
        return out;
    }

    private static double number(JsonNode m, String key) { return finite(m.path(key), key); }

    private static double share(JsonNode m, String key) {
        double v = number(m, key);
        require(v >= 0 && v <= 1, key + " must be in [0,1]");
        return v;
    }

    private static double finite(JsonNode v, String key) {
        require(v.isNumber() && Double.isFinite(v.doubleValue()), key + " must be a number");
        return v.doubleValue();
    }

    private static void require(boolean ok, String problem) {
        if (!ok) throw new IllegalArgumentException(problem);
    }
}
