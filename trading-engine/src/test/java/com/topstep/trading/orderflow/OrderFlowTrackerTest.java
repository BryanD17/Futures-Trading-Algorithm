package com.topstep.trading.orderflow;

import com.topstep.trading.orderflow.TradePrint.Aggressor;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static com.topstep.trading.orderflow.TradePrint.Aggressor.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Synthetic trades. Window 60 s, so the lookback is the 10 minutes before {@link #NOW}. */
class OrderFlowTrackerTest {
    static final Instant NOW = Instant.parse("2026-09-28T18:53:00Z");
    static final Duration WINDOW = Duration.ofSeconds(60);

    private final OrderFlowTracker t = new OrderFlowTracker(5000);

    static TradePrint print(double secondsBeforeNow, double price, long size, Aggressor a) {
        return new TradePrint(NOW.minusNanos((long) (secondsBeforeNow * 1e9)), price, size, a);
    }

    private void add(double ago, double price, long size, Aggressor a) { t.add(print(ago, price, size, a)); }

    private OrderFlowSnapshot read(boolean buy, double entry, double stop) {
        return t.read(NOW, WINDOW, buy, entry, stop).orElseThrow();
    }

    @Test
    void deltaAndVolumeCoverExactlyTheWindowAndNothingLater() {
        t.resume(NOW.minusSeconds(3600));
        add(60, 100, 1000, BUY);              // on the open edge: outside
        add(59.999999999, 100, 5, BUY);
        add(30, 100, 7, SELL);
        add(10, 100, 4, UNKNOWN);
        add(0, 100, 1, BUY);                  // exactly at the decision: inside
        add(-0.000000001, 90, 500, SELL);     // one nanosecond later: invisible
        OrderFlowSnapshot s = read(true, 100, 90);
        assertThat(s.delta()).isEqualTo(-1);
        assertThat(s.volume()).isEqualTo(17);
        assertThat(s.prints()).isEqualTo(4);
        assertThat(s.ageSeconds()).isZero();
        assertThat(s.deltaRatio()).isEqualTo(-1.0 / 17);
    }

    @Test
    void emptyWhenDownQuietOrNotCovered() {
        add(10, 100, 1, BUY);
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).as("never resumed").isEmpty();
        t.resume(NOW.minusSeconds(600).plusNanos(2));
        add(10, 100, 1, BUY);
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).as("resumed inside the lookback").isEmpty();
        t.resume(NOW.minusSeconds(600));
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).as("no trades").isEmpty();
        add(61, 100, 1, BUY);
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).as("nothing in the window").isEmpty();
        add(10, 100, 1, BUY);
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).isPresent();
        t.gap();
        assertThat(t.read(NOW, WINDOW, true, 100, 90)).as("gap").isEmpty();
    }

    @Test
    void replayedTradesFromBeforeTheResumeAreIgnored() {
        t.resume(NOW.minusSeconds(600));
        add(601, 100, 50, BUY);
        add(5, 100, 1, SELL);
        assertThat(read(true, 100, 90).cumDelta()).isNaN();
        assertThat(read(true, 100, 90).delta()).isEqualTo(-1);
    }

    @Test
    void outOfOrderTradeIsNeverVisibleEarlierThanItArrived() {
        t.resume(NOW.minusSeconds(3600));
        add(20, 100, 1, BUY);
        add(-5, 100, 1, BUY);
        add(3, 100, 9, SELL);   // arrives after a trade stamped 5 s past NOW
        assertThat(read(true, 100, 90).volume()).isEqualTo(1);
    }

    @Test
    void ringOverflowInsideTheLookbackIsNotCovered() {
        OrderFlowTracker small = new OrderFlowTracker(10);
        small.resume(NOW.minusSeconds(3600));
        for (int i = 0; i < 11; i++) small.add(print(50 - i, 100, 1, BUY));
        assertThat(small.read(NOW, WINDOW, true, 100, 90)).isEmpty();
        // the same ring is fine once the lost trade is older than the lookback
        Instant later = NOW.plusSeconds(600);
        for (int i = 0; i < 9; i++) small.add(new TradePrint(later.minusSeconds(9 - i), 100, 1, BUY));
        assertThat(small.read(later, WINDOW, true, 100, 90)).isPresent();
    }

    @Test
    void sessionDeltaResetsAt1800EasternAndNeedsTheWholeSession() {
        Instant open = Instant.parse("2026-09-28T22:00:00Z");   // 18:00 EDT
        t.resume(open.minusSeconds(3600));
        t.add(new TradePrint(open.minusNanos(1), 100, 40, BUY));
        t.add(new TradePrint(open, 100, 3, SELL));
        assertThat(t.read(open.minusNanos(1), WINDOW, true, 100, 90).orElseThrow().cumDelta())
                .as("previous session, joined late").isNaN();
        assertThat(t.read(open, WINDOW, true, 100, 90).orElseThrow().cumDelta()).isEqualTo(-3);
        assertThat(OrderFlowTracker.sessionStart(Instant.parse("2026-12-22T22:59:59Z")).toInstant())
                .as("EST").isEqualTo(Instant.parse("2026-12-21T23:00:00Z"));
    }

    /** Price path for a long; {@code mirror} reflects it around 100 with the sides swapped. */
    private void path(boolean mirror, double[][] rows) {
        t.resume(NOW.minusSeconds(3600));
        for (double[] r : rows) {
            boolean buy = r[2] > 0;
            add(r[0], mirror ? 200 - r[1] : r[1], (long) Math.abs(r[2]), buy != mirror ? BUY : SELL);
        }
    }

    @Test
    void divergenceNeedsANewExtremeAtTheLevelWithoutANewDeltaExtreme() {
        for (boolean mirror : new boolean[]{false, true}) {
            double entry = mirror ? 101 : 99;
            double stop = mirror ? 105 : 95;
            // prior low 98 after heavy selling, then buying, then a lower low 97 on little selling
            path(mirror, new double[][]{{500, 100, -50}, {490, 98, -50}, {300, 99, 40}, {100, 97, -10}, {20, 99, 5}});
            assertThat(read(!mirror, entry, stop).divergence()).isTrue();
            assertThat(read(!mirror, entry, mirror ? 102.5 : 97.5).divergence()).as("beyond the stop").isFalse();
            assertThat(read(mirror, entry, stop).divergence()).as("other side").isFalse();
            // delta makes the new low too
            path(mirror, new double[][]{{490, 98, -50}, {300, 99, 40}, {100, 97, -60}, {20, 99, 5}});
            assertThat(read(!mirror, entry, stop).divergence()).isFalse();
            // equal low is not a new extreme
            path(mirror, new double[][]{{490, 98, -50}, {300, 99, 40}, {100, 98, -10}, {20, 99, 5}});
            assertThat(read(!mirror, entry, stop).divergence()).isFalse();
        }
    }

    @Test
    void absorptionIsHeavyPressureThatDoesNotMovePrice() {
        for (boolean mirror : new boolean[]{false, true}) {
            assertThat(absorbed(mirror, 100, 98.5)).isTrue();
            assertThat(absorbed(mirror, 5, 98.5)).as("ordinary volume").isFalse();
            assertThat(absorbed(mirror, 100, 96)).as("price gave way").isFalse();
        }
    }

    private boolean absorbed(boolean mirror, double size, double low) {
        double[][] rows = new double[20][];
        for (int w = 0; w < 9; w++) {   // nine earlier windows: volume 10, range 2
            rows[2 * w] = new double[]{590 - 60 * w, 101, 5};
            rows[2 * w + 1] = new double[]{570 - 60 * w, 99, -5};
        }
        rows[18] = new double[]{40, 99, -size};
        rows[19] = new double[]{10, low, -size};
        path(mirror, rows);
        return read(!mirror, mirror ? 101 : 99, mirror ? 105 : 95).absorption();
    }
}
