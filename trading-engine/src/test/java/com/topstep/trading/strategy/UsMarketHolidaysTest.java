package com.topstep.trading.strategy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class UsMarketHolidaysTest {

    private static List<String> weekdaysOff(int year) {
        return LocalDate.of(year, 1, 1).datesUntil(LocalDate.of(year + 1, 1, 1))
                .filter(d -> d.getDayOfWeek().getValue() < 6 && UsMarketHolidays.nameOf(d) != null)
                .map(d -> d.toString().substring(5)).toList();
    }

    @Test void theYears2026To2028() {
        assertThat(weekdaysOff(2026)).containsExactly("01-01", "01-19", "02-16", "04-03", "05-25", "06-19", "07-03",
                "09-07", "11-26", "11-27", "12-24", "12-25");
        assertThat(weekdaysOff(2027)).as("4 July on a Sunday, Christmas on a Saturday").containsExactly("01-01", "01-18", "02-15",
                "03-26", "05-31", "06-18", "07-05", "09-06", "11-25", "11-26", "12-24");
        assertThat(weekdaysOff(2028)).as("1 January on a Saturday is not moved").containsExactly("01-17", "02-21", "04-14", "05-29",
                "06-19", "07-03", "07-04", "09-04", "11-23", "11-24", "12-25");
    }

    @ParameterizedTest
    @CsvSource({"2026-12-24,early close on Christmas Eve", "2026-07-03,Independence Day", "2025-07-03,early close before Independence Day",
            "2023-01-02,New Year's Day", "2022-12-26,Christmas", "2021-12-24,Christmas"})
    void names(LocalDate day, String name) { assertThat(UsMarketHolidays.nameOf(day)).isEqualTo(name); }

    @ParameterizedTest
    @CsvSource({"2026-12-23", "2026-12-28", "2021-12-31", "2027-12-31", "2026-10-12", "2026-11-11", "2027-07-02", "2022-07-01"})
    void normalDays(LocalDate day) { assertThat(UsMarketHolidays.nameOf(day)).isNull(); }

    @ParameterizedTest
    @CsvSource({"2019-04-21", "2024-03-31", "2025-04-20", "2026-04-05", "2038-04-25"})
    void easter(LocalDate sunday) { assertThat(UsMarketHolidays.easterSunday(sunday.getYear())).isEqualTo(sunday); }
}
