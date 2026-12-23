package com.topstep.trading.advice;

import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.orderflow.OrderFlowTracker;
import com.topstep.trading.orderflow.TradePrint;
import com.topstep.trading.orderflow.TradePrint.Aggressor;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OrderFlowAdvisorTest {
    private static final Instant NOW = Instant.parse("2026-09-28T18:53:00Z");
    private final OrderFlowTracker tracker = new OrderFlowTracker();
    private final OrderFlowAdvisor advisor = new OrderFlowAdvisor(s -> s.equals("MNQ") ? tracker : null);

    private static SetupSnapshot setup(String symbol, OrderSide side) {
        boolean buy = side == OrderSide.BUY;
        return new SetupSnapshot(symbol, side, NOW, 100, buy ? 90 : 110, buy ? 120 : 80, buy ? 130 : 70,
                99, 101, 99, 101, 6, Map.of());
    }

    /** {@code n} one-lot trades in the last 50 s at a flat price, {@code buys} of them bought. */
    private void flow(int n, int buys) {
        tracker.resume(NOW.minusSeconds(100_000));
        for (int i = 0; i < n; i++) {
            tracker.add(new TradePrint(NOW.minusMillis(50_000 - i * 10L), 100, 1, i < buys ? Aggressor.BUY : Aggressor.SELL));
        }
    }

    @Test
    void clearPressureAgainstEitherSideShrinks() {
        flow(200, 80);   // ratio exactly -0.20
        Advice a = advisor.advise(setup("MNQ", OrderSide.BUY));
        assertThat(a.sizeMultiplier()).isEqualTo(0.5);
        assertThat(a.skip()).isFalse();
        assertThat(a.features()).containsEntry("orderflow.deltaRatio", -0.2).containsEntry("orderflow.volume", 200.0)
                .containsEntry("orderflow.cumDelta", -40.0).containsEntry("orderflow.divergence", 0.0)
                .containsEntry("orderflow.absorption", 0.0).containsKey("orderflow.ageSeconds");
        assertThat(advisor.advise(setup("MNQ", OrderSide.SELL)).sizeMultiplier()).isEqualTo(1);
        flow(200, 120);
        assertThat(advisor.advise(setup("MNQ", OrderSide.SELL)).sizeMultiplier()).isEqualTo(0.5);
        assertThat(advisor.advise(setup("MNQ", OrderSide.BUY)).sizeMultiplier()).isEqualTo(1);
    }

    @Test
    void mildOrThinPressurePasses() {
        flow(200, 81);
        assertThat(advisor.advise(setup("MNQ", OrderSide.BUY)).sizeMultiplier()).isEqualTo(1);
        flow(99, 0);
        assertThat(advisor.advise(setup("MNQ", OrderSide.BUY)).sizeMultiplier()).isEqualTo(1);
    }

    @Test
    void divergenceInFavourKeepsTheSize() {
        tracker.resume(NOW.minusSeconds(100_000));
        tracker.add(new TradePrint(NOW.minusSeconds(500), 98, 50, Aggressor.SELL));
        tracker.add(new TradePrint(NOW.minusSeconds(300), 101, 900, Aggressor.BUY));
        tracker.add(new TradePrint(NOW.minusSeconds(90), 97, 10, Aggressor.SELL));
        for (int i = 0; i < 200; i++) {
            tracker.add(new TradePrint(NOW.minusSeconds(40), 100, 1, Aggressor.SELL));
        }
        Advice a = advisor.advise(setup("MNQ", OrderSide.BUY));
        assertThat(a.sizeMultiplier()).isEqualTo(1);
        assertThat(a.features()).containsEntry("orderflow.deltaRatio", -1.0).containsEntry("orderflow.divergence", 1.0);
    }

    @Test
    void missingOrStaleDataPassesUnchanged() {
        assertThat(advisor.advise(setup("MES", OrderSide.BUY))).isEqualTo(Advice.pass("orderflow", "no or stale order flow", Map.of()));
        flow(200, 0);
        tracker.gap();
        assertThat(advisor.advise(setup("MNQ", OrderSide.BUY)).sizeMultiplier()).isEqualTo(1);
    }

    @Test
    void isRegisteredAndOffByDefault() {
        assertThat(Advisors.defaultChain().evaluate(setup("MNQ", OrderSide.BUY))).isSameAs(AdvisorChain.Result.UNCHANGED);
        flow(200, 0);
        var active = new AdvisorChain(List.of(advisor), n -> SignalAdvisor.Mode.ACTIVE);
        assertThat(active.evaluate(setup("MNQ", OrderSide.BUY)).quantity(6)).isEqualTo(3);
    }
}
