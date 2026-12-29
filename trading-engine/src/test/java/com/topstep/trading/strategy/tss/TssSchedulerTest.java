package com.topstep.trading.strategy.tss;

import com.topstep.trading.strategy.tss.TssScheduler.Leg;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Legs of a Topstep trading day: the 17:00 CT roll, both clock changes of 2026, weekends and holidays. */
class TssSchedulerTest {

    private static final TssScheduler ASIA_LONDON = new TssScheduler(List.of(TssWindow.ASIA_OPEN, TssWindow.LONDON_OPEN), 3);

    private static List<Instant> starts(List<Leg> legs) { return legs.stream().map(Leg::startInstant).toList(); }

    @Test void theAsiaOpenOfMondayIsSundayEveningAndLondonIsMondayMorning() {
        // 2026-10-05 is a Monday in EDT (UTC-4): Sunday 20:00 ET = 00:00Z Monday, 03:00 ET = 07:00Z.
        List<Leg> legs = ASIA_LONDON.legs(LocalDate.of(2026, 10, 5));
        assertThat(starts(legs)).containsExactly(
                Instant.parse("2026-10-05T00:00:00Z"), Instant.parse("2026-10-05T00:15:00Z"), Instant.parse("2026-10-05T00:30:00Z"),
                Instant.parse("2026-10-05T07:00:00Z"), Instant.parse("2026-10-05T07:15:00Z"), Instant.parse("2026-10-05T07:30:00Z"));
        assertThat(legs.get(0).label()).isEqualTo("ASIA_OPEN leg 1 (20:00)");
        assertThat(legs.get(5).label()).isEqualTo("LONDON_OPEN leg 3 (03:30)");
        assertThat(legs.get(0).end()).isEqualTo(legs.get(1).startInstant());
    }

    @Test void theSessionRollsAtEighteenNewYork() {
        // Sunday 19:59 ET is still the weekend; 18:00 ET Sunday opens Monday.
        assertThat(TssScheduler.sessionOf(Instant.parse("2026-10-04T21:59:00Z"))).isEqualTo(LocalDate.of(2026, 10, 4));
        assertThat(TssScheduler.sessionOf(Instant.parse("2026-10-04T22:00:00Z"))).isEqualTo(LocalDate.of(2026, 10, 5));
        assertThat(TssScheduler.sessionOf(Instant.parse("2026-10-05T20:59:00Z"))).isEqualTo(LocalDate.of(2026, 10, 5));
        assertThat(TssScheduler.sessionOf(Instant.parse("2026-10-05T22:00:00Z"))).isEqualTo(LocalDate.of(2026, 10, 6));
        // Friday 20:00 ET belongs to Saturday: no legs. Sunday itself has none either.
        assertThat(ASIA_LONDON.legs(LocalDate.of(2026, 10, 10))).isEmpty();
        assertThat(ASIA_LONDON.legs(LocalDate.of(2026, 10, 11))).isEmpty();
        assertThat(TssScheduler.closed(LocalDate.of(2026, 10, 10))).isEqualTo("SATURDAY");
    }

    @Test void fallBackKeepsTheWallClockTimes() {
        // Clocks go back on Sunday 2026-11-01. Monday's Asia open is Sunday 20:00 EST = 01:00Z; London 03:00 EST = 08:00Z.
        List<Leg> monday = ASIA_LONDON.legs(LocalDate.of(2026, 11, 2));
        assertThat(starts(monday)).containsExactly(
                Instant.parse("2026-11-02T01:00:00Z"), Instant.parse("2026-11-02T01:15:00Z"), Instant.parse("2026-11-02T01:30:00Z"),
                Instant.parse("2026-11-02T08:00:00Z"), Instant.parse("2026-11-02T08:15:00Z"), Instant.parse("2026-11-02T08:30:00Z"));
        // The Friday before (still EDT): 00:00Z and 07:00Z.
        List<Leg> friday = ASIA_LONDON.legs(LocalDate.of(2026, 10, 30));
        assertThat(starts(friday)).containsExactly(
                Instant.parse("2026-10-30T00:00:00Z"), Instant.parse("2026-10-30T00:15:00Z"), Instant.parse("2026-10-30T00:30:00Z"),
                Instant.parse("2026-10-30T07:00:00Z"), Instant.parse("2026-10-30T07:15:00Z"), Instant.parse("2026-10-30T07:30:00Z"));
        for (List<Leg> legs : List.of(monday, friday)) {
            assertThat(legs.get(0).start().toLocalTime()).hasToString("20:00");
            assertThat(legs.get(3).start().toLocalTime()).hasToString("03:00");
        }
    }

    @Test void springForwardKeepsTheWallClockTimesAndFifteenMinuteSpacing() {
        // Clocks go forward on Sunday 2026-03-08 at 02:00. Monday: Asia Sunday 20:00 EDT = 00:00Z, London 03:00 EDT = 07:00Z.
        List<Leg> monday = ASIA_LONDON.legs(LocalDate.of(2026, 3, 9));
        assertThat(starts(monday)).containsExactly(
                Instant.parse("2026-03-09T00:00:00Z"), Instant.parse("2026-03-09T00:15:00Z"), Instant.parse("2026-03-09T00:30:00Z"),
                Instant.parse("2026-03-09T07:00:00Z"), Instant.parse("2026-03-09T07:15:00Z"), Instant.parse("2026-03-09T07:30:00Z"));
        // Friday 2026-03-06 (EST): 01:00Z and 08:00Z.
        List<Leg> friday = ASIA_LONDON.legs(LocalDate.of(2026, 3, 6));
        assertThat(starts(friday)).containsExactly(
                Instant.parse("2026-03-06T01:00:00Z"), Instant.parse("2026-03-06T01:15:00Z"), Instant.parse("2026-03-06T01:30:00Z"),
                Instant.parse("2026-03-06T08:00:00Z"), Instant.parse("2026-03-06T08:15:00Z"), Instant.parse("2026-03-06T08:30:00Z"));
        for (List<Leg> legs : List.of(monday, friday)) {
            for (int i = 1; i < 3; i++) assertThat(Duration.between(legs.get(i - 1).startInstant(), legs.get(i).startInstant())).isEqualTo(Duration.ofMinutes(15));
        }
    }

    @Test void holidaysAndEarlyClosesHaveNoLegs() {
        assertThat(TssScheduler.closed(LocalDate.of(2026, 11, 26))).isEqualTo("Thanksgiving");
        assertThat(ASIA_LONDON.legs(LocalDate.of(2026, 11, 26))).isEmpty();
        assertThat(ASIA_LONDON.legs(LocalDate.of(2026, 12, 24))).isEmpty();
        assertThat(TssScheduler.closed(LocalDate.of(2026, 10, 5))).isNull();
    }

    @Test void allFiveWindowsInTheOrderOfTheTradingDay() {
        List<Leg> legs = new TssScheduler(TssWindow.parse("NY_PM_CLOSE, ny_am,london_close,LONDON_OPEN,ASIA_OPEN"), 1).legs(LocalDate.of(2026, 10, 5));
        assertThat(legs).extracting(Leg::window).containsExactly(TssWindow.ASIA_OPEN, TssWindow.LONDON_OPEN, TssWindow.NY_AM,
                TssWindow.LONDON_CLOSE, TssWindow.NY_PM_CLOSE);
        assertThat(legs.get(2).start().toLocalTime()).hasToString("09:30");
        assertThat(legs.get(3).start().toLocalTime()).hasToString("10:45");
        assertThat(legs.get(4).start().toLocalTime()).hasToString("15:30");
        assertThat(legs.get(4).startInstant()).isEqualTo(Instant.parse("2026-10-05T19:30:00Z"));
    }

    @Test void parseRejectsUnknownAndEmpty() {
        assertThatThrownBy(() -> TssWindow.parse("ASIA_OPEN,TOKYO")).isInstanceOf(IllegalStateException.class).hasMessageContaining("TOKYO");
        assertThatThrownBy(() -> TssWindow.parse(" , ")).isInstanceOf(IllegalStateException.class);
        assertThat(TssWindow.parse("asia_open,ASIA_OPEN")).containsExactly(TssWindow.ASIA_OPEN);
    }

    @Test void candleIndexWithinALeg() {
        Leg leg = ASIA_LONDON.legs(LocalDate.of(2026, 10, 5)).get(0);
        Instant s = leg.startInstant();
        assertThat(leg.candleIndex(s)).isZero();
        assertThat(leg.candleIndex(s.plusSeconds(4 * 60))).isZero();
        assertThat(leg.candleIndex(s.plusSeconds(5 * 60))).isEqualTo(1);
        assertThat(leg.candleIndex(s.plusSeconds(14 * 60))).isEqualTo(2);
        assertThat(leg.candleIndex(s.plusSeconds(15 * 60))).isEqualTo(-1);
        assertThat(leg.candleIndex(s.minusSeconds(60))).isEqualTo(-1);
        assertThat(leg.candleOpen(1)).isEqualTo(s.plusSeconds(300));
        assertThat(TssScheduler.windowOpen(TssWindow.ASIA_OPEN, LocalDate.of(2026, 10, 5))).isEqualTo(s);
    }
}
