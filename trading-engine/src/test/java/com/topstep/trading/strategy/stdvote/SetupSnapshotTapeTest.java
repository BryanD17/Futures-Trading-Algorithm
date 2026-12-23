package com.topstep.trading.strategy.stdvote;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.entry.EntryPlanner;
import com.topstep.trading.entry.LadderPlan;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.DefaultStrategyContext;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;

/** V7: every signal of the real tape carries a usable snapshot, and its ladder stays in zone and in budget. */
class SetupSnapshotTapeTest {

    @Test
    void everyTapeSignalCarriesItsZoneAndPlansALadderInsideIt() throws Exception {
        AccountState account = new AccountState(50_000.0);
        DefaultStrategyContext context = new DefaultStrategyContext(account);
        EventBus bus = new EventBus();
        ConcurrentLinkedQueue<StrategySignalEvent> queue = new ConcurrentLinkedQueue<>();
        bus.subscribe(StrategySignalEvent.class, queue::add);
        bus.start();
        List<StrategySignalEvent> signals = new ArrayList<>();
        try {
            StdvOteRunnerStrategy runner = new StdvOteRunnerStrategy("MNQ", "MES", bus);
            runner.initialize();
            List<Candle> smt = GoldenSignalExport.load("real_MES_1m.json", "MES");
            int si = 0;
            for (Candle c : GoldenSignalExport.load("real_MNQ_1m.json", "MNQ")) {
                while (si < smt.size() && !smt.get(si).getTimestamp().isAfter(c.getTimestamp())) runner.onCandle(smt.get(si++), context);
                context.setCurrentTime(c.getTimestamp());
                runner.onCandle(c, context);
                bus.awaitIdle(5_000);
                for (StrategySignalEvent s; (s = queue.poll()) != null; ) {
                    signals.add(s);
                    bus.publish(new PositionClosedEvent("MNQ", 0, false, Instant.now()));
                    bus.awaitIdle(5_000);
                }
            }
        } finally {
            bus.stop();
        }
        assertThat(signals).isNotEmpty();
        RiskLimits limits = RiskLimits.topstep50k();
        EntryPlanner planner = new EntryPlanner(new EntryPlanner.Settings(true, new int[] {3, 2, 1}, 90, 6), new AdvisorChain(List.of()));
        for (StrategySignalEvent s : signals) {
            SetupSnapshot x = s.getSnapshot();
            assertThat(x).isNotNull();
            assertThat(x.decisionTime()).isEqualTo(s.getCandleTime());
            assertThat(x.zoneLow()).isLessThanOrEqualTo(x.zoneHigh());
            assertThat(x.features()).containsKeys("core.raidScore", "core.atr", "core.rangeTicks", "core.session", "core.smt",
                    "core.minutesSinceSweep", "core.stopTicks", "core.rrT1", "core.hourEt", "core.riskFraction");
            assertThat(x.features().get("core.minutesSinceSweep")).as("no look-ahead").isNotNegative();
            Order o = Order.builder().symbol("MNQ").side(s.getSide()).type(OrderType.LIMIT).quantity(s.getQuantity())
                    .limitPrice(s.getEntryPrice()).build();
            LadderPlan p = planner.plan(s, o, 250, account, limits).plan();
            double risk = p.rungs().stream().mapToDouble(r -> r.quantity() * Math.abs(r.price() - p.stop()) * 2).sum();
            assertThat(risk).isLessThanOrEqualTo(250.001);
            assertThat(p.quantity()).isLessThanOrEqualTo(s.getQuantity());
            assertThat(p.rungs()).allSatisfy(r -> assertThat(r.price())
                    .isBetween(Math.min(x.entry(), Math.max(x.zoneLow(), x.oteLow())) - 0.25,
                            Math.max(x.entry(), Math.min(x.zoneHigh(), x.oteHigh())) + 0.25));
            System.out.println("[LADDER-TAPE] " + s.getCandleTime() + " " + s.getSide() + " qty " + s.getQuantity()
                    + " entry " + s.getEntryPrice() + " zone " + x.zoneLow() + "-" + x.zoneHigh() + " -> " + p);
        }
    }
}
