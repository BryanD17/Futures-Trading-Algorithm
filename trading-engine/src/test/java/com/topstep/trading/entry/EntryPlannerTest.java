package com.topstep.trading.entry;

import com.topstep.trading.advice.Advice;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.advice.SignalAdvisor;
import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EntryPlannerTest {
    private static final Instant AT = Instant.parse("2026-09-28T14:00:00Z");
    private final AccountState account = new AccountState(50_000);
    private final RiskLimits limits = RiskLimits.topstep50k();

    @AfterEach void clear() {
        System.clearProperty("advisor.gex.mode");
        System.clearProperty("entry.ladder.enabled");
        System.clearProperty("entry.ladder.maxContracts");
        System.clearProperty("entry.ladder.weights");
    }

    /** LONG 30000, stop 29982, T1 30030, final 30060, zone 29996-30004. */
    private static StrategySignalEvent signal(int qty, Map<String, Double> features) {
        StrategySignalEvent s = new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY,
                30000, 29982, 30060, "t", TradeTier.TIER_2, qty, 3.33, null, false, AT);
        return s.withSnapshot(new SetupSnapshot("MNQ", OrderSide.BUY, AT, 30000, 29982, 30030, 30060,
                29996, 30004, 29990, 30010, qty, features));
    }

    private static Order approved(int qty) {
        return Order.builder().symbol("MNQ").side(OrderSide.BUY).type(OrderType.LIMIT).quantity(qty).limitPrice(30000.0).build();
    }

    private EntryPlanner.Decision plan(boolean ladder, int qty, Advice advice) {
        System.setProperty("advisor.gex.mode", advice == null ? "OFF" : "ACTIVE");
        AdvisorChain chain = new AdvisorChain(List.of(new SignalAdvisor() {
            public String name() { return "gex"; }
            public Advice advise(SetupSnapshot s) { return advice; }
        }));
        return new EntryPlanner(new EntryPlanner.Settings(ladder, new int[] {3, 2, 1}, 90, 6), chain)
                .plan(signal(qty, Map.of()), approved(qty), 250, account, limits);
    }

    private static Advice target(double t) { return new Advice("gex", false, 1.0, t, "wall", Map.of()); }

    @Test void everythingOffReturnsTheApprovedOrderItself() {
        Order order = approved(5);
        EntryPlanner.Decision d = new EntryPlanner().plan(signal(5, Map.of()), order, 250, account, limits);
        assertThat(d.order()).isSameAs(order);
        assertThat(d.plan()).isNull();
        assertThat(d.skip()).isFalse();
        assertThat(d.advisorSummary()).isEmpty();
        StrategySignalEvent legacy = new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ",
                OrderSide.BUY, 30000, 29982, 30060, "t");
        assertThat(legacy.getSnapshot()).isNull();
        assertThat(new EntryPlanner().plan(legacy, order, 250, account, limits).order()).isSameAs(order);
    }

    @Test void ladderHasTheThreeOnTheFirstReachedPriceAndOneStopAndTargetPlan() {
        LadderPlan p = plan(true, 6, null).plan();
        assertThat(p.rungs()).containsExactly(new EntryLadder.Rung(30004, 3), new EntryLadder.Rung(30000, 2),
                new EntryLadder.Rung(29996, 1));
        assertThat(p).extracting(LadderPlan::stop, LadderPlan::t1, LadderPlan::finalTarget).containsExactly(29982.0, 30030.0, 30060.0);
        assertThat(plan(true, 4, null).plan().quantity()).as("never above the approved size").isEqualTo(4);
    }

    @Test void ladderRiskStaysInsideTheBudgetIncludingDailyRoomAndTheSetupsShare() {
        account.recordRealizedPnL(-900);   // $100 of the $1,000 daily limit left
        assertThat(risk(plan(true, 6, null).plan())).isLessThanOrEqualTo(100);
        AccountState fresh = new AccountState(50_000);
        EntryPlanner planner = new EntryPlanner(new EntryPlanner.Settings(true, new int[] {3, 2, 1}, 90, 6), new AdvisorChain(List.of()));
        LadderPlan half = planner.plan(signal(3, Map.of("core.riskFraction", 0.5)), approved(3), 250, fresh, limits).plan();
        assertThat(risk(half)).isLessThanOrEqualTo(125);
    }

    private static double risk(LadderPlan p) {
        return p.rungs().stream().mapToDouble(r -> r.quantity() * (r.price() - p.stop()) * 2).sum();
    }

    @Test void advisorSkipHalfSizeAndCloserTarget() {
        assertThat(plan(true, 6, Advice.skip("gex", "no", Map.of())).skip()).isTrue();
        assertThat(plan(false, 5, Advice.size("gex", 0.5, "half", Map.of())).order().getQuantity()).isEqualTo(2);
        assertThat(plan(true, 6, Advice.size("gex", 0.5, "half", Map.of())).plan().quantity()).isEqualTo(3);
        LadderPlan closer = plan(false, 5, target(30045)).plan();
        assertThat(closer.finalTarget()).isEqualTo(30045);
        assertThat(closer.t1()).isEqualTo(30030);
        assertThat(closer.rungs()).containsExactly(new EntryLadder.Rung(30000, 5));
        assertThat(plan(true, 6, target(30020)).plan().singleTarget()).as("target inside T1").isTrue();
    }

    @Test void targetAtOrInsideARestingRungIsIgnored() {
        assertThat(plan(true, 6, target(30004)).plan().finalTarget()).isEqualTo(30060);
        assertThat(plan(true, 6, target(30002)).plan().finalTarget()).isEqualTo(30060);
        assertThat(plan(true, 6, target(30004.25)).plan().finalTarget()).isEqualTo(30004.25);
    }

    @Test void targetSplitOnlyEverGrows() {
        LadderPlan p = plan(true, 6, null).plan();
        int[] t1 = {0, 0, 1, 2, 2, 3, 3};
        for (int q = 0; q <= 6; q++) {
            assertThat(p.t1Quantity(q)).isEqualTo(t1[q]);
            if (q > 0) assertThat(q - p.t1Quantity(q)).isGreaterThanOrEqualTo(q - 1 - p.t1Quantity(q - 1));
        }
    }

    @Test void badWeightsFailAtBoot() {
        for (String w : new String[] {"3,2", "3,2,1,1", "3,x,1", "3,-2,1", "0,0,0", ""}) {
            System.setProperty("entry.ladder.weights", w.isEmpty() ? " " : w);
            if (w.isEmpty()) continue;
            assertThatThrownBy(EntryPlanner::new).as(w).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("entry.ladder.weights");
        }
    }

    @Test void contractCapFollowsTheLadderOnlyWhileItIsOn() {
        assertThat(ScalpConfig.activeRiskLimits().getMaxContracts()).isEqualTo(5);
        System.setProperty("entry.ladder.enabled", "true");
        assertThat(ScalpConfig.activeRiskLimits().getMaxContracts()).isEqualTo(6);
        System.setProperty("entry.ladder.maxContracts", "60");
        assertThat(ScalpConfig.activeRiskLimits().getMaxContracts()).as("account total").isEqualTo(10);
    }
}
