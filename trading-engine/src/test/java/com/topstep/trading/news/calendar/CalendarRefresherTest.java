package com.topstep.trading.news.calendar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Small fixtures in the published formats with invented values. Nothing here opens a connection. */
class CalendarRefresherTest {

    private static final String BLS_ICS = """
            BEGIN:VCALENDAR
            BEGIN:VEVENT
            DTSTART;TZID=US-Eastern:20270114T083000
            SUMMARY:Consumer Price
              Index
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;TZID=US-Eastern:20270714T083000
            SUMMARY:Consumer Price Index
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;TZID=US-Eastern:20270115T100000
            SUMMARY:Employment Situation of Veterans
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20270116
            SUMMARY:Employment Situation
            END:VEVENT
            END:VCALENDAR
            """;
    private static final String BEA_ICS = """
            BEGIN:VEVENT
            DTSTART:20270129T133000Z
            SUMMARY:Personal Income and Outlays\\, December 2026
            END:VEVENT
            """;
    private static final String WEEKLY = """
            [{"title":"Bank Holiday","country":"All","date":"2027-01-10T00:00:00-05:00","impact":"Holiday","forecast":"","previous":""},
             {"title":"Some Survey","country":"EUR","date":"2027-01-11T04:00:00-05:00","impact":"Low","forecast":"1.0","previous":"1.1"},
             {"title":"CPI m/m","country":"USD","date":"2027-01-13T08:30:00-05:00","impact":"High","forecast":"0.3%","previous":"0.2%"},
             {"title":"ISM Services PMI","country":"USD","date":"2027-01-15T10:00:00-05:00","impact":"High","forecast":"52.0","previous":"51.0"}]
            """;
    private static final String BLS_API = """
            {"status":"REQUEST_SUCCEEDED","message":[],"Results":{"series":[
             {"seriesID":"CUSR0000SA0","data":[
               {"year":"2026","period":"M12","value":"201.0"},{"year":"2026","period":"M11","value":"200.0"}]},
             {"seriesID":"CUUR0000SA0","data":[
               {"year":"2026","period":"M13","value":"999"},{"year":"2026","period":"M12","value":"206.1"},{"year":"2025","period":"M12","value":"200.0"}]},
             {"seriesID":"CES0000000001","data":[
               {"year":"2026","period":"M12","value":"150100"},{"year":"2026","period":"M11","value":"-"}]},
             {"seriesID":"LNS14000000","data":[{"year":"2026","period":"M12","value":"4.4"}]}]}}
            """;

    @TempDir Path dir;
    private final MutableClock clock = new MutableClock(Instant.parse("2027-01-13T12:00:00Z"));
    private final List<String> calls = new ArrayList<>();
    private boolean down;

    private CalendarRefresher refresher(Path file) {
        return new CalendarRefresher(file, clock, (url, body) -> {
            calls.add(url);
            if (down) throw new IOException("HTTP 503");
            return url.equals(BlsActuals.URL) ? BLS_API : url.contains("bls.gov") ? BLS_ICS : BEA_ICS;
        });
    }

    private List<String> names(CalendarRefresher r, Instant t) {
        return r.calendar().at(t).highImpactUsd().stream().map(e -> e.time() + " " + e.event().getName()).toList();
    }

    @Test
    void liveScheduleReplacesTheBundledOneAndSurvivesARestart() {
        Path file = dir.resolve("news_calendar.csv");
        CalendarRefresher r = refresher(file);
        Instant now = clock.instant();
        assertThat(names(r, now)).contains("2027-01-13T13:30:00Z Consumer Price Index");
        r.tick();
        assertThat(names(r, now)).doesNotContain("2027-01-13T13:30:00Z Consumer Price Index")   // moved a day
                .contains("2027-01-14T13:30:00Z Consumer Price Index", "2027-07-14T12:30:00Z Consumer Price Index",
                        "2027-01-29T13:30:00Z Personal Income and Outlays, December 2026",
                        "2027-08-11T12:30:00Z Consumer Price Index");   // beyond the live file
        assertThat(names(r, now)).noneMatch(n -> n.contains("Veterans"));
        assertThat(names(refresher(file), now)).isEqualTo(names(r, now));
        assertThat(r.calendar().at(now).warning()).isEmpty();
        assertThat(r.calendar().at(now.plus(Duration.ofHours(73))).warning()).contains("bea");
    }

    @Test
    void failuresBackOffAndKeepWhatWasKnown() {
        CalendarRefresher r = refresher(dir.resolve("c.csv"));
        down = true;
        r.tick();
        assertThat(calls).hasSize(2);
        clock.plus(Duration.ofMinutes(4));
        r.tick();
        assertThat(calls).hasSize(2);
        clock.plus(Duration.ofMinutes(1));
        r.tick();
        assertThat(calls).hasSize(4);
        clock.plus(Duration.ofMinutes(9));
        r.tick();
        assertThat(calls).hasSize(4);   // second wait is ten minutes
        assertThat(r.calendar().at(clock.instant()).usable()).isTrue();
        assertThat(r.calendar().at(clock.instant()).warning()).contains("bea");
        down = false;
        clock.plus(Duration.ofMinutes(1));
        r.tick();
        assertThat(r.calendar().at(clock.instant()).warning()).isEmpty();
        clock.plus(Duration.ofHours(11));
        r.tick();
        assertThat(calls).hasSize(6);
    }

    @Test
    void weeklyFileAddsForecastsAndTheActualIsFetchedAfterTheRelease() throws IOException {
        Files.writeString(dir.resolve(CalendarRefresher.WEEKLY_FILE), WEEKLY);
        CalendarRefresher r = refresher(dir.resolve("c.csv"));
        r.tick();
        assertThat(calls).doesNotContain(BlsActuals.URL);
        assertThat(names(r, clock.instant())).contains("2027-01-15T15:00:00Z ISM Services PMI");
        clock.set(Instant.parse("2027-01-13T13:31:00Z"));
        r.tick();
        r.tick();
        assertThat(calls.stream().filter(BlsActuals.URL::equals)).hasSize(1);
        var cpi = r.calendar().at(clock.instant()).highImpactUsd().stream()
                .filter(e -> e.event().getName().equals("CPI m/m")).findFirst().orElseThrow();
        assertThat(cpi.event().getForecast()).isEqualTo(0.3);
        assertThat(cpi.actualKnownAt(clock.instant())).isEqualTo(0.5);
        assertThat(cpi.actualKnownAt(clock.instant().minusSeconds(1))).isNull();
    }

    @Test
    void blsPollingStaysInsideTheKeylessAllowance() throws IOException {
        Files.writeString(dir.resolve(CalendarRefresher.WEEKLY_FILE), WEEKLY);
        CalendarRefresher r = refresher(dir.resolve("c.csv"));
        down = true;
        clock.set(Instant.parse("2027-01-13T13:30:00Z"));
        for (int i = 0; i < 180; i++) {
            r.tick();
            clock.plus(Duration.ofMinutes(1));
        }
        assertThat(calls.stream().filter(BlsActuals.URL::equals).count()).isBetween(10L, 20L);
    }

    @Test
    void anotherCountrysReleaseNeverAsksBls() throws IOException {
        Files.writeString(dir.resolve(CalendarRefresher.WEEKLY_FILE), WEEKLY.replace("\"USD\",\"date\":\"2027-01-13", "\"CAD\",\"date\":\"2027-01-13"));
        CalendarRefresher r = refresher(dir.resolve("c.csv"));
        clock.set(Instant.parse("2027-01-13T13:31:00Z"));
        r.tick();
        assertThat(calls).isNotEmpty().doesNotContain(BlsActuals.URL);
    }

    @Test
    void ownerFileIsReadOnlyAndNeverGoesOnline() throws IOException {
        String csv = "date,time,name,currency,impact,category,forecast,actual,previous,unit\n"
                + "2025-03-12,08:30,CPI m/m,USD,HIGH,INFLATION,0.3,0.2,0.5,%\n"
                + "2025-03-12,soon,Bad row,USD,HIGH,OTHER,,,,\n"
                + "2025-04-10,8:30,\"CPI, all items\",USD,3,INFLATION,0.1%,-0.1%,0.2%,%\n";
        Path file = dir.resolve("history.csv");
        Files.writeString(file, csv);
        CalendarRefresher r = refresher(file);
        r.tick();
        assertThat(calls).isEmpty();
        assertThat(Files.readString(file)).isEqualTo(csv);
        assertThat(names(r, Instant.parse("2025-03-20T12:00:00Z")))
                .containsExactly("2025-03-12T12:30:00Z CPI m/m", "2025-04-10T12:30:00Z CPI, all items");
        assertThat(r.calendar().at(Instant.parse("2025-05-01T12:00:00Z")).usable()).isFalse();
        MockCalendarProvider old = new MockCalendarProvider();   // same columns
        old.loadFromCsv(file);
        assertThat(old.getReleaseCount()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void blsValuesNeedTheRightMonth() throws IOException {
        assertThat(BlsActuals.parse(BLS_API, YearMonth.of(2026, 12)))
                .containsEntry("cpi m/m", 0.5).containsEntry("cpi y/y", 3.1).containsEntry("unemployment rate", 4.4)
                .doesNotContainKeys("non-farm employment change", "core cpi m/m");
        assertThat(BlsActuals.parse(BLS_API, YearMonth.of(2027, 1))).isEmpty();
        assertThatThrownBy(() -> BlsActuals.parse("{\"status\":\"REQUEST_NOT_PROCESSED\"}", YearMonth.of(2026, 12)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void htmlInsteadOfTheWeeklyExportIsRejected() {
        assertThatThrownBy(() -> CalendarFormats.readWeeklyJson("<html>Request Denied</html>")).isInstanceOf(IOException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void plus(Duration d) { now = now.plus(d); }
        void set(Instant t) { now = t; }
        @Override public ZoneId getZone() { return NewsCalendar.ET; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }
}
