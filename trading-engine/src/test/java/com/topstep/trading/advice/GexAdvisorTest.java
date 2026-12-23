package com.topstep.trading.advice;

import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.gex.GexStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Synthetic numbers. Ratio 1.01: index 20000 = futures 20200. */
class GexAdvisorTest {
    private static final Instant AS_OF = Instant.parse("2026-12-22T14:00:00Z");
    private static final Instant AT = AS_OF.plusSeconds(3600);

    @TempDir Path dir;

    /** Levels given in futures points; "" = unknown. */
    private GexAdvisor advisor(double netGex, Object call, Object put, Object flip) {
        Path f = dir.resolve("g" + System.nanoTime() + ".csv");
        try {
            Files.writeString(f, "asOf,underlying,spot,futuresPrice,netGex,callWall,putWall,flip\n" + AS_OF + ",NDX,20000,20200,"
                    + netGex + "," + index(call) + "," + index(put) + "," + index(flip) + "\n");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        GexStore store = new GexStore(f);
        store.refresh();
        return new GexAdvisor(store);
    }

    private static String index(Object futures) {
        return futures instanceof Number n ? String.valueOf(n.doubleValue() / 1.01) : "";
    }

    private static SetupSnapshot setup(OrderSide side, double entry, double t1, double target, Instant at) {
        double stop = side == OrderSide.BUY ? entry - 30 : entry + 30;
        return new SetupSnapshot("MNQ", side, at, entry, stop, t1, target,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN, 6, Map.of());
    }

    private static final SetupSnapshot LONG = setup(OrderSide.BUY, 20200, 20250, 20300, AT);
    private static final SetupSnapshot SHORT = setup(OrderSide.SELL, 20200, 20150, 20100, AT);

    @Test
    void negativeGammaHalvesBothSidesAndLeavesTheTarget() {
        for (SetupSnapshot s : List.of(LONG, SHORT)) {
            Advice a = advisor(-5, 20280, 20120, 20210).advise(s);
            assertThat(a.sizeMultiplier()).isEqualTo(0.5);
            assertThat(a.skip()).isFalse();
            assertThat(a.targetOverride()).isNaN();
            assertThat(a.features()).containsEntry("gex.netSign", -1.0);
        }
    }

    @Test
    void positiveGammaStopsOneTickBeforeTheWallBothWays() {
        Advice up = advisor(5, 20280, 20120, "").advise(LONG);
        Advice down = advisor(5, 20280, 20120, "").advise(SHORT);
        assertThat(up.targetOverride()).isEqualTo(20279.75);
        assertThat(down.targetOverride()).isEqualTo(20120.25);
        assertThat(up.sizeMultiplier()).isEqualTo(1.0);
        // off-grid wall: the target stays on the tick grid and at least one tick short
        assertThat(advisor(5, 20280.1, "", "").advise(LONG).targetOverride()).isEqualTo(20279.75);
        assertThat(advisor(5, "", 20119.9, "").advise(SHORT).targetOverride()).isEqualTo(20120.25);
    }

    @Test
    void targetBoundaries() {
        assertThat(target(20250.25)).isEqualTo(20250.0);   // exactly T1 is allowed
        assertThat(target(20250.0)).isNaN();               // wall at T1
        assertThat(target(20250.1)).isNaN();               // one tick before it would be closer than T1
        assertThat(target(20230)).isNaN();                 // before T1
        assertThat(target(20299.75)).isEqualTo(20299.5);
        assertThat(target(20300.5)).isNaN();               // beyond the final target
        assertThat(target(20100)).isNaN();                 // behind the entry
    }

    private double target(double wall) { return advisor(5, wall, "", "").advise(LONG).targetOverride(); }

    @Test
    void nearestQualifyingWallWins() {
        assertThat(advisor(5, 20280, 20260, "").advise(LONG).targetOverride()).isEqualTo(20259.75);
        assertThat(advisor(5, 20280, 20230, "").advise(LONG).targetOverride()).isEqualTo(20279.75);
    }

    @Test
    void unknownT1OrZeroGammaMovesNothing() {
        assertThat(advisor(5, 20280, "", "").advise(setup(OrderSide.BUY, 20200, Double.NaN, 20300, AT)).targetOverride()).isNaN();
        Advice a = advisor(0, 20280, "", "").advise(LONG);
        assertThat(a.targetOverride()).isNaN();
        assertThat(a.sizeMultiplier()).isEqualTo(1.0);
    }

    @Test
    void features() {
        var f = advisor(5, 20210, 20120, 20000).advise(LONG).features();
        assertThat(f.get("gex.callWallTicks")).isCloseTo(40, within(1e-6));
        assertThat(f.get("gex.putWallTicks")).isCloseTo(-320, within(1e-6));
        assertThat(f.get("gex.distToFlipPct")).isCloseTo(1.0, within(1e-9));
        assertThat(f).containsEntry("gex.entryAtWall", 0.0);
        assertThat(advisor(5, 20205, "", "").advise(LONG).features()).containsEntry("gex.entryAtWall", 1.0);     // 20 ticks
        assertThat(advisor(5, 20205.25, "", "").advise(LONG).features()).containsEntry("gex.entryAtWall", 0.0);  // 21 ticks
        assertThat(advisor(5, "", "", "").advise(LONG).features()).containsOnlyKeys("gex.netSign");
    }

    @Test
    void missingStaleFutureAndOtherSymbolsPass() {
        GexAdvisor g = advisor(-5, 20280, 20120, "");
        assertThat(size(g, AS_OF)).isEqualTo(0.5);
        assertThat(size(g, AS_OF.minusMillis(1))).isEqualTo(1.0);
        assertThat(size(g, AS_OF.plus(Duration.ofHours(30)))).isEqualTo(0.5);
        assertThat(size(g, AS_OF.plus(Duration.ofHours(30)).plusMillis(1))).isEqualTo(1.0);
        assertThat(size(new GexAdvisor((GexStore) null), AT)).isEqualTo(1.0);
        SetupSnapshot gold = new SetupSnapshot("MGC", OrderSide.BUY, AT, 4000, 3990, 4010, 4020, 0, 0, 0, 0, 1, Map.of());
        assertThat(g.advise(gold).features()).isEmpty();
    }

    private static double size(GexAdvisor g, Instant at) {
        return g.advise(setup(OrderSide.BUY, 20200, 20250, 20300, at)).sizeMultiplier();
    }

    @Test
    void offByDefaultTouchesNoFileAndTheChainIsUnchanged() {
        assertThat(new GexAdvisor().advise(LONG).reason()).isEqualTo("no gamma data");
        assertThat(Advisors.defaultChain().evaluate(LONG)).isSameAs(AdvisorChain.Result.UNCHANGED);
    }
}
