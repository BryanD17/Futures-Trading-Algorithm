package com.topstep.trading.advice;

import com.topstep.trading.domain.OrderSide;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdvisorChainTest {
    private static final SetupSnapshot SHORT = new SetupSnapshot("MNQ", OrderSide.SELL,
            Instant.parse("2026-09-28T18:53:00Z"), 30636, 30674, 30558, 30510,
            30634, 30638, 30605.5, 30673, 6, Map.of("raidScore", 6.0));

    private static SignalAdvisor of(String name, Function<SetupSnapshot, Advice> f) {
        return new SignalAdvisor() {
            public String name() { return name; }
            public Advice advise(SetupSnapshot s) { return f.apply(s); }
        };
    }

    private static AdvisorChain chain(SignalAdvisor.Mode mode, SignalAdvisor... a) {
        return new AdvisorChain(List.of(a), n -> mode);
    }

    @Test
    void defaultModeIsOffAndNothingIsCalled() {
        var c = new AdvisorChain(List.of(of("news", s -> { throw new AssertionError("called"); })));
        assertThat(c.evaluate(SHORT)).isSameAs(AdvisorChain.Result.UNCHANGED);
    }

    @Test
    void shadowRecordsButChangesNothing() {
        var r = chain(SignalAdvisor.Mode.SHADOW, of("gex", s -> Advice.skip("gex", "x", Map.of("gex.net", -1.0)))).evaluate(SHORT);
        assertThat(r.skip()).isFalse();
        assertThat(r.quantity(6)).isEqualTo(6);
        assertThat(r.features()).containsEntry("gex.net", -1.0).containsEntry("raidScore", 6.0);
    }

    @Test
    void activeAdvisorsMultiplyAndNeverDropBelowOne() {
        var half = of("a", s -> Advice.size("a", 0.5, "half", Map.of()));
        var r = chain(SignalAdvisor.Mode.ACTIVE, half, half).evaluate(SHORT);
        assertThat(r.quantity(6)).isEqualTo(1);
        assertThat(r.quantity(1)).isEqualTo(1);
        assertThat(r.quantity(0)).isZero();
    }

    @Test
    void throwingAdvisorPassesThrough() {
        var r = chain(SignalAdvisor.Mode.ACTIVE, of("model", s -> { throw new IllegalStateException("no file"); })).evaluate(SHORT);
        assertThat(r.skip()).isFalse();
        assertThat(r.sizeMultiplier()).isEqualTo(1.0);
    }

    @Test
    void targetCanOnlyMoveCloser() {
        assertThat(target(30500)).isNaN();   // beyond the final target of a short
        assertThat(target(30640)).isNaN();   // wrong side of the entry
        assertThat(target(30560)).isEqualTo(30560);
    }

    private static double target(double t) {
        return chain(SignalAdvisor.Mode.ACTIVE, of("gex", s -> new Advice("gex", false, 1, t, "wall", Map.of()))).evaluate(SHORT).target();
    }

    @Test
    void adviceCannotAddSize() {
        assertThatThrownBy(() -> Advice.size("x", 1.5, "", Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Advice.size("x", 0, "", Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void laterAdvisorsSeeEarlierFeatures() {
        var first = of("a", s -> Advice.pass("a", "", Map.of("a.x", 2.0)));
        var second = of("b", s -> Advice.size("b", s.features().get("a.x") == 2.0 ? 0.5 : 1.0, "saw a.x", Map.of()));
        assertThat(chain(SignalAdvisor.Mode.ACTIVE, first, second).evaluate(SHORT).sizeMultiplier()).isEqualTo(0.5);
    }

    @Test
    void brokenInputsNeverEscapeTheChain() {
        var features = new java.util.HashMap<String, Double>();
        features.put("raidScore", null);
        var setup = new SetupSnapshot("MNQ", OrderSide.SELL, SHORT.decisionTime(), 30636, 30674, 30558, 30510,
                30634, 30638, 30605.5, 30673, 6, features);
        var ok = of("a", s -> Advice.size("a", 0.5, "half", Map.of()));
        assertThat(chain(SignalAdvisor.Mode.ACTIVE, ok).evaluate(setup).quantity(6)).isEqualTo(3);

        SignalAdvisor noName = new SignalAdvisor() {
            public String name() { throw new IllegalStateException("no name"); }
            public Advice advise(SetupSnapshot s) { return Advice.skip("x", "x", Map.of()); }
        };
        assertThat(chain(SignalAdvisor.Mode.ACTIVE, noName).evaluate(SHORT)).isSameAs(AdvisorChain.Result.UNCHANGED);
        assertThat(new AdvisorChain(List.of(ok), n -> null).evaluate(SHORT)).isSameAs(AdvisorChain.Result.UNCHANGED);
    }

    @Test
    void quantityNeverExceedsTheRequestEvenForAHandBuiltResult() {
        var r = new AdvisorChain.Result(false, 2.0, Double.NaN, "", List.of(), Map.of());
        assertThat(r.quantity(6)).isEqualTo(6);
        assertThat(r.quantity(-3)).isZero();
    }

    @Test
    void entryBlockIsTheFirstReasonOfAnActiveAdvisorAndNeverThrows() {
        Instant now = Instant.parse("2026-09-28T12:28:00Z");
        SignalAdvisor broken = blocking("gex", () -> { throw new IllegalStateException("x"); });
        SignalAdvisor news = blocking("news", () -> "CPI at 08:30 ET");
        assertThat(chain(SignalAdvisor.Mode.ACTIVE, broken, news).entryBlock(now)).isEqualTo("news: CPI at 08:30 ET");
        assertThat(chain(SignalAdvisor.Mode.SHADOW, news).entryBlock(now)).isNull();
        assertThat(chain(SignalAdvisor.Mode.OFF, news).entryBlock(now)).isNull();
        assertThat(chain(SignalAdvisor.Mode.ACTIVE, of("trend", s -> null)).entryBlock(now)).isNull();
    }

    private static SignalAdvisor blocking(String name, java.util.function.Supplier<String> why) {
        return new SignalAdvisor() {
            public String name() { return name; }
            public Advice advise(SetupSnapshot s) { return null; }
            public String entryBlock(Instant now) { return why.get(); }
        };
    }
}
