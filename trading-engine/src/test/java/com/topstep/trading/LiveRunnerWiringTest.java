package com.topstep.trading;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** The real LiveEngineRunner, signal to fill, on a fake broker: no network, fixed clock, temporary store. */
class LiveRunnerWiringTest {
    static final Instant T0 = Instant.ofEpochMilli(LadderHarness.T0);   // 09:00 CT
    @TempDir Path dir;
    final LadderHarness.FakeBroker broker = new LadderHarness.FakeBroker();
    final List<PositionClosedEvent> closed = new CopyOnWriteArrayList<>();
    LiveEngineRunner runner;

    private void open(boolean ladder) {
        System.setProperty("entry.ladder.enabled", String.valueOf(ladder));
        runner = new LiveEngineRunner(50_000, ScalpConfig.activeRiskLimits(), broker, Clock.fixed(T0, ZoneOffset.UTC),
                dir.resolve("orders.txt"));
        WarmupGuard.Tracker ready = new WarmupGuard.Tracker(List.of(), 1);
        ready.beginLive();
        runner.openForSignals(ready);
        runner.getEventBusForTest().subscribe(PositionClosedEvent.class, closed::add);
    }

    @AfterEach void clear() {
        System.clearProperty("entry.ladder.enabled");
        if (runner != null) runner.getEventBusForTest().stop();
    }

    /** LONG 30000, stop 29985, T1 30030, final 30060, zone 29996-30004. */
    private void signal(int quantity) {
        StrategySignalEvent s = new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY,
                30000, 29985, 30060, "wiring", TradeTier.TIER_2, quantity, 4.0, null, false, T0);
        runner.handleStrategySignal(s.withSnapshot(new SetupSnapshot("MNQ", OrderSide.BUY, T0, 30000, 29985, 30030, 30060,
                29996, 30004, 29990, 30010, quantity, Map.of())));
    }

    private void trade(double px) {
        broker.trade(px);
        broker.deliver(null);
        assertThat(broker.stops(OrderSide.SELL)).as("%s", broker.ops).isEqualTo(broker.position);
    }

    private int enginePosition() {
        var p = runner.getAccountState().getPosition("MNQ");
        return p == null ? 0 : p.getQuantity();
    }

    @Test void ladderRestsScalesInPausesAndStopsOut() throws Exception {
        open(true);
        signal(6);
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(6);
        assertThat(runner.getExecutionEngine().getActiveOrdersList("MNQ")).hasSize(3);
        trade(30004);
        trade(30000);
        assertThat(broker.position).isEqualTo(5);
        assertThat(enginePosition()).isEqualTo(5);
        runner.pause();
        broker.deliver(null);
        assertThat(broker.limits(OrderSide.BUY)).isZero();
        assertThat(broker.stops(OrderSide.SELL)).isEqualTo(5);
        trade(29985);
        runner.getEventBusForTest().awaitIdle(5_000);
        assertThat(broker.position).isZero();
        assertThat(broker.book).isEmpty();
        assertThat(enginePosition()).isZero();
        assertThat(runner.getAccountState().getTradesToday()).isEqualTo(1);
        assertThat(closed).hasSize(1);
        assertThat(runner.getAccountState().getRealizedPnL()).isCloseTo(broker.cash * 2, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test void killSwitchClosesThePositionAndTheRestingRung() {
        open(true);
        signal(6);
        trade(30000);
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(1);
        runner.activateKillSwitch("test");
        broker.deliver(null);
        assertThat(broker.position).isZero();
        assertThat(broker.book).isEmpty();
        assertThat(enginePosition()).isZero();
        assertThat(broker.ops.stream().filter(o -> o.startsWith("MARKET"))).containsExactly("MARKET SELL 5");
    }

    @Test void flattenWithOnlyRestingRungsSendsNoMarketOrder() {
        open(true);
        signal(6);
        runner.flattenAllPositions("test");
        broker.deliver(null);
        assertThat(broker.book).isEmpty();
        assertThat(broker.ops).noneMatch(o -> o.startsWith("MARKET"));
    }

    @Test void flagsOffSendsOneLimitAndTheTierBracket() {
        open(false);
        List<String> follower = new CopyOnWriteArrayList<>();
        runner.setFollowerForTest(new com.topstep.trading.follower.LeaderEvents() {
            @Override public void onFill(String s, boolean isLong, int q, int net, double px, double stop, double target, Instant at) {
                follower.add("FILL " + q + "/" + net + " @ " + px + " stop " + stop + " target " + target);
            }
            @Override public void onReduced(String s, int net) { follower.add("REDUCED " + net); }
            @Override public void onStopChanged(String s, double stop) { follower.add("STOP " + stop); }
            @Override public void onClosed(String s, String why) { follower.add("CLOSED " + why); }
        });
        signal(5);
        assertThat(broker.ops).containsExactly("PLACE 100 BUY LIMIT 5 @ 30000.0");
        trade(30000);
        assertThat(broker.book.values().stream().map(r -> (r.type == BracketBroker.ORDER_TYPE_STOP ? "STOP " : "LIMIT ")
                + r.left + " @ " + r.price)).containsExactly("STOP 5 @ 29985.0", "LIMIT 3 @ 30015.0", "LIMIT 1 @ 30030.0",
                "LIMIT 1 @ 30045.0");
        assertThat(enginePosition()).isEqualTo(5);
        broker.price = 30014;
        trade(30015);
        assertThat(broker.position).isEqualTo(2);
        assertThat(broker.book.values().stream().filter(r -> r.type == BracketBroker.ORDER_TYPE_STOP).findFirst().orElseThrow().price)
                .isEqualTo(30000.5);
        trade(30000.5);
        assertThat(follower).containsExactly("FILL 5/5 @ 30000.0 stop 29985.0 target 30015.0", "REDUCED 2", "STOP 30000.5", "CLOSED stop");
    }
}
