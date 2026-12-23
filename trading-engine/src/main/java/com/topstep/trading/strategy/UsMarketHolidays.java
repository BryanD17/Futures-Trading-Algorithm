package com.topstep.trading.strategy;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;

/** Days on which the US stock exchanges are closed or close early, by rule. One-off closures are not known here. */
public final class UsMarketHolidays {

    private UsMarketHolidays() {}

    /** The name of the holiday or early-close day, or null for a normal day. */
    public static String nameOf(LocalDate d) {
        int year = d.getYear();
        LocalDate thanksgiving = nth(year, Month.NOVEMBER, DayOfWeek.THURSDAY, 4);
        // A New Year's Day on a Saturday is not moved: the Friday belongs to the old year and trades normally.
        LocalDate newYear = LocalDate.of(year, 1, 1);
        if (d.equals(newYear.getDayOfWeek() == DayOfWeek.SATURDAY ? newYear : observed(newYear))) return "New Year's Day";
        if (d.equals(nth(year, Month.JANUARY, DayOfWeek.MONDAY, 3))) return "Martin Luther King Day";
        if (d.equals(nth(year, Month.FEBRUARY, DayOfWeek.MONDAY, 3))) return "Presidents' Day";
        if (d.equals(easterSunday(year).minusDays(2))) return "Good Friday";
        if (d.equals(LocalDate.of(year, 5, 31).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))) return "Memorial Day";
        if (d.equals(observed(LocalDate.of(year, 6, 19)))) return "Juneteenth";
        if (d.equals(observed(LocalDate.of(year, 7, 4)))) return "Independence Day";
        if (d.equals(LocalDate.of(year, 7, 3)) && isWeekday(d)) return "early close before Independence Day";
        if (d.equals(nth(year, Month.SEPTEMBER, DayOfWeek.MONDAY, 1))) return "Labor Day";
        if (d.equals(thanksgiving)) return "Thanksgiving";
        if (d.equals(thanksgiving.plusDays(1))) return "early close after Thanksgiving";
        if (d.equals(observed(LocalDate.of(year, 12, 25)))) return "Christmas";
        if (d.equals(LocalDate.of(year, 12, 24)) && isWeekday(d)) return "early close on Christmas Eve";
        return null;
    }

    private static LocalDate nth(int year, Month month, DayOfWeek day, int n) {
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.dayOfWeekInMonth(n, day));
    }

    /** Saturday moves to Friday, Sunday to Monday. */
    private static LocalDate observed(LocalDate d) {
        return switch (d.getDayOfWeek()) {
            case SATURDAY -> d.minusDays(1);
            case SUNDAY -> d.plusDays(1);
            default -> d;
        };
    }

    private static boolean isWeekday(LocalDate d) { return d.getDayOfWeek().getValue() < 6; }

    /** Gregorian calendar, Meeus / Jones / Butcher. */
    static LocalDate easterSunday(int year) {
        int a = year % 19, b = year / 100, c = year % 100;
        int g = (8 * b + 13) / 25;
        int h = (19 * a + b - b / 4 - g + 15) % 30;
        int l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int n = h + l - 7 * m + 114;
        return LocalDate.of(year, n / 31, n % 31 + 1);
    }
}
