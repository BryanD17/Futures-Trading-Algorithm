package com.topstep.trading;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.entry.LadderPlan;
import com.topstep.trading.execution.BracketOrderManager;
import com.topstep.trading.strategy.TradeTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Random;

import static com.topstep.trading.LadderHarness.SYM;
import static com.topstep.trading.LadderHarness.longPlan;
import static org.assertj.core.api.Assertions.assertThat;

/** V7: a laddered LIVE entry. LadderHarness.check() asserts stop quantity == position after every event. */
class LiveLadderTest {

    @TempDir Path dir;
    LadderHarness h;

    @BeforeEach void setUp() { h = new LadderHarness(dir.resolve("ladder.txt")); }

    private void oneTrade(double pnl) {
        assertThat(h.broker.position).isZero();
        assertThat(h.broker.book).isEmpty();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
        assertThat(h.closed).hasSize(1);
        assertThat(h.exec.getCompletedTrades()).hasSize(1);
        assertThat(h.account.getRealizedPnL()).isCloseTo(pnl, org.assertj.core.data.Offset.offset(1e-6));
        h.passSeconds(10);
        assertThat(h.ladders.isActive(SYM)).isFalse();
        assertThat(h.unfilled).isEmpty();
        assertThat(h.closed).hasSize(1);
        assertThat(dir.resolve("ladder.txt")).doesNotExist();
    }

    @Test void nearMissOnlyFirstRungFillsThenTargets() {
        h.submit(longPlan());
        h.trade(30004);
        assertThat(h.broker.position).isEqualTo(3);
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(3);
        h.trade(30030);                                             // T1: 2 out, rungs 1 + 2 cancelled, breakeven
        assertThat(h.broker.position).isEqualTo(1);
        assertThat(h.broker.limits(OrderSide.BUY)).isZero();
        assertThat(h.brackets.getBracket(SYM).stopPrice).isEqualTo(30004.5);
        h.trade(30060);
        oneTrade((2 * 26 + 56) * 2.0);
    }

    @Test void allFillThenStop() {
        h.submit(longPlan());
        h.trade(30004);
        h.trade(30000);
        h.trade(29996);
        BracketOrderManager.BracketOrder b = h.brackets.getBracket(SYM);
        assertThat(b.entryPrice).isEqualTo((3 * 30004.0 + 2 * 30000 + 29996) / 6);
        assertThat(h.broker.limits(OrderSide.SELL)).isEqualTo(6);
        assertThat(h.broker.ops.stream().filter(o -> o.contains("@ 30030.0")).mapToInt(o -> Integer.parseInt(o.split(" ")[4])).sum()).isEqualTo(3);
        h.trade(29982);
        oneTrade(-(3 * 22 + 2 * 18 + 14) * 2.0);
    }

    @Test void breakevenUsesTheAverageOfWhatFilled() {
        h.submit(longPlan());
        h.trade(30000);
        assertThat(h.broker.position).isEqualTo(5);
        h.trade(30030);
        assertThat(h.broker.position).isEqualTo(2);
        assertThat(h.brackets.getBracket(SYM).stopPrice).isEqualTo((3 * 30004.0 + 2 * 30000) / 5 + 0.5);
        h.trade(30002);
        assertThat(h.broker.position).isZero();
        oneTrade(3 * (30030 - 30002.4) * 2 + 2 * (30002 - 30002.4) * 2);
    }

    @Test void callbacksOutOfOrderAndOneGapThroughEverything() {
        h.submit(longPlan());
        h.broker.trade(29996);                                      // all three rungs in one print
        h.broker.deliver(new Random(3));
        h.check();
        assertThat(h.broker.position).isEqualTo(6);
        h.trade(29980);
        assertThat(h.broker.position).isZero();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    @Test void gapThroughRungsAndStopFlattensWhatCannotBeProtected() {
        h.submit(longPlan());
        h.trade(30004);
        h.broker.trade(29970);                                      // rungs 1 + 2 fill, the first stop fills, price is beyond the stop
        h.settle();
        assertThat(h.broker.position).isZero();
        h.passSeconds(10);
        assertThat(h.ladders.isActive(SYM)).isFalse();
        assertThat(h.broker.book).isEmpty();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    @Test void partialFillsOfOneRungAreProtectedIncrementByIncrement() {
        h.submit(longPlan());
        String rung0 = h.broker.book.keySet().iterator().next();
        h.broker.fill(rung0, 1, 30004);
        h.settle();
        assertThat(h.broker.position).isEqualTo(1);
        assertThat(h.brackets.getBracket(SYM).breakevenTriggerPrice).isEqualTo(30030);
        h.broker.fill(rung0, 2, 30004);
        h.settle();
        assertThat(h.broker.position).isEqualTo(3);
        assertThat(h.brackets.getBracket(SYM).isSingleContractRunner).isFalse();
        h.trade(30030);
        h.trade(30060);
        oneTrade((2 * 26 + 56) * 2.0);
    }

    @Test void rungFillingWhileT1CancelsItIsClosedNotJoined() {
        h.submit(longPlan());
        h.trade(30004);
        String rung1 = h.broker.book.values().stream().filter(r -> r.price == 30000).findFirst().orElseThrow().id;
        h.broker.trade(30030);
        h.broker.fill(rung1, 2, 30000);                             // filled at the broker before the cancel went out
        h.settle();
        assertThat(h.broker.position).isEqualTo(1);
        h.trade(30060);
        assertThat(h.broker.position).isZero();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
        assertThat(h.closed).hasSize(1);
        assertThat(h.exec.getCompletedTrades()).hasSize(1);
    }

    @Test void oneRejectedRungLeavesTheOthersWorking() {
        h.broker.rejectEntries = 1;
        h.submit(longPlan());
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(3);
        h.trade(30000);
        assertThat(h.broker.position).isEqualTo(2);
        h.trade(30030);
        h.trade(30060);
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    @Test void nothingIsSentWhenPriceIsAlreadyBeyondTheStop() {
        h.exec.onNewCandle(new Candle(SYM, Instant.ofEpochMilli(LadderHarness.T0), 29980, 29982, 29970, 29971, 1));
        h.submit(longPlan());
        assertThat(h.broker.ops).isEmpty();
        assertThat(h.unfilled).hasSize(1);
        assertThat(h.ladders.isActive(SYM)).isFalse();
    }

    @Test void everyRungRejectedReleasesTheStrategy() {
        h.broker.rejectEntries = 3;
        h.submit(longPlan());
        assertThat(h.unfilled).hasSize(1);
        assertThat(h.ladders.isActive(SYM)).isFalse();
    }

    @Test void orderThatExistsAlthoughTheSubmitFailedIsCancelled() {
        h.broker.acceptButThrow = true;
        h.submit(longPlan());
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(3);    // 2 + 1, not 6
    }

    @Test void ttlCancelsAnUnfilledLadderAndReleasesOnce() {
        h.submit(longPlan());
        h.passSeconds(89 * 60);
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(6);
        h.passSeconds(60);
        assertThat(h.broker.book).isEmpty();
        h.passSeconds(5);
        assertThat(h.unfilled).hasSize(1);
        assertThat(h.account.getTradesToday()).isZero();
        h.passSeconds(5);
        assertThat(h.unfilled).hasSize(1);
    }

    @Test void ttlKeepsTheOpenPosition() {
        h.submit(longPlan());
        h.trade(30004);
        h.passSeconds(90 * 60);
        assertThat(h.broker.position).isEqualTo(3);
        assertThat(h.broker.limits(OrderSide.BUY)).isZero();
        h.passSeconds(5);
        h.trade(30030);
        h.trade(30060);
        oneTrade((2 * 26 + 56) * 2.0);
    }

    @Test void noEntryBlockCancels() {
        h.submit(longPlan());
        h.now = Instant.parse("2026-09-28T19:45:00Z").toEpochMilli();   // 14:45 CT
        h.passSeconds(0);
        assertThat(h.broker.book).isEmpty();
    }

    @Test void t1WithoutAFillEndsTheSetup() {
        h.submit(longPlan());
        h.ladders.onCandle(new Candle(SYM, Instant.ofEpochMilli(LadderHarness.T0 + 60_000), 30020, 30031, 30010, 30030, 1));
        h.settle();
        assertThat(h.broker.book).isEmpty();
        h.passSeconds(5);
        assertThat(h.unfilled).hasSize(1);
    }

    @Test void setupInvalidatedDoesNotReleaseASecondTime() {
        h.submit(longPlan());
        h.ladders.cancel(SYM, "setup INVALIDATED", false);
        h.settle();
        h.passSeconds(5);
        assertThat(h.ladders.isActive(SYM)).isFalse();
        assertThat(h.unfilled).isEmpty();
    }

    @Test void partialFillHiddenByACancelIsFoundAndClosed() {
        h.submit(longPlan());
        String rung0 = h.broker.book.keySet().iterator().next();
        h.broker.fill(rung0, 1, 30004, false);                      // the broker never reports this contract
        h.ladders.cancel(SYM, "engine paused", true);
        h.broker.deliver(null);
        h.passSeconds(3);
        assertThat(h.broker.position).isZero();
        assertThat(h.closed).hasSize(1);
        assertThat(h.unfilled).isEmpty();
    }

    @Test void missedFillCallbackIsProtectedByTheSync() {
        h.submit(longPlan());
        h.broker.fill(h.broker.book.keySet().iterator().next(), 3, 30004, false);
        h.passSeconds(15);
        assertThat(h.broker.position).isEqualTo(3);
        assertThat(h.broker.stops(OrderSide.SELL)).isEqualTo(3);
    }

    @Test void failedCancelIsRetried() {
        h.submit(longPlan());
        h.broker.failCancels = 2;
        h.ladders.cancel(SYM, "engine paused", true);
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(5);
        h.passSeconds(5);
        assertThat(h.broker.book).isEmpty();
        h.passSeconds(5);
        assertThat(h.unfilled).hasSize(1);
    }

    @Test void stopThatCannotBePlacedMeansNoPosition() {
        h.submit(longPlan());
        h.broker.rejectStops = 100;
        h.trade(30004);
        assertThat(h.broker.position).isZero();
        assertThat(h.broker.limits(OrderSide.BUY)).isZero();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
        assertThat(h.closed).hasSize(1);
    }

    @Test void unprotectedAndUnclosableIsCritical() {
        h.submit(longPlan());
        h.broker.rejectStops = 100;
        h.broker.failMarket = 3;
        h.broker.trade(30004);
        h.broker.deliver(null);
        assertThat(h.critical).hasSize(1);
    }

    @Test void breakevenStopRefusedKeepsExactProtection() {
        h.submit(longPlan());
        h.trade(29996);
        assertThat(h.broker.position).isEqualTo(6);
        h.broker.rejectStops = 3;
        h.trade(30030);                                             // 3 out; legs 2 + 1 or 3 stay
        assertThat(h.broker.position).isEqualTo(3);
        h.trade(29982);
        assertThat(h.broker.position).isZero();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    @Test void flattenWhileRungsRestLeavesNothing() {
        h.submit(longPlan());
        h.trade(30004);
        synchronized (h.ladders.lock()) {
            h.ladders.beforeFlatten("kill switch");
            h.brackets.cancelBracket(SYM, "kill switch");
            h.account.closePosition(SYM);
            h.broker.position = 0;
        }
        h.settle();
        assertThat(h.broker.book).isEmpty();
        h.passSeconds(5);
        assertThat(h.ladders.isActive(SYM)).isFalse();
        assertThat(h.broker.position).isZero();
    }

    @Test void onlyAHigherTierReplacesAnUnfilledLadder() {
        h.submit(longPlan());
        assertThat(h.ladders.makeWay(SYM, TradeTier.TIER_2)).isFalse();
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(6);
        assertThat(h.ladders.makeWay(SYM, TradeTier.TIER_3)).isTrue();
        assertThat(h.broker.book).isEmpty();
        assertThat(h.unfilled).as("the new signal owns the latch").isEmpty();
        h.submit(longPlan());
        h.trade(30004);
        assertThat(h.ladders.makeWay(SYM, TradeTier.TIER_4)).as("a position is never replaced").isFalse();
        assertThat(h.broker.limits(OrderSide.BUY)).isEqualTo(3);
    }

    @Test void crashWithRestingRungsCancelsThemAndKeepsThePositionProtected() throws Exception {
        h.submit(longPlan());
        h.trade(30000);
        assertThat(Files.readAllLines(dir.resolve("ladder.txt"))).isNotEmpty();
        // New process, same broker.
        LadderHarness again = new LadderHarness(dir.resolve("ladder.txt"), h.broker);
        System.setProperty("entry.ladder.enabled", "true");
        try {
            again.ladders.recoverOnStartup();
            assertThat(again.broker.limits(OrderSide.BUY)).isZero();
            int placed = again.broker.ops.size();
            again.brackets.reconcileOnStartup();
            assertThat(again.broker.ops).as("both ladder stops are kept as they are").hasSize(placed);
        } finally {
            System.clearProperty("entry.ladder.enabled");
        }
        again.check();
        assertThat(again.broker.position).isEqualTo(5);
        assertThat(dir.resolve("ladder.txt")).doesNotExist();
        again.trade(29982);
        assertThat(again.broker.position).isZero();
        assertThat(again.closed).hasSize(1);
    }

    @Test void singleLimitFillingInPartsIsTakenOver() {
        LadderPlan one = new LadderPlan(OrderSide.BUY, 29982, 30030, 30060, List.of(new EntryLadder.Rung(30004, 5)));
        var signal = LadderHarness.signal(one, TradeTier.TIER_2);
        var order = com.topstep.trading.domain.Order.builder().orderId("7").symbol(SYM).side(OrderSide.BUY)
                .type(com.topstep.trading.domain.OrderType.LIMIT).quantity(5).limitPrice(30004.0).build();
        var updates = (com.topstep.trading.connector.OrderListener) (id, st, px, q) ->
                assertThat(h.ladders.onForeignUpdate(id, st, px, q)).isTrue();
        h.broker.book.put("7", new LadderHarness.Resting("7", 1, OrderSide.BUY, 5, 30004, updates));
        assertThat(h.ladders.takeOver(signal, order, one, 90)).isTrue();
        h.broker.fill("7", 2, 30004);
        h.settle();
        h.broker.fill("7", 3, 30004);
        h.settle();
        assertThat(h.broker.position).isEqualTo(5);
        h.trade(30030);
        h.trade(30060);
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    @Test void shortIsTheMirrorImage() {
        h.broker.price = 29980;
        h.submit(new LadderPlan(OrderSide.SELL, 30018, 29970, 29940, List.of(new EntryLadder.Rung(29996, 3),
                new EntryLadder.Rung(30000, 2), new EntryLadder.Rung(30004, 1))));
        h.trade(30000);
        assertThat(h.broker.position).isEqualTo(-5);
        h.trade(29970);
        h.trade(29940);
        assertThat(h.broker.position).isZero();
        assertThat(h.account.getTradesToday()).isEqualTo(1);
    }

    /**
     * Random markets, partial fills, shuffled callbacks, rejects, failed cancels, pauses and time. After every
     * event: stops == position, engine == broker, never on the wrong side; at the end one trade, one release.
     */
    @Test void randomEventSequencesNeverBreakTheInvariant() {
        for (int seed = 0; seed < Integer.getInteger("ladder.seeds", 500); seed++) {
            Random r = new Random(seed);
            LadderHarness x = new LadderHarness(dir.resolve("r" + seed));
            try {
                run(x, r);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + " " + x.broker.ops, e);
            }
        }
    }

    private void run(LadderHarness x, Random r) {
        x.broker.price = 30012;
        if (r.nextInt(6) == 0) x.broker.rejectEntries = 1;
        x.submit(longPlan());
        for (int i = 0; i < 60; i++) {
            switch (r.nextInt(14)) {
                case 0 -> {   // part of a resting entry fills at the current rung
                    var o = x.broker.book.values().stream().filter(b -> b.side == OrderSide.BUY && b.left > 1).findFirst();
                    if (o.isPresent()) {
                        x.broker.price = Math.min(x.broker.price, o.get().price + 0.25);
                        x.broker.fill(o.get().id, 1, o.get().price);
                    }
                }
                case 1 -> x.broker.rejectStops = r.nextInt(3);
                case 2 -> x.broker.failCancels = r.nextInt(2);
                case 3 -> { if (r.nextInt(5) == 0) x.ladders.cancel(SYM, "engine paused", true); }
                case 4 -> { x.now += r.nextInt(20_000); x.ladders.poll(); }
                case 5 -> x.brackets.reconcileWithBroker();
                default -> x.broker.trade(x.broker.price + (r.nextInt(41) - 21) / 2.0 * (r.nextInt(8) == 0 ? 3 : 1));
            }
            x.broker.deliver(r);
            assertThat(x.broker.position).as("never reversed").isGreaterThanOrEqualTo(0);
            x.broker.rejectStops = 0;
            if (x.broker.failCancels > 0) {
                x.broker.failCancels = 0;
                x.now += 6_000;      // past every grace window: the periodic pass repairs a failed cancel
                x.ladders.poll();
                x.brackets.reconcileWithBroker();
                x.broker.deliver(r);
            }
            x.check();
        }
        x.broker.trade(29900);
        x.broker.deliver(r);
        x.now += 2 * 3_600_000;
        for (int i = 0; i < 3; i++) { x.now += 6_000; x.ladders.poll(); x.broker.deliver(r); }
        x.check();
        assertThat(x.broker.position).isZero();
        assertThat(x.broker.book).isEmpty();
        assertThat(x.ladders.isActive(SYM)).isFalse();
        assertThat(x.closed.size() + x.unfilled.size()).as("strategy released exactly once").isEqualTo(1);
        assertThat(x.account.getTradesToday()).isEqualTo(x.closed.size());
        assertThat(x.critical).isEmpty();
    }
}
