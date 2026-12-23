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
import java.util.ArrayList;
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
        h.flatAndBooked();
        h.now += 61_000;
        h.brackets.reconcileWithBroker();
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
        again.ladders.recoverOnStartup();
        assertThat(again.broker.limits(OrderSide.BUY)).isZero();
        int placed = again.broker.ops.size();
        again.brackets.reconcileOnStartup();
        assertThat(again.broker.ops).as("both ladder stops are kept as they are").hasSize(placed);
        again.check();
        assertThat(again.broker.position).isEqualTo(5);
        assertThat(Files.readAllLines(dir.resolve("ladder.txt"))).allMatch(l -> l.startsWith("EXIT "));
        again.trade(29982);
        assertThat(again.broker.position).isZero();
        assertThat(again.closed).hasSize(1);
    }

    private LadderHarness allIn(String file) {
        LadderHarness x = new LadderHarness(dir.resolve(file));
        x.broker.price = 30012;
        x.submit(longPlan());
        x.trade(30004);
        x.trade(30000);
        x.trade(29996);
        assertThat(x.broker.position).isEqualTo(6);
        return x;
    }

    /** T1 and every stop fill before the first callback: the account is short 3 and must be flat right away. */
    @Test void stopAndTargetInOnePollEndsFlat() {
        for (int seed = 0; seed < 200; seed++) {
            LadderHarness x = allIn("both" + seed);
            Random r = new Random(seed);
            boolean targetFirst = seed % 2 == 0;
            if (targetFirst) x.broker.fillAll(1, OrderSide.SELL, 30030, 30030);
            x.broker.fillAll(4, OrderSide.SELL, Double.NaN, 29980);
            if (!targetFirst) x.broker.fillAll(1, OrderSide.SELL, 30030, 30030);
            x.broker.price = 29980;
            assertThat(x.broker.position).isEqualTo(-3);
            x.broker.deliver(r);
            x.flatAndBooked();
            assertThat(x.account.getTradesToday()).isEqualTo(1);
            assertThat(x.closed).hasSize(1);
            x.passSeconds(6);
            x.passSeconds(6);
            x.flatAndBooked();
        }
    }

    @Test void aLaggingViewStillFindsTheReversalAndClosesItOnce() {
        LadderHarness x = allIn("lag");
        x.broker.stale = new com.topstep.trading.connector.BracketBroker.BrokerPosition(SYM, "C", true, 6, 30001);
        x.broker.fillAll(1, OrderSide.SELL, 30030, 30030);
        x.broker.fillAll(4, OrderSide.SELL, Double.NaN, 29980);
        x.broker.deliver(null);
        assertThat(x.broker.position).isEqualTo(-3);
        x.broker.stale = null;
        x.now += 5_000;
        x.ladders.poll();
        x.broker.deliver(null);
        x.flatAndBooked();
        x.broker.stale = new com.topstep.trading.connector.BracketBroker.BrokerPosition(SYM, "C", false, 3, 29980);
        x.ladders.poll();                                           // the view still shows what was just closed
        x.broker.deliver(null);
        assertThat(x.broker.position).isZero();
    }

    @Test void aLargerOppositePositionIsNotOurs() {
        LadderHarness x = allIn("owner");
        x.broker.fillAll(4, OrderSide.SELL, Double.NaN, 29980);
        x.broker.position = -45;
        x.broker.deliver(null);
        assertThat(x.broker.ops).noneMatch(o -> o.startsWith("MARKET"));
        assertThat(x.broker.position).isEqualTo(-45);
    }

    @Test void partiallyFilledTargetShrinksTheStopsAtOnce() {
        LadderHarness x = allIn("part");
        String t1 = x.broker.book.values().stream().filter(o -> o.type == 1 && o.price == 30030 && o.left > 1)
                .findFirst().orElseThrow().id;
        x.broker.price = 30029;
        x.broker.fill(t1, 1, 30030);
        x.settle();
        assertThat(x.broker.stops(OrderSide.SELL)).isEqualTo(5);
        x.trade(29980);
        x.flatAndBooked();
        assertThat(x.account.getTradesToday()).isEqualTo(1);
    }

    @Test void partiallyFilledStopKeepsTheRestProtected() {
        LadderHarness x = allIn("partstop");
        String stop = x.broker.book.values().stream().filter(o -> o.type == 4 && o.left == 3).findFirst().orElseThrow().id;
        x.broker.price = 29983;
        x.broker.fill(stop, 1, 29982);
        x.settle();
        assertThat(x.broker.position).isEqualTo(5);
        assertThat(x.broker.limits(OrderSide.SELL)).isZero();
        x.trade(29981);
        x.flatAndBooked();
        assertThat(x.account.getTradesToday()).isEqualTo(1);
    }

    /** The stops filled, the broker still shows the position and refuses a new stop: selling again would reverse. */
    @Test void refusedStopOnAStaleViewSellsNothing() {
        LadderHarness x = allIn("stale");
        x.broker.stale = new com.topstep.trading.connector.BracketBroker.BrokerPosition(SYM, "C", true, 6, 30001);
        x.broker.fillAll(4, OrderSide.SELL, Double.NaN, 29980);
        x.now += 6_000;                                             // past the acknowledgement grace of the stops
        x.brackets.reconcileWithBroker();
        assertThat(x.broker.ops).anyMatch(o -> o.startsWith("REJECT")).noneMatch(o -> o.startsWith("MARKET"));
        x.broker.stale = null;
        x.now += 6_000;
        x.ladders.poll();                                           // grace over: the broker is flat, so nothing to flatten
        x.broker.deliver(null);
        assertThat(x.broker.ops).noneMatch(o -> o.startsWith("MARKET"));
        x.flatAndBooked();
        assertThat(x.closed).hasSize(1);
    }

    @Test void targetsLeftByACrashAreCancelledOnceTheBrokerIsFlat() {
        LadderHarness x = allIn("crash");
        x.broker.callbacks.clear();
        x.broker.fillAll(4, OrderSide.SELL, Double.NaN, 29980);     // stopped out while the engine was down
        x.broker.callbacks.clear();
        x.broker.book.put("9", new LadderHarness.Resting("9", 1, OrderSide.BUY, 2, 29000, null));   // the owner's
        LadderHarness again = new LadderHarness(dir.resolve("crash"), x.broker);
        again.ladders.recoverOnStartup();
        again.brackets.reconcileOnStartup();
        assertThat(again.broker.book.keySet()).containsExactly("9");
    }

    @Test void targetsSurviveACrashWhileThePositionIsOpen() {
        LadderHarness x = allIn("crash2");
        x.broker.callbacks.clear();
        LadderHarness again = new LadderHarness(dir.resolve("crash2"), x.broker);
        again.ladders.recoverOnStartup();
        again.brackets.reconcileOnStartup();
        again.check();
        assertThat(again.broker.limits(OrderSide.SELL)).isEqualTo(6);
        again.trade(29980);
        assertThat(again.broker.position).isZero();
        assertThat(again.broker.book).isEmpty();
    }

    @Test void anEntryBlockCancelsRestingRungsAndKeepsThePosition() {
        h.submit(longPlan());
        h.trade(30004);
        h.ladders.setEntryBlock(t -> "news: CPI at 08:30 ET");
        h.passSeconds(5);
        assertThat(h.broker.limits(OrderSide.BUY)).isZero();
        assertThat(h.broker.position).isEqualTo(3);
        LadderHarness flat = new LadderHarness(dir.resolve("blocked"));
        flat.submit(longPlan());
        flat.ladders.setEntryBlock(t -> "news: CPI at 08:30 ET");
        flat.passSeconds(5);
        flat.passSeconds(5);
        assertThat(flat.unfilled).singleElement().asString().contains("CPI");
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

    /**
     * Entries, targets and stops fill (partly) in one batch before anything is reported, as in a spike within
     * one order poll. Once callbacks and the periodic passes ran, nothing may be reversed or oversold.
     */
    @Test void ordersFillingInOneUnreportedBatchSettleClean() {
        for (int seed = 0; seed < Integer.getInteger("chaos.seeds", 300); seed++) {
            Random r = new Random(seed);
            LadderHarness x = new LadderHarness(dir.resolve("c" + seed));
            try {
                x.broker.price = 30012;
                x.submit(longPlan());
                for (int i = 0; i < 25; i++) {
                    int k = r.nextInt(10);
                    if (k < 4) {
                        x.broker.trade(x.broker.price + (r.nextInt(41) - 21) / 2.0);
                    } else if (k < 8) {
                        // several orders fill (partly) before anything is reported; price ends somewhere
                        int n = 1 + r.nextInt(4);
                        boolean stopHit = false;
                        for (int j = 0; j < n; j++) {
                            var all = new ArrayList<>(x.broker.book.values());
                            if (all.isEmpty()) break;
                            var o = all.get(r.nextInt(all.size()));
                            int q = 1 + r.nextInt(o.left);
                            stopHit |= o.type == 4;
                            x.broker.fill(o.id, q, o.price);
                        }
                        if (stopHit) {
                            for (var o : new ArrayList<>(x.broker.book.values())) if (o.type == 4) x.broker.fill(o.id, o.left, 29980);
                            x.broker.price = 29975;
                        } else x.broker.price = 30012;
                    } else if (k == 8) {
                        x.brackets.reconcileWithBroker();
                    } else {
                        x.now += r.nextInt(8000); x.ladders.poll();
                    }
                    x.broker.deliver(r);
                    for (int t = 0; t < 3; t++) { x.now += 6_000; x.ladders.poll(); x.broker.deliver(r); }
                    x.brackets.reconcileWithBroker(); x.broker.deliver(r);
                    x.now += 31_000; x.ladders.poll(); x.brackets.reconcileWithBroker(); x.broker.deliver(r);
                    assertThat(x.broker.position).as("not short after settling, step " + i).isGreaterThanOrEqualTo(0);
                    assertThat(x.broker.stops(OrderSide.SELL)).as("stops == position, step " + i).isEqualTo(x.broker.position);
                    assertThat(x.broker.stops(OrderSide.BUY)).isZero();
                    assertThat(x.broker.limits(OrderSide.SELL)).as("targets <= position, step " + i).isLessThanOrEqualTo(x.broker.position);
                }
                x.broker.trade(29900);
                x.broker.deliver(r);
                x.now += 2 * 3_600_000;
                for (int t = 0; t < 4; t++) { x.now += 31_000; x.ladders.poll(); x.brackets.reconcileWithBroker(); x.broker.deliver(r); }
                x.flatAndBooked();
                assertThat(x.critical).isEmpty();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + " " + x.broker.ops, e);
            }
        }
    }

    /** A rung, the stop and the target of an earlier rung in one batch: flat at the broker, one contract sold twice. */
    @Test void rungStopAndTargetInOneBatchEndFlatEvenWithALaggingView() {
        for (boolean lag : new boolean[] {false, true}) {
            LadderHarness x = new LadderHarness(dir.resolve("batch" + lag));
            x.submit(longPlan());
            x.broker.fill("102", 1, 29996);
            x.settle();
            x.broker.fill("100", 1, 30004);
            x.broker.fill("103", 1, 29982);
            x.broker.fill("104", 1, 30060);
            if (lag) x.broker.showFlat = true;
            x.broker.price = 29980;
            x.broker.deliver(null);
            if (lag) {
                assertThat(x.broker.position).isEqualTo(-1);
                x.broker.showFlat = false;
                x.now += 5_000;
                x.ladders.poll();
                x.broker.deliver(null);
            }
            assertThat(x.broker.position).isZero();
            x.passSeconds(6);
            x.passSeconds(6);
            x.flatAndBooked();
        }
    }

    @Test void refusedBreakevenWithoutAMatchingSetOfStopsStaysExact() {
        LadderPlan twoTwo = new LadderPlan(OrderSide.BUY, 29982, 30030, 30060, List.of(new EntryLadder.Rung(30004, 2),
                new EntryLadder.Rung(30000, 2)));
        h.submit(twoTwo);
        h.trade(30004);
        h.trade(30000);
        String part = h.broker.book.values().stream().filter(o -> o.type == 1 && o.price == 30030).findFirst().orElseThrow().id;
        h.broker.price = 30029;
        h.broker.rejectStops = 3;                                   // T1's first contract: no breakeven stop
        h.broker.fill(part, 1, 30030);
        h.settle();
        assertThat(h.broker.position).isEqualTo(3);
        h.trade(29982);
        h.flatAndBooked();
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
                case 6 -> {   // part of a target or stop fills
                    var o = x.broker.book.values().stream().filter(b -> b.side == OrderSide.SELL && b.left > 1)
                            .skip(r.nextInt(3)).findFirst();
                    if (o.isPresent() && Math.abs(o.get().price - x.broker.price) < 12) {
                        x.broker.price = o.get().price + (o.get().type == 4 ? 0.25 : -0.25);
                        x.broker.fill(o.get().id, 1, o.get().price);
                    }
                }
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
        x.flatAndBooked();
        assertThat(x.ladders.isActive(SYM)).isFalse();
        assertThat(x.closed.size() + x.unfilled.size()).as("strategy released exactly once").isEqualTo(1);
        assertThat(x.account.getTradesToday()).isEqualTo(x.closed.size());
        assertThat(x.critical).isEmpty();
    }
}
