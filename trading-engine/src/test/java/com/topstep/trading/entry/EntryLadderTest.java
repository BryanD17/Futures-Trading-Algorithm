package com.topstep.trading.entry;

import com.topstep.trading.domain.OrderSide;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class EntryLadderTest {
    private static final int[] FRONT = {3, 2, 1};

    private static double risk(List<EntryLadder.Rung> l, double stop) {
        return l.stream().mapToDouble(r -> r.quantity() * Math.abs(r.price() - stop) / 0.25 * 0.5).sum();
    }

    @Test
    void longPutsThreeOnThePriceReachedFirst() {
        var l = EntryLadder.plan(OrderSide.BUY, 30000, 29996, 30004, 29990, 30010, 29982, 6, FRONT, 0.25, 0.5, 250);
        assertThat(l).containsExactly(new EntryLadder.Rung(30004, 3), new EntryLadder.Rung(30000, 2), new EntryLadder.Rung(29996, 1));
        assertThat(risk(l, 29982)).isEqualTo(232.0);
    }

    @Test
    void splitTable() {
        int[][] want = {{1, 0, 0}, {1, 1, 0}, {1, 1, 1}, {2, 1, 1}, {2, 2, 1}, {3, 2, 1}};
        for (int q = 1; q <= 6; q++) assertThat(EntryLadder.split(q, FRONT)).containsExactly(want[q - 1]);
        assertThat(EntryLadder.split(6, new int[] {1, 2, 3})).containsExactly(1, 2, 3);
        assertThat(EntryLadder.split(6, new int[] {1, 1, 1})).containsExactly(2, 2, 2);
        assertThat(EntryLadder.split(6, new int[] {0, 1, 0})).containsExactly(0, 6, 0);
    }

    @Test
    void shortIsTheMirrorImage() {
        var l = EntryLadder.plan(OrderSide.SELL, 30000, 29996, 30004, 29990, 30010, 30018, 6, FRONT, 0.25, 0.5, 250);
        assertThat(l).containsExactly(new EntryLadder.Rung(29996, 3), new EntryLadder.Rung(30000, 2), new EntryLadder.Rung(30004, 1));
    }

    @Test
    void wideStopShrinksToOneOneOne() {
        var l = EntryLadder.plan(OrderSide.SELL, 30636, 30634, 30638, 30605.5, 30673, 30674, 6, FRONT, 0.25, 0.5, 250);
        assertThat(l).extracting(EntryLadder.Rung::quantity).containsExactly(1, 1, 1);
    }

    @Test
    void rungsStayInsideTheOteBandAndMergeOnTheSameTick() {
        var l = EntryLadder.plan(OrderSide.BUY, 100, 95, 105, 99, 100, 90, 6, FRONT, 0.25, 0.5, 10_000);
        assertThat(l).containsExactly(new EntryLadder.Rung(100, 5), new EntryLadder.Rung(99, 1));
    }

    @Test
    void unknownZoneFallsBackToTheLine() {
        double n = Double.NaN;
        assertThat(EntryLadder.plan(OrderSide.BUY, 100, n, n, n, n, 90, 4, FRONT, 0.25, 0.5, 10_000))
                .containsExactly(new EntryLadder.Rung(100, 4));
    }

    @Test
    void nothingFitsMeansNoOrders() {
        assertThat(EntryLadder.plan(OrderSide.BUY, 100, 99, 101, 98, 102, 50, 3, FRONT, 0.25, 0.5, 20)).isEmpty();
    }

    @Test
    void randomPlansNeverExceedBudgetOrQuantity() {
        Random r = new Random(7);
        for (int i = 0; i < 20_000; i++) {
            boolean buy = r.nextBoolean();
            double line = 30000 + r.nextInt(400) * 0.25;
            double half = r.nextInt(60) * 0.25;
            double dist = half + (1 + r.nextInt(300)) * 0.25;
            double stop = buy ? line - dist : line + dist;
            int q = 1 + r.nextInt(20);
            double budget = 1 + r.nextInt(500);
            var l = EntryLadder.plan(buy ? OrderSide.BUY : OrderSide.SELL, line, line - half, line + half,
                    line - 50, line + 50, stop, q, new int[] {r.nextInt(4), r.nextInt(4), 1 + r.nextInt(3)}, 0.25, 0.5, budget);
            assertThat(risk(l, stop)).isLessThanOrEqualTo(budget + 1e-6);
            assertThat(l.stream().mapToInt(EntryLadder.Rung::quantity).sum()).isLessThanOrEqualTo(q);
        }
    }

    @Test
    void nonFiniteInputsMeanNoOrders() {
        double n = Double.NaN, inf = Double.POSITIVE_INFINITY;
        for (OrderSide side : OrderSide.values()) {
            assertThat(EntryLadder.plan(side, n, 99, 101, 98, 102, 100, 3, FRONT, 0.25, 0.5, inf)).isEmpty();
            assertThat(EntryLadder.plan(side, n, 99, 101, 98, 102, 100, 3, FRONT, 0.25, 0.5, 1e12)).isEmpty();
            assertThat(EntryLadder.plan(side, 100, 99, 101, 98, 102, n, 3, FRONT, 0.25, 0.5, 1e12)).isEmpty();
            assertThat(EntryLadder.plan(side, inf, 99, 101, 98, 102, 90, 3, FRONT, 0.25, 0.5, inf)).isEmpty();
            assertThat(EntryLadder.plan(side, 100, 99, 101, 98, 102, side == OrderSide.BUY ? 90 : 110, 3, FRONT, 0.25, 0.5, inf)).isEmpty();
        }
    }
}
