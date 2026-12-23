package com.topstep.trading.advice;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Synthetic closes; default config (EMA 20, multiplier 0.5). */
class TrendAdvisorTest {
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalDate START = LocalDate.of(2026, 11, 23);   // Monday

    private static Instant et(LocalDate d, int h, int m) { return d.atTime(LocalTime.of(h, m)).atZone(ET).toInstant(); }

    private static void feed(TrendAdvisor t, Instant at, double close) {
        t.onCandle(new Candle("MNQ", at, close, close, close, close, 1));
    }

    /** One last bar (16:59 ET) per weekday; returns the last day fed. */
    private static LocalDate feedDays(TrendAdvisor t, LocalDate from, int count, double first, double step) {
        LocalDate d = from.minusDays(1);
        for (int i = 0; i < count; i++) {
            do d = d.plusDays(1); while (d.getDayOfWeek().getValue() >= DayOfWeek.SATURDAY.getValue());
            feed(t, et(d, 16, 59), first + i * step);
        }
        return d;
    }

    private static Advice advise(TrendAdvisor t, OrderSide side, Instant at) {
        return t.advise(new SetupSnapshot("MNQ", side, at, 100, 90, 110, 120, 0, 0, 0, 0, 6, Map.of()));
    }

    @Test
    void sizeIsHalvedOnlyAgainstTheTrendBothWays() {
        for (int dir : new int[]{1, -1}) {
            TrendAdvisor t = new TrendAdvisor();
            LocalDate last = feedDays(t, START, 25, 1000, dir * 5);   // ends Friday 2026-12-25
            Instant monday = et(last.plusDays(3), 10, 0);
            Advice buy = advise(t, OrderSide.BUY, monday);
            Advice sell = advise(t, OrderSide.SELL, monday);
            assertThat(buy.sizeMultiplier()).isEqualTo(dir > 0 ? 1.0 : 0.5);
            assertThat(sell.sizeMultiplier()).isEqualTo(dir > 0 ? 0.5 : 1.0);
            assertThat(buy.features()).containsEntry("trend.dailySign", (double) dir).containsEntry("trend.withTrade", (double) dir);
            assertThat(sell.features()).containsEntry("trend.withTrade", (double) -dir);
            assertThat(Math.signum(buy.features().get("trend.distancePct"))).isEqualTo(dir);
            assertThat(buy.skip() || sell.skip()).isFalse();
        }
    }

    @Test
    void warmUpAndFlatPass() {
        TrendAdvisor t = new TrendAdvisor();
        LocalDate last = feedDays(t, START, 19, 1000, 0);
        assertThat(advise(t, OrderSide.BUY, et(last.plusDays(1), 10, 0)).reason()).contains("19/20");
        last = feedDays(t, last.plusDays(1), 1, 1000, 0);
        Advice flat = advise(t, OrderSide.BUY, et(last.plusDays(3), 10, 0));
        assertThat(flat.sizeMultiplier()).isEqualTo(1.0);
        assertThat(flat.features()).containsEntry("trend.dailySign", 0.0);
        assertThat(advise(new TrendAdvisor(), OrderSide.BUY, et(last, 10, 0)).features()).isEmpty();
    }

    @Test
    void theUnfinishedDayNeverCountsAndTheRollIsExactly1800() {
        TrendAdvisor t = new TrendAdvisor();
        LocalDate last = feedDays(t, START, 22, 1000, 5);   // Tuesday 2026-12-22
        LocalDate today = last.plusDays(1);
        feed(t, et(today, 16, 59), 1);                       // a crash, already fed
        assertThat(advise(t, OrderSide.BUY, et(today, 11, 0)).features()).containsEntry("trend.dailySign", 1.0);
        assertThat(advise(t, OrderSide.BUY, et(today, 17, 59)).features()).containsEntry("trend.dailySign", 1.0);
        assertThat(advise(t, OrderSide.BUY, et(today, 18, 0)).features()).containsEntry("trend.dailySign", -1.0);
    }

    @Test
    void theLastBarOfTheSessionIsTheClose() {
        TrendAdvisor t = new TrendAdvisor();
        LocalDate last = feedDays(t, START, 22, 1000, 0);
        feed(t, et(last, 9, 0), 1);          // late, older bar
        feed(t, et(last, 17, 30), 1);        // maintenance break
        t.onCandle(new Candle("MNQ", et(last, 16, 59), 1, 1, 1, 1, 1, null, true));   // partial
        t.onCandle(new Candle("MES", et(last, 16, 59), 1, 1, 1, 1, 1));               // other symbol
        assertThat(advise(t, OrderSide.BUY, et(last.plusDays(1), 10, 0)).features()).containsEntry("trend.dailySign", 0.0);
        feed(t, et(last, 18, 0), 1);         // first bar of the next session
        assertThat(advise(t, OrderSide.BUY, et(last.plusDays(1), 10, 0)).features()).containsEntry("trend.dailySign", 0.0);
    }

    @Test
    void daylightSavingMovesTheRollInUtc() {
        // US clocks change on Sunday 2026-03-08: 18:00 ET is 23:00Z on Friday, 22:00Z on Monday
        TrendAdvisor t = new TrendAdvisor();
        feedDays(t, LocalDate.of(2026, 2, 9), 20, 1000, 0);   // ends Friday 2026-03-06
        feed(t, Instant.parse("2026-03-09T20:59:00Z"), 2000);  // Monday 16:59 EDT
        assertThat(advise(t, OrderSide.BUY, Instant.parse("2026-03-09T21:59:59Z")).features()).containsEntry("trend.dailySign", 0.0);
        assertThat(advise(t, OrderSide.BUY, Instant.parse("2026-03-09T22:00:00Z")).features()).containsEntry("trend.dailySign", 1.0);
    }

    @Test
    void seededDaysWarmItUpAndOneMinuteBarsWin() {
        TrendAdvisor t = new TrendAdvisor();
        LocalDate last = feedDays(t, START, 1, 1000, 0);             // Monday from 1m bars
        for (LocalDate d = START.minusDays(28); !d.isAfter(START); d = d.plusDays(1)) {
            double close = d.equals(START) ? 1 : 1000;               // the seed of Monday must lose
            if (d.getDayOfWeek().getValue() < 6) t.seedDaily(new Candle("MNQ", et(d.minusDays(1), 18, 0), 1, 1, 1, close, 1));
        }
        Advice a = advise(t, OrderSide.BUY, et(last.plusDays(1), 10, 0));
        assertThat(a.features()).containsEntry("trend.dailySign", 0.0);
    }

    @Test
    void oldDataPasses() {
        TrendAdvisor t = new TrendAdvisor();
        LocalDate last = feedDays(t, START, 25, 1000, 5);
        assertThat(advise(t, OrderSide.SELL, et(last.plusDays(5), 10, 0)).sizeMultiplier()).isEqualTo(0.5);
        assertThat(advise(t, OrderSide.SELL, et(last.plusDays(6), 10, 0)).reason()).contains("stale");
    }

    @Test
    void emaIsSeededWithTheMean() {
        assertThat(TrendAdvisor.ema(List.of(1.0, 2.0, 3.0), 3)).isEqualTo(2.0);
        assertThat(TrendAdvisor.ema(List.of(1.0, 2.0, 3.0, 6.0), 3)).isCloseTo(4.0, within(1e-12));
    }

    @Test
    void theChainFeedsCandlesAndSurvivesAThrowingAdvisor() {
        TrendAdvisor t = new TrendAdvisor();
        SignalAdvisor broken = new SignalAdvisor() {
            public String name() { return "broken"; }
            public Advice advise(SetupSnapshot s) { return null; }
            public void onCandle(Candle c) { throw new IllegalStateException("boom"); }
            public void seedDaily(Candle c) { throw new IllegalStateException("boom"); }
        };
        AdvisorChain chain = new AdvisorChain(List.of(broken, t));
        chain.onCandle(new Candle("MNQ", et(START, 16, 59), 1, 1, 1, 1, 1));
        chain.seedDaily(new Candle("MNQ", et(START, 18, 0), 1, 1, 1, 1, 1));   // Tuesday's session
        assertThat(advise(t, OrderSide.BUY, et(START.plusDays(2), 10, 0)).reason()).contains("2/20");
    }
}
