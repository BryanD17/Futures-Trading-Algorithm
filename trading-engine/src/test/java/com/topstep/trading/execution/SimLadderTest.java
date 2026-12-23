package com.topstep.trading.execution;

import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.entry.LadderPlan;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.strategy.TradeTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** The SIM twin of LiveLadderTest: same plan, same split, same breakeven, same dollars. */
class SimLadderTest {
    static final Instant T0 = Instant.parse("2026-09-28T14:00:00Z");
    final AccountState account = new AccountState(50_000);
    final ExecutionEngine exec = new ExecutionEngine(account);
    final List<PositionClosedEvent> closed = new ArrayList<>();
    int minute;

    @BeforeEach void setUp() {
        EventBus bus = mock(EventBus.class);
        doAnswer(i -> { if (i.getArgument(0) instanceof PositionClosedEvent p) closed.add(p); return null; }).when(bus).publish(any());
        exec.setEventBus(bus);
        exec.setFlattenSafetyNet(true);
        LadderPlan p = new LadderPlan(OrderSide.BUY, 29982, 30030, 30060, List.of(new EntryLadder.Rung(30004, 3),
                new EntryLadder.Rung(30000, 2), new EntryLadder.Rung(29996, 1)));
        exec.submitLadder(p.rungs().stream().map(r -> Order.builder().symbol("MNQ").side(OrderSide.BUY)
                .type(OrderType.LIMIT).quantity(r.quantity()).limitPrice(r.price()).build()).toList(), p,
                TradeTier.TIER_2, T0, T0.plus(Duration.ofMinutes(90)));
    }

    private void bar(double low, double high, double close) {
        exec.onNewCandle(new Candle("MNQ", T0.plusSeconds(60L * ++minute), close, high, low, close, 1));
    }

    private int position() { return account.hasPosition("MNQ") ? account.getPosition("MNQ").getQuantity() : 0; }

    private void oneTrade(double pnl) {
        assertThat(position()).isZero();
        assertThat(exec.getActiveOrdersList("MNQ")).isEmpty();
        assertThat(closed).hasSize(1);
        assertThat(exec.getCompletedTrades()).hasSize(1);
        assertThat(account.getTradesToday()).isEqualTo(1);
        assertThat(account.getRealizedPnL()).isCloseTo(pnl, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(exec.hasLadder("MNQ")).isFalse();
    }

    @Test void nearMissThenTargets() {
        bar(30003, 30010, 30008);
        assertThat(position()).isEqualTo(3);
        bar(30010, 30031, 30028);
        assertThat(position()).isEqualTo(1);
        assertThat(exec.getActiveOrdersList("MNQ")).isEmpty();
        assertThat(exec.getOrderLevels("MNQ").getCurrentStopPrice()).isEqualTo(30004.5);
        bar(30020, 30060, 30050);
        oneTrade((2 * 26 + 56) * 2.0);
    }

    @Test void allFillThenStop() {
        bar(29996, 30010, 29997);
        assertThat(position()).isEqualTo(6);
        bar(29981, 29990, 29985);
        oneTrade(-(3 * 22 + 2 * 18 + 14) * 2.0);
    }

    @Test void targetTouchedBeforeOrAfterTheFillInOneBarIsNotAssumed() {
        bar(30003, 30062, 30020);
        assertThat(position()).isEqualTo(3);
        bar(30010, 30031, 30028);
        assertThat(position()).isEqualTo(1);
    }

    @Test void stopWinsOverT1InOneBar() {
        bar(30003, 30010, 30008);
        bar(29980, 30035, 30000);
        assertThat(position()).isZero();
        assertThat(account.getRealizedPnL()).isNegative();
        assertThat(closed).hasSize(1);
    }

    @Test void t1WithoutAFillCancelsAndReleasesOnce() {
        bar(30010, 30031, 30028);
        assertThat(exec.getActiveOrdersList("MNQ")).isEmpty();
        assertThat(closed).hasSize(1);
        assertThat(account.getTradesToday()).isZero();
    }

    @Test void ttlCancelsRestingRungsAndKeepsThePosition() {
        bar(30003, 30010, 30008);
        minute = 89;
        bar(30006, 30010, 30008);
        assertThat(exec.getActiveOrdersList("MNQ")).isEmpty();
        assertThat(position()).isEqualTo(3);
        assertThat(closed).isEmpty();
        bar(30010, 30031, 30028);
        assertThat(position()).isEqualTo(1);
    }

    @Test void flattenTimeCancelsAndCloses() {
        bar(30003, 30010, 30008);
        minute = 344;   // 14:45 CT
        bar(30006, 30010, 30008);
        oneTrade(3 * 4 * 2.0);
    }

    @Test void pauseCancelsAnUnfilledLadder() {
        exec.cancelLadders("engine paused");
        assertThat(exec.getActiveOrdersList("MNQ")).isEmpty();
        assertThat(closed).hasSize(1);
        bar(29990, 30010, 30000);
        assertThat(position()).isZero();
    }
}
