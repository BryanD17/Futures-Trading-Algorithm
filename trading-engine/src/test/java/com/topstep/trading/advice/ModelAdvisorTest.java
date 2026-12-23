package com.topstep.trading.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.EngineTelemetry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Models here are SYNTHETIC (tools/tests/model_fixture.py); they say nothing about the market. */
class ModelAdvisorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant LIVE = Instant.parse("2026-12-01T15:00:00Z");

    @TempDir Path dir;

    @BeforeEach
    void clean() { EngineTelemetry.resetForTests(); }

    private static JsonNode fixture(String type) {
        try (InputStream in = ModelAdvisorTest.class.getResourceAsStream("/model/" + type + ".json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private ModelAdvisor advisor(String type, double skipOverride, Consumer<ObjectNode> change) throws IOException {
        ObjectNode m = fixture(type).get("model").deepCopy();
        change.accept(m);
        return new ModelAdvisor(Files.writeString(dir.resolve("m.json"), m.toString()).toString(), skipOverride);
    }

    /** Approved, with the thresholds set around a known probability. */
    private ModelAdvisor approved(double skipBelow, double halfBelow, double override) throws IOException {
        return advisor("logistic", override, m -> {
            m.put("approved", true).put("skipBelow", skipBelow);
            ((ObjectNode) m.get("sizing")).put("halfBelow", halfBelow);
        });
    }

    private static SetupSnapshot setup(JsonNode v, String symbol, Instant at) {
        Map<String, Double> f = new TreeMap<>();
        v.get("features").fields().forEachRemaining(e -> f.put(e.getKey(), e.getValue().doubleValue()));
        double entry = v.get("entry").doubleValue();
        return new SetupSnapshot(symbol, OrderSide.valueOf(v.get("side").asText()), at, entry, v.get("stop").doubleValue(),
                entry, v.get("finalTarget").doubleValue(), Double.NaN, Double.NaN, Double.NaN, Double.NaN, 6, f);
    }

    private static JsonNode scored() {
        for (JsonNode v : fixture("logistic").get("vectors")) if (!v.get("p").isNull()) return v;
        throw new AssertionError("no scored vector");
    }

    private static SetupSnapshot known() { return setup(scored(), "MNQ", LIVE); }

    @ParameterizedTest
    @ValueSource(strings = {"logistic", "trees"})
    void scoresExactlyLikePython(String type) throws IOException {
        ModelAdvisor a = advisor(type, 0, m -> {});
        int n = 0;
        for (JsonNode v : fixture(type).get("vectors")) {
            Double p = a.advise(setup(v, "MNQ", LIVE)).features().get("model.pWin");
            if (v.get("p").isNull()) assertThat(p).as("too much missing: %s", v).isNull();
            else assertThat(p).as("%s", v).isCloseTo(v.get("p").doubleValue(), within(1e-9));
            n++;
        }
        assertThat(n).isEqualTo(60);
        assertThat(EngineTelemetry.errorCounts()).isEmpty();
    }

    @Test
    void skipsHalvesOrPassesByThreshold() throws IOException {
        double p = scored().get("p").doubleValue();
        assertThat(approved(p + 0.01, p + 0.02, 0).advise(known()).skip()).isTrue();
        assertThat(approved(p - 0.01, p + 0.01, 0).advise(known()).sizeMultiplier()).isEqualTo(0.5);
        Advice pass = approved(p - 0.02, p - 0.01, 0).advise(known());
        assertThat(pass.skip()).isFalse();
        assertThat(pass.sizeMultiplier()).isEqualTo(1.0);
        assertThat(pass.features()).containsKey("model.pWin");
    }

    @Test
    void skipBelowKeyReplacesTheFilesThreshold() throws IOException {
        double p = scored().get("p").doubleValue();
        assertThat(approved(0, 0, p + 0.01).advise(known()).skip()).isTrue();
        assertThat(approved(p + 0.01, p + 0.01, p - 0.01).advise(known()).skip()).isFalse();
        assertThat(EngineTelemetry.errorCounts()).isEmpty();
        for (double bad : new double[]{-0.1, 1.0, Double.NaN}) {
            assertThat(approved(p + 0.01, p + 0.01, bad).advise(known()).skip()).isTrue();
        }
        assertThat(EngineTelemetry.errorCounts()).containsEntry("ModelAdvisor.skipBelow", 3L);
    }

    @Test
    void anUnapprovedModelChangesNothingEvenWhenActive() throws IOException {
        ModelAdvisor a = advisor("logistic", 0.99, m -> m.put("skipBelow", 1.0));
        var r = new AdvisorChain(List.of(a), n -> SignalAdvisor.Mode.ACTIVE).evaluate(known());
        assertThat(r.skip()).isFalse();
        assertThat(r.quantity(6)).isEqualTo(6);
        assertThat(r.features()).containsKey("model.pWin");
    }

    @Test
    void passesForOtherSymbolsAndForTheTrainingPeriod() throws IOException {
        ModelAdvisor a = approved(1, 1, 0);
        assertThat(a.advise(known()).skip()).isTrue();
        assertThat(a.advise(setup(scored(), "MES", LIVE)).skip()).isFalse();
        Instant end = Instant.parse(fixture("logistic").at("/model/training/labelsEnd").asText());
        assertThat(a.advise(setup(scored(), "MNQ", end)).skip()).isFalse();
        assertThat(a.advise(setup(scored(), "MNQ", end.plusSeconds(1))).skip()).isTrue();
    }

    @Test
    void aBrokenOrOldFilePassesAndIsReported() throws IOException {
        List<Consumer<ObjectNode>> breaks = List.of(
                m -> m.put("version", 0), m -> m.put("version", 2), m -> m.put("format", "other"),
                m -> m.remove("approved"), m -> m.put("approved", "true"), m -> m.put("intercept", "x"),
                m -> m.putArray("impute"), m -> m.putArray("features"), m -> m.put("type", "forest"),
                m -> m.put("skipBelow", 1.5), m -> m.remove("training"), m -> m.remove("symbols"),
                m -> ((ObjectNode) m.get("sizing")).put("multiplier", 0));
        for (Consumer<ObjectNode> b : breaks) assertPassesUnread(advisor("logistic", 0, m -> { m.put("approved", true); b.accept(m); }));
        assertPassesUnread(advisor("trees", 0, m -> ((com.fasterxml.jackson.databind.node.ArrayNode) m.at("/trees/0/left")).set(0, 0)));
        assertThat(EngineTelemetry.errorCounts()).containsEntry("ModelAdvisor.load", breaks.size() + 1L);

        for (String text : List.of("", "{", "[]", "null")) {
            assertPassesUnread(new ModelAdvisor(Files.writeString(dir.resolve("t.json"), text).toString(), 0));
        }
        assertPassesUnread(new ModelAdvisor(dir.resolve("absent.json").toString(), 0));
        assertThat(EngineTelemetry.errorCounts()).containsEntry("ModelAdvisor.load", breaks.size() + 6L);
    }

    private static void assertPassesUnread(ModelAdvisor a) {
        Advice x = a.advise(known());
        assertThat(x.skip()).isFalse();
        assertThat(x.sizeMultiplier()).isEqualTo(1.0);
        assertThat(x.features()).isEmpty();
    }
}
