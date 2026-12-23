package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.entry.EntryLadder.Rung;
import com.topstep.trading.strategy.TradeTier;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Entry 100, stop 90, T1 120, final 130 (mirrored for shorts). Bars start at a chosen UTC minute. */
class FillModelTest {

    private static final double MIRROR = 200;
    private static final int NEVER = Integer.MAX_VALUE;

    /** ohlc rows, one per minute; bar 0 is the decision bar. */
    private static BarSeries bars(String start, boolean isLong, double[]... ohlc) {
        long t = Instant.parse(start).getEpochSecond();
        List<BarFiles.Raw> r = new ArrayList<>();
        for (double[] x : ohlc) {
            if (x != null) {
                r.add(isLong ? new BarFiles.Raw(t, "", x[0], x[1], x[2], x[3], 1)
                        : new BarFiles.Raw(t, "", MIRROR - x[0], MIRROR - x[2], MIRROR - x[1], MIRROR - x[3], 1));
            }
            t += 60;
        }
        return BarSeries.build("MNQ", r);
    }

    private static Setup setup(BarSeries b, boolean isLong) {
        double s = isLong ? 0 : MIRROR;
        double d = isLong ? 1 : -1;
        return new Setup(0, new SetupSnapshot("MNQ", isLong ? OrderSide.BUY : OrderSide.SELL, b.time(0), s + d * 100, s + d * 90,
                s + d * 120, s + d * 130, 0, 0, 0, 0, 3, Map.of()), TradeTier.TIER_2, 0, Map.of(), Map.of());
    }

    private static FillModel.Outcome one(boolean isLong, FillModel.Exit exit, int qty, String start, double[]... ohlc) {
        BarSeries b = bars(start, isLong, ohlc);
        Setup s = setup(b, isLong);
        return new FillModel(b, new FillModel.Params(1, 1, 90)).limits(s, List.of(new Rung(s.snap.entry(), qty)), exit,
                s.snap.target1(), s.snap.finalTarget(), NEVER);
    }

    private static final String TEN_ET = "2026-09-22T14:00:00Z";
    private static final double[] DECISION = {105, 106, 95, 105}; // trades through 100 BEFORE the order exists

    private static void both(FillModel.Exit exit, int qty, java.util.function.Consumer<FillModel.Outcome> check, double[]... ohlc) {
        check.accept(one(true, exit, qty, TEN_ET, ohlc));
        check.accept(one(false, exit, qty, TEN_ET, ohlc));
    }

    @Test
    void theDecisionBarNeverFillsAndATouchIsNotAFill() {
        both(FillModel.Exit.T1, 1, o -> assertThat(o.qty).isZero(), DECISION, new double[] {105, 106, 100, 105});
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.qty).isEqualTo(1);
            assertThat(o.entryBar).isEqualTo(1);
        }, DECISION, new double[] {105, 106, 99.75, 105});
    }

    @Test
    void entryAndStopInOneBarIsALoss() {
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.reason).isEqualTo("STOP");
            assertThat(o.points).isEqualTo(-10.25);
        }, DECISION, new double[] {105, 125, 90, 124});
    }

    @Test
    void stopWinsOverTargetInOneBarAndTheEntryBarCannotPayATarget() {
        both(FillModel.Exit.T1, 1, o -> assertThat(o.reason).isEqualTo("STOP"),
                DECISION, new double[] {105, 125, 99, 124}, new double[] {118, 125, 89, 100});
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.reason).isEqualTo("TARGET");
            assertThat(o.exitBar).isEqualTo(2);
            assertThat(o.points).isEqualTo(20);
        }, DECISION, new double[] {105, 125, 99, 118}, new double[] {118, 120.25, 110, 119});
    }

    @Test
    void aGapThroughTheStopFillsAtTheOpen() {
        both(FillModel.Exit.T1, 1, o -> assertThat(o.points).isEqualTo(-15.25),
                DECISION, new double[] {105, 106, 99, 101}, new double[] {85, 88, 84, 86});
    }

    @Test
    void liveBracketTakesPartialsThenBreakeven() {
        // TIER_2, 4 contracts: 2 at 1R (110), 1 at 2R, 1 at 3R; after the first the stop is entry + 2 ticks
        both(FillModel.Exit.LIVE, 4, o -> {
            assertThat(o.reason).isEqualTo("BREAKEVEN_STOP");
            assertThat(o.points).isEqualTo(2 * 10 + 2 * 0.25);
            assertThat(o.riskPoints).isEqualTo(40);
        }, DECISION, new double[] {105, 106, 99, 104}, new double[] {104, 111, 103, 108}, new double[] {108, 109, 100, 101});
    }

    @Test
    void ordersDieAfterTheirLifetime() {
        double[][] x = new double[100][];
        for (int i = 0; i < x.length; i++) x[i] = i == 91 ? new double[] {105, 106, 95, 105} : new double[] {105, 106, 104, 105};
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.qty).isZero();
            assertThat(o.reason).isEqualTo("TTL");
        }, x);
        x[90] = new double[] {105, 106, 95, 105}; // starts 89 min after the order was placed
        both(FillModel.Exit.T1, 1, o -> assertThat(o.entryBar).isEqualTo(90), x);
    }

    @Test
    void flatAt1445CtAndNoFillInsideTheBlock() {
        // decision bar 14:43 CT, next 14:44, next 14:45
        FillModel.Outcome o = one(true, FillModel.Exit.T1, 1, "2026-09-22T19:43:00Z", DECISION, new double[] {105, 106, 99, 104},
                new double[] {103, 125, 80, 90});
        assertThat(o.reason).isEqualTo("FLATTEN_1445CT");
        assertThat(o.points).isEqualTo(2.75);
        assertThat(one(true, FillModel.Exit.T1, 1, "2026-09-22T19:44:00Z", DECISION, new double[] {103, 125, 80, 90}).qty).isZero();
    }

    @Test
    void nothingIsHeldAcrossASessionHole() {
        double[][] x = new double[40][];
        x[0] = DECISION;
        x[1] = new double[] {105, 106, 99, 104};
        x[39] = new double[] {150, 151, 149, 150}; // 37 minutes later, far beyond the target
        FillModel.Outcome o = one(true, FillModel.Exit.T1, 1, TEN_ET, x);
        assertThat(o.reason).isEqualTo("SESSION_END");
        assertThat(o.points).isEqualTo(3.75);
    }

    @Test
    void ladderFillsRungByRungAndTheStopTakesAllOfThem() {
        BarSeries b = bars(TEN_ET, true, DECISION, new double[] {105, 106, 101, 102}, new double[] {102, 103, 89, 90});
        Setup s = setup(b, true);
        FillModel m = new FillModel(b, new FillModel.Params(1, 1, 90));
        FillModel.Outcome o = m.limits(s, List.of(new Rung(102, 3), new Rung(100, 2), new Rung(98, 1)), FillModel.Exit.LIVE, 120, 130, NEVER);
        assertThat(o.rungQty).containsExactly(3, 2, 1);
        assertThat(o.entryBar).isEqualTo(1);
        assertThat(o.riskPoints).isEqualTo(3 * 12 + 2 * 10 + 8);
        assertThat(o.points).isCloseTo(-(64 + 6 * 0.25), within(1e-9));
    }

    @Test
    void aTargetCancelsTheRemainingRungs() {
        BarSeries b = bars(TEN_ET, true, DECISION, new double[] {105, 106, 101, 104}, new double[] {104, 121, 103, 119}, new double[] {119, 119, 91, 95});
        Setup s = setup(b, true);
        FillModel.Outcome o = new FillModel(b, new FillModel.Params(1, 1, 90))
                .limits(s, List.of(new Rung(102, 3), new Rung(100, 2)), FillModel.Exit.T1, 120, 130, NEVER);
        assertThat(o.reason).isEqualTo("TARGET");
        assertThat(o.qty).isEqualTo(3);
    }

    @Test
    void aWithdrawnSetupCannotFillLater() {
        BarSeries b = bars(TEN_ET, true, DECISION, new double[] {105, 106, 101, 102}, new double[] {102, 103, 95, 99}, new double[] {99, 100, 98, 99});
        Setup s = setup(b, true);
        s.cancelBar = 1;
        FillModel.Outcome o = new FillModel(b, new FillModel.Params(1, 1, 90)).limits(s, List.of(new Rung(100, 1)), FillModel.Exit.T1, 120, 130, NEVER);
        assertThat(o.qty).isZero();
        assertThat(o.reason).isEqualTo("CANCELLED");
    }

    @Test
    void marketEntersAtTheCloseOfTheFiveMinuteBarHoldingTheDecision() {
        double[] flat = {105, 106, 104, 105};
        BarSeries b = bars("2026-09-22T14:02:00Z", true, flat, flat, new double[] {105, 108, 104, 107}, new double[] {90, 91, 85, 86}, flat);
        FillModel m = new FillModel(b, new FillModel.Params(1, 1, 90));
        Setup s = setup(b, true);
        assertThat(m.marketBar(s)).as("14:02 decides, 14:04 closes the bar").isEqualTo(2);
        assertThat(m.marketPrice(s, 2)).isEqualTo(107.25);
        FillModel.Outcome o = m.market(s, 2, 107.25, 1, FillModel.Exit.T1, 120, 130);
        assertThat(o.points).as("stop gapped: next open less a tick").isEqualTo(90 - 0.25 - 107.25);
        assertThat(o.riskPoints).isEqualTo(17.25);
    }

    @Test
    void anOrderThatArrivesPastItsLimitExecutesAtTheMarket() {
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.points).as("in at 95.25, out at 120").isEqualTo(24.75);
            assertThat(o.riskPoints).isEqualTo(10);
        }, DECISION, new double[] {95, 97, 94, 96}, new double[] {96, 121, 95, 119});
        // price already past the STOP: the live engine flattens at once; the cost is two slips, not the planned risk
        both(FillModel.Exit.T1, 1, o -> {
            assertThat(o.reason).isEqualTo("STOP");
            assertThat(o.points).isEqualTo(-0.5);
        }, DECISION, new double[] {85, 87, 84, 86});
    }
}
