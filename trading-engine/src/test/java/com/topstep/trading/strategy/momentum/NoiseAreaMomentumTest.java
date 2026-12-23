package com.topstep.trading.strategy.momentum;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.strategy.momentum.NoiseAreaMomentum.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Synthetic bars only: they check the rules, they say nothing about results. */
class NoiseAreaMomentumTest {

    static final LocalDate TODAY = LocalDate.of(2026, 10, 14);

    static Candle bar(LocalDate day, LocalTime t, double open, double high, double low, double close, long volume) {
        return new Candle("MNQ", day.atTime(t).atZone(NoiseAreaMomentum.NEW_YORK).toInstant(), open, high, low, close, volume);
    }

    /** {@code slots} half-hour bars; every close is {@code move} away from the open of the day. */
    static List<Candle> day(LocalDate day, int slots, double open, double move) {
        List<Candle> out = new ArrayList<>();
        for (int s = 0; s < slots; s++) {
            double c = open * (1 + move);
            out.add(bar(day, NoiseAreaMomentum.OPEN.plusMinutes(30L * s), s == 0 ? open : c, Math.max(open, c), Math.min(open, c), c, 100));
        }
        return out;
    }

    static List<LocalDate> weekdaysBefore(LocalDate day, int n) {
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate d = day.minusDays(1); out.size() < n; d = d.minusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) out.add(0, d);
        }
        return out;
    }

    /** {@code n} days that open at 100 and close every slot at 101: noise 1 %, previous close 101. */
    private static NoiseAreaMomentum withHistory(int n) {
        NoiseAreaMomentum m = new NoiseAreaMomentum();
        for (LocalDate d : weekdaysBefore(TODAY, n)) m.seed(day(d, 13, 100, 0.01));
        return m;
    }

    /** One slot of 1m candles at one price; returns the decision of its last minute. */
    private static Decision slot(NoiseAreaMomentum m, LocalDate day, int slot, double price, int held) {
        Decision d = null;
        for (int i = 0; i < 30; i++) {
            assertThat(d).as("only the last minute decides").isNull();
            d = m.onCandle(bar(day, NoiseAreaMomentum.OPEN.plusMinutes(30L * slot + i), price, price, price, price, 10), held);
        }
        return d;
    }

    @Test
    void bandsUseTheHigherAndTheLowerOfTodaysOpenAndThePreviousClose() {
        Decision d = slot(withHistory(14), TODAY, 0, 102, 0);
        assertThat(d.blocked()).isNull();
        assertThat(d.upper()).isCloseTo(102 * 1.01, within(1e-9));
        assertThat(d.lower()).isCloseTo(101 * 0.99, within(1e-9));
        assertThat(d.vwap()).isCloseTo(102, within(1e-9));
        assertThat(d.at()).isEqualTo(Instant.parse("2026-10-14T14:00:00Z"));
        assertThat(d.lastCandle()).isEqualTo(Instant.parse("2026-10-14T13:59:00Z"));
        assertThat(d.want()).isZero();
    }

    @Test
    void vwapWeighsTheTypicalPriceOfHalfHourBarsByVolume() {
        NoiseAreaMomentum m = withHistory(14);
        Decision d = null;
        for (int i = 0; i < 60; i++) {
            boolean first = i < 30;
            double c = first ? 100 : 104;
            d = m.onCandle(bar(TODAY, NoiseAreaMomentum.OPEN.plusMinutes(i), c, i == 40 ? 110 : c, i == 45 ? 98 : c, c, first ? 10 : 30), 0);
        }
        assertThat(d.vwap()).isCloseTo((100.0 * 300 + (110 + 98 + 104) / 3.0 * 900) / 1200, within(1e-9));
    }

    @Test
    void exactlyFourteenDaysAreNeededAndOnlyTheLatestFourteenCount() {
        Decision short13 = slot(withHistory(13), TODAY, 0, 100, 0);
        assertThat(short13.blocked()).isEqualTo("only 13/14 days of history");
        assertThat(withHistory(13).daysOfHistory(Instant.parse("2026-10-14T12:00:00Z"))).isEqualTo(13);
        assertThat(withHistory(14).daysOfHistory(Instant.parse("2026-10-14T12:00:00Z"))).isEqualTo(14);

        NoiseAreaMomentum m = new NoiseAreaMomentum();
        List<LocalDate> days = weekdaysBefore(TODAY, 15);
        m.seed(day(days.get(0), 13, 100, 0.5));   // the 15th day back: must not matter
        for (LocalDate d : days.subList(1, 15)) m.seed(day(d, 13, 100, 0.01));
        assertThat(slot(m, TODAY, 0, 101, 0).upper()).isCloseTo(101 * 1.01, within(1e-9));
    }

    @Test
    void todaysMoveCountsTomorrowOnly() {
        NoiseAreaMomentum m = withHistory(14);
        Decision d = null;
        for (int s = 0; s < 13; s++) {
            d = slot(m, TODAY, s, s == 0 ? 101 : 111.1, 0);
            if (s < 11) assertThat(d.upper()).isCloseTo(101 * 1.01, within(1e-9));
        }
        LocalDate tomorrow = TODAY.plusDays(1);
        slot(m, tomorrow, 0, 111.1, 0);
        d = slot(m, tomorrow, 1, 111.1, 0);
        assertThat(d.upper()).isCloseTo(111.1 * (1 + (13 * 0.01 + 0.1) / 14), within(1e-9));
    }

    @Test
    void aBarSeenAsHalfHourAndAsMinutesCountsOnce() {
        NoiseAreaMomentum m = withHistory(14);
        m.seed(List.of(bar(TODAY, NoiseAreaMomentum.OPEN, 101, 101, 101, 101, 300)));
        LocalDate yesterday = TODAY.minusDays(1);
        for (int s = 0; s < 13; s++) slot(m, yesterday, s, 55, 0);   // replay of a seeded day: ignored
        Decision d = slot(m, TODAY, 0, 101, 0);
        assertThat(d.upper()).isCloseTo(101 * 1.01, within(1e-9));
        assertThat(d.vwap()).isCloseTo(101, within(1e-9));
        assertThat(m.daysOfHistory(d.at())).isEqualTo(14);
    }

    @Test
    void anEarlyCloseCountsForTheSlotsItHasAndGivesThePreviousClose() {
        for (int slots : new int[] {7, 8}) {
            NoiseAreaMomentum m = new NoiseAreaMomentum();
            List<LocalDate> days = weekdaysBefore(TODAY, 15);
            for (LocalDate d : days.subList(0, 14)) m.seed(day(d, 13, 100, 0.01));
            m.seed(day(days.get(14), slots, 100, 0.024));
            assertThat(m.daysOfHistory(TODAY.atTime(8, 0).atZone(NoiseAreaMomentum.NEW_YORK).toInstant())).isEqualTo(14);
            double before = 102.4;
            Decision d = null;
            for (int s = 0; s <= 8; s++) {
                d = slot(m, TODAY, s, 100, 0);
                assertThat(d.upper()).as("slot " + s).isCloseTo(before * (s < slots ? 1.011 : 1.01), within(1e-9));
            }
        }
    }

    @Test
    void aDayWithAHoleStopsTheCountInsteadOfBeingReplacedByAnOlderOne() {
        List<LocalDate> days = weekdaysBefore(TODAY, 20);
        NoiseAreaMomentum m = new NoiseAreaMomentum();
        for (LocalDate d : days) {
            List<Candle> bars = day(d, 13, 100, 0.01);
            if (d.equals(days.get(16))) bars.remove(5);
            m.seed(bars);
        }
        assertThat(slot(m, TODAY, 0, 101, 0).blocked()).isEqualTo("only 3/14 days of history");
        NoiseAreaMomentum cut = withHistory(20);
        assertThat(cut.daysOfHistory(Instant.parse("2026-10-14T12:00:00Z"))).isEqualTo(14);
        for (int s = 0; s < 10; s++) slot(cut, TODAY, s, 101, 0);   // the feed died at 14:30: not an early close
        assertThat(cut.daysOfHistory(Instant.parse("2026-10-15T12:00:00Z"))).isZero();
    }

    @ParameterizedTest
    @CsvSource({"0,1", "30,30", "40,6"})   // no 09:30 candle, a missing half hour, six minutes missing inside one
    void aHoleTodayMeansNoDecisionsForTheRestOfTheDay(int start, int missing) {
        NoiseAreaMomentum m = withHistory(14);
        List<Decision> decisions = new ArrayList<>();
        for (int i = 0; i < 390; i++) {
            if (i >= start && i < start + missing) continue;
            Decision d = m.onCandle(bar(TODAY, NoiseAreaMomentum.OPEN.plusMinutes(i), 120, 120, 120, 120, 10), 1);
            if (d != null) decisions.add(d);
        }
        int firstBad = start / 30;
        for (Decision d : decisions) {
            int slot = (int) java.time.Duration.between(TODAY.atTime(10, 0).atZone(NoiseAreaMomentum.NEW_YORK).toInstant(), d.at()).toMinutes() / 30;
            if (slot < firstBad || slot >= 11) assertThat(d.blocked()).isNull();
            else assertThat(d.blocked()).contains("hole in the half hour from " + NoiseAreaMomentum.OPEN.plusMinutes(30L * firstBad));
            if (slot >= 11) assertThat(d.want()).as("closing needs no data").isZero();
        }
    }

    @Test
    void aMissingLastMinuteIsReplacedByTheNextCandle() {
        NoiseAreaMomentum m = withHistory(14);
        for (int i = 0; i < 29; i++) {
            assertThat(m.onCandle(bar(TODAY, NoiseAreaMomentum.OPEN.plusMinutes(i), 101, 101, 101, 101, 10), 0)).isNull();
        }
        Decision d = m.onCandle(bar(TODAY, LocalTime.of(10, 0), 105, 105, 105, 105, 10), 0);
        assertThat(d.close()).isEqualTo(101);
        assertThat(d.lastCandle()).isEqualTo(Instant.parse("2026-10-14T13:58:00Z"));
        assertThat(m.onCandle(bar(TODAY, LocalTime.of(10, 0), 1, 1, 1, 1, 10), 0)).as("duplicate").isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "111, 0, 1", "111, -1, 1", "111, 1, 1",      // above both lines
            "89, 0, -1", "89, 1, -1", "89, -1, -1",      // below both lines
            "100, 0, 0", "100, 1, 0", "100, -1, 0",      // inside: close whatever is open
    })
    void entryExitAndReversal(double close, int held, int want) {
        assertThat(NoiseAreaMomentum.want(close, 110, 90, 100, held)).isEqualTo(want);
    }

    @Test
    void vwapIsPartOfTheExitLine() {
        assertThat(NoiseAreaMomentum.want(112, 110, 90, 115, 1)).as("above the area, below vwap").isZero();
        assertThat(NoiseAreaMomentum.want(112, 110, 90, 115, 0)).isZero();
        assertThat(NoiseAreaMomentum.want(88, 110, 90, 85, -1)).isZero();
        assertThat(NoiseAreaMomentum.want(115, 110, 90, 115, 1)).as("exactly on the line: keep").isEqualTo(1);
    }

    @Test
    void theLastEntryIsDecidedAtThreeAndEverythingClosesAtHalfPastThree() {
        NoiseAreaMomentum m = withHistory(14);
        for (int s = 0; s < 10; s++) slot(m, TODAY, s, 101, 0);
        assertThat(slot(m, TODAY, 10, 120, 0).want()).isEqualTo(1);
        Decision exit = slot(m, TODAY, 11, 130, 1);
        assertThat(exit.want()).isZero();
        assertThat(exit.at()).isEqualTo(TODAY.atTime(15, 30).atZone(NoiseAreaMomentum.NEW_YORK).toInstant());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-10-30", "2026-11-02", "2026-03-06", "2026-03-09"})   // around both clock changes
    void theSessionFollowsNewYorkTime(String day) {
        LocalDate d = LocalDate.parse(day);
        NoiseAreaMomentum m = new NoiseAreaMomentum();
        for (LocalDate h : weekdaysBefore(d, 14)) m.seed(day(h, 13, 100, 0.01));
        Decision first = slot(m, d, 0, 101, 0);
        assertThat(first.blocked()).isNull();
        assertThat(first.at().atZone(NoiseAreaMomentum.NEW_YORK).toLocalTime()).isEqualTo(LocalTime.of(10, 0));
    }

    /** The Pine script, line by line, on 30-minute bars; the class gets the same market as 1-minute candles. */
    @Test
    void sameDecisionsAsTheBacktestedScript() {
        Random rnd = new Random(7);
        NoiseAreaMomentum m = new NoiseAreaMomentum();
        List<Deque<Double>> hist = new ArrayList<>();
        for (int i = 0; i < 13; i++) hist.add(new ArrayDeque<>());
        double lastC = Double.NaN, prevC = Double.NaN, dayO = Double.NaN, vN = 0, vD = 0, px = 25000;
        int held = 0, ready = 0, trades = 0;
        for (LocalDate day = LocalDate.of(2026, 9, 28); day.isBefore(LocalDate.of(2026, 12, 23)); day = day.plusDays(1)) {
            if (day.getDayOfWeek().getValue() > 5) continue;
            int minutes = day.equals(LocalDate.of(2026, 11, 26)) ? 210 : day.equals(LocalDate.of(2026, 11, 27)) ? 225 : 390;
            Decision d = null;
            for (int slot = 0; slot * 30 < minutes; slot++) {
                double o = px, h = px, l = px;
                long v = 0;
                for (int i = slot * 30; i < Math.min(minutes, slot * 30 + 30); i++) {
                    double open = px;
                    px += rnd.nextGaussian() * 9;
                    long vol = 1 + rnd.nextInt(500);
                    d = m.onCandle(bar(day, NoiseAreaMomentum.OPEN.plusMinutes(i), open, Math.max(open, px), Math.min(open, px), px, vol), held);
                    h = Math.max(h, px);
                    l = Math.min(l, px);
                    v += vol;
                }
                if (d == null) {   // the last half hour of an early close completes with the evening's first candle
                    assertThat(minutes).isEqualTo(225);
                    d = m.onCandle(bar(day, LocalTime.of(18, 0), px, px, px, px, 1), held);
                }
                if (slot == 0) {
                    prevC = lastC;
                    dayO = o;
                    vN = vD = 0;
                }
                vN += (h + l + px) / 3 * v;
                vD += v;
                double vw = vN / vD;
                Deque<Double> past = hist.get(slot);
                boolean isReady = past.size() == 14 && !Double.isNaN(prevC);
                if (slot < 11) assertThat(d.blocked() == null).as(day + " slot " + slot).isEqualTo(isReady);
                if (isReady) {
                    ready++;
                    double sg = past.stream().mapToDouble(x -> x).average().orElseThrow();
                    double ub = Math.max(dayO, prevC) * (1 + sg), lb = Math.min(dayO, prevC) * (1 - sg);
                    int want = held;
                    if (slot >= 11) want = 0;
                    else if (px > ub && px > vw) want = 1;
                    else if (px < lb && px < vw) want = -1;
                    else if (held > 0 && px < Math.max(ub, vw) || held < 0 && px > Math.min(lb, vw)) want = 0;
                    assertThat(d.upper()).isCloseTo(ub, within(1e-6));
                    assertThat(d.lower()).isCloseTo(lb, within(1e-6));
                    assertThat(d.vwap()).isCloseTo(vw, within(1e-6));
                    assertThat(d.want()).as(day + " slot " + slot).isEqualTo(want);
                    if (want != held && want != 0) trades++;
                    held = want;
                }
                past.addLast(Math.abs(px / dayO - 1));
                if (past.size() > 14) past.removeFirst();
                lastC = px;
            }
        }
        assertThat(ready).isGreaterThan(500);
        assertThat(trades).isGreaterThan(20);
    }
}
