package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.strategy.tss.TssSignal.Bar;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TssSignalTest {

    private static final Instant T0 = Instant.parse("2026-10-05T00:00:00Z");

    private static Bar bar(double open, double close) { return new Bar(T0, open, Math.max(open, close), Math.min(open, close), close, 5); }

    private static Candle m(int minute, double open, double high, double low, double close) {
        return new Candle("MNQ", T0.plusSeconds(60L * minute), open, high, low, close, 10);
    }

    @Test void windowTrendIsTheSignOfTheCloseAgainstTheWindowOpen() {
        assertThat(TssSignal.windowTrend(bar(30000, 30010), 30005)).isEqualTo(1);
        assertThat(TssSignal.windowTrend(bar(30000, 29990), 30005)).isEqualTo(-1);
        assertThat(TssSignal.windowTrend(bar(30000, 30005), 30005)).isZero();
        // The leg's own open does not matter, only the window's.
        assertThat(TssSignal.windowTrend(bar(30020, 30010), 30005)).isEqualTo(1);
    }

    @Test void twoCandleNeedsTwoClosesTheSameWay() {
        assertThat(TssSignal.twoCandle(bar(1, 2), bar(2, 3))).isEqualTo(1);
        assertThat(TssSignal.twoCandle(bar(3, 2), bar(2, 1))).isEqualTo(-1);
        assertThat(TssSignal.twoCandle(bar(1, 2), bar(2, 1))).isZero();
        assertThat(TssSignal.twoCandle(bar(1, 1), bar(1, 2))).as("doji").isZero();
        assertThat(TssSignal.twoCandle(bar(1, 2), bar(2, 2))).isZero();
    }

    @Test void decideByRule() {
        assertThat(TssSignal.decide(TssDirection.WINDOW_TREND, 100, List.of(bar(99, 101)))).isEqualTo(1);
        assertThat(TssSignal.decide(TssDirection.WINDOW_TREND, Double.NaN, List.of(bar(99, 101)))).as("window open unknown").isZero();
        assertThat(TssSignal.decide(TssDirection.TWO_CANDLE, 100, List.of(bar(99, 101)))).as("needs two").isZero();
        assertThat(TssSignal.decide(TssDirection.TWO_CANDLE, 100, List.of(bar(99, 98), bar(98, 97)))).isEqualTo(-1);
        // WINDOW_TREND looks at the first candle only, whatever came after.
        assertThat(TssSignal.decide(TssDirection.WINDOW_TREND, 100, List.of(bar(99, 101), bar(101, 90)))).isEqualTo(1);
    }

    @Test void aFiveMinuteCandleFromItsMinutes() {
        TssSignal.Builder b = new TssSignal.Builder(T0);
        assertThat(b.usable()).isFalse();
        assertThat(b.add(m(0, 10, 12, 9, 11))).isTrue();
        assertThat(b.usable()).isTrue();
        assertThat(b.complete()).isFalse();
        assertThat(b.add(m(1, 11, 15, 11, 14))).isTrue();
        assertThat(b.add(m(2, 14, 14, 8, 9))).isTrue();
        assertThat(b.add(m(3, 9, 10, 9, 10))).isTrue();
        assertThat(b.add(m(4, 10, 11, 10, 10.5))).isTrue();
        assertThat(b.complete()).isTrue();
        assertThat(b.bar()).isEqualTo(new Bar(T0, 10, 15, 8, 10.5, 5));
        assertThat(b.add(m(5, 1, 1, 1, 1))).as("belongs to the next candle").isFalse();
        assertThat(b.add(m(-1, 1, 1, 1, 1))).as("before the candle").isFalse();
        assertThat(b.bar().c()).isEqualTo(10.5);
    }

    @Test void aMissingMinuteInsideIsToleratedAMissingFirstMinuteIsNot() {
        TssSignal.Builder inside = new TssSignal.Builder(T0);
        inside.add(m(0, 10, 10, 10, 10));
        inside.add(m(4, 10, 13, 10, 12));
        assertThat(inside.complete()).isTrue();
        assertThat(inside.bar().minutes()).isEqualTo(2);
        assertThat(inside.bar().c()).isEqualTo(12);

        TssSignal.Builder first = new TssSignal.Builder(T0);
        for (int i = 1; i < 5; i++) first.add(m(i, 10, 10, 10, 10));
        assertThat(first.usable()).isFalse();
        assertThat(first.complete()).isFalse();
        assertThat(first.bar()).isNull();
    }
}
