package com.topstep.trading.risk;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.risk.CombinedLimits.Phase;
import com.topstep.trading.risk.CombinedLimits.Settings;
import com.topstep.trading.strategy.LiveStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Size, daily limits, phase and state file of live.strategy=COMBINED, without an engine. Made-up results. */
class CombinedLimitsTest {

    private static final Settings EVAL = new Settings(Phase.EVAL, 550, 1550, 1000, 3000);
    private static final Settings FUNDED = new Settings(Phase.FUNDED, 550, Double.POSITIVE_INFINITY, 700, 3000);

    @TempDir Path dir;
    private final List<LocalDate> days = new ArrayList<>();
    private final Map<String, String> saved = new TreeMap<>();

    private Path file() { return dir.resolve("combined.state"); }
    private CombinedLimits limits(Settings s) { return new CombinedLimits(s, file(), days::add); }
    private static Instant chicago(String t) { return LocalDateTime.parse(t).atZone(ZoneId.of("America/Chicago")).toInstant(); }
    private static final Instant NOON = chicago("2026-10-14T12:00");

    private void set(String key, String value) {
        if (!saved.containsKey(key)) saved.put(key, String.valueOf(System.getProperty(key)));
        System.setProperty(key, value);
        EngineConfig.reset();
    }

    @AfterEach void restore() {
        saved.forEach((k, v) -> { if (v.equals("null")) System.clearProperty(k); else System.setProperty(k, v); });
        EngineConfig.reset();
    }

    @Test void contractsAreTheRiskDividedByTheStopAndNeverMoreThanFive() {
        assertThat(CombinedLimits.contracts(55, 550)).isEqualTo(5);
        assertThat(CombinedLimits.contracts(55.25, 550)).isEqualTo(4);
        assertThat(CombinedLimits.contracts(10, 550)).isEqualTo(5);
        assertThat(CombinedLimits.contracts(91.75, 550)).isEqualTo(2);
        assertThat(CombinedLimits.contracts(275, 550)).isEqualTo(1);
        assertThat(CombinedLimits.contracts(275.25, 550)).isZero();
        assertThat(CombinedLimits.contracts(0, 550)).isZero();
        assertThat(CombinedLimits.contracts(Double.NaN, 550)).isZero();
    }

    @Test void theEvalDayEndsAtItsWinAndLossLimits() {
        CombinedLimits l = limits(EVAL);
        assertThat(l.check(NOON, 1549.99, -999.99)).isNull();
        assertThat(l.check(NOON, 1550, 0)).contains("DAILY WIN STOP", "+$1550.00");
        assertThat(l.check(NOON, 0, 0)).as("stays ended").contains("DAILY WIN STOP");
        Instant next = chicago("2026-10-14T17:00");
        assertThat(l.check(next, 0, 0)).as("a new trading day").isNull();
        assertThat(l.check(next, 0, -1000)).contains("DAILY LOSS STOP");
    }

    @Test void theWinLimitShrinksToWhatIsLeftOfThePhase() {
        CombinedLimits l = limits(EVAL);
        l.booked(1500, NOON);
        assertThat(l.winLimit(NOON)).as("counted from the start of the day").isEqualTo(1550);
        Instant next = chicago("2026-10-15T09:00");
        l.booked(1000, next);
        assertThat(l.winLimit(next)).isEqualTo(1500);
        assertThat(l.check(next, 499, 0)).isNull();
        assertThat(l.check(next, 500, 0)).contains("+$1500.00", "phase target");
        assertThat(l.blocked(next)).as("open profit is not booked profit").doesNotContain("EVAL PASSED");
        assertThat(l.winLimit(chicago("2026-10-16T09:00"))).isEqualTo(500);
    }

    @Test void aLosingPhaseDoesNotWidenTheEvalDay() {
        CombinedLimits l = limits(EVAL);
        l.booked(-900, NOON);
        assertThat(l.winLimit(chicago("2026-10-15T09:00"))).isEqualTo(1550);
    }

    @Test void fundedHasNoDailyWinCapButATighterLoss() {
        CombinedLimits l = limits(FUNDED);
        assertThat(l.check(NOON, 2999, -699)).isNull();
        assertThat(l.check(NOON, 0, -700)).contains("DAILY LOSS STOP", "-$700.00");
        assertThat(limits(FUNDED).check(chicago("2026-10-15T09:00"), 3000, 0)).contains("DAILY WIN STOP");
    }

    @Test void thePhaseTargetStopsEverythingAlsoOnLaterDaysAndAfterARestart() {
        CombinedLimits l = limits(EVAL);
        l.booked(1500, NOON);
        l.booked(1500, chicago("2026-10-15T09:00"));
        String passed = "EVAL PASSED (+$3,000): stop. Activate the funded account, set account.phase=FUNDED, reset state";
        assertThat(l.blocked(chicago("2026-10-15T09:01"))).isEqualTo(passed);
        assertThat(l.check(chicago("2026-10-20T09:00"), 0, 0)).isEqualTo(passed);
        CombinedLimits again = limits(EVAL);
        assertThat(again.blocked(chicago("2026-10-20T09:00"))).isEqualTo(passed);
        assertThat(again.status(chicago("2026-10-20T09:00"), 550)).contains("NO TRADES NOW: " + passed);

        CombinedLimits funded = limits(FUNDED);
        Instant t = chicago("2026-10-21T09:00");
        assertThat(funded.check(t, 0, 0)).as("changing account.phase starts at $0").isNull();
        assertThat(funded.winLimit(t)).isEqualTo(3000);
        funded.booked(3000, t);
        assertThat(funded.blocked(t)).isEqualTo("HANDOFF: big day done (+$3,000). The owner trades the $250 days himself.");
        assertThat(limits(FUNDED).blocked(t)).startsWith("HANDOFF");
    }

    /** Summer and winter time, and a day in the weeks when only one side of the Atlantic has switched. */
    @Test void theDayRollsAtFiveInChicago() {
        for (String date : List.of("2026-07-14", "2026-12-08", "2026-03-10", "2026-11-03")) {
            CombinedLimits l = new CombinedLimits(EVAL, dir.resolve(date), days::add);
            l.booked(-400, chicago(date + "T16:59:59"));
            assertThat(l.check(chicago(date + "T16:59:59"), 0, -600)).as(date).isNotNull();
            l.booked(-300, chicago(date + "T17:00:01"));
            assertThat(l.check(chicago(date + "T17:01"), 0, -600)).as(date).isNull();
            assertThat(l.check(chicago(date + "T17:01"), 0, -700)).as(date).contains("at -$1000.00");
            assertThat(l.status(chicago(date + "T17:01"), 550)).contains("phase profit -$700.00", "today -$300.00");
            assertThat(l.blocked(LocalDate.parse(date).plusDays(1).atTime(0, 30).atZone(ZoneId.of("America/Chicago")).toInstant()))
                    .as("midnight changes nothing").contains("DAILY LOSS STOP");
        }
    }

    @Test void aRestartKeepsTheDayTheProfitAndWhoTraded() {
        CombinedLimits l = limits(EVAL);
        l.booked(200, chicago("2026-10-13T12:00"));
        l.opening(LiveStrategy.V7);
        l.booked(-600, NOON);
        CombinedLimits again = limits(EVAL);
        assertThat(again.owner()).isEqualTo(LiveStrategy.V7);
        assertThat(again.status(NOON, 550)).contains("phase EVAL, phase profit -$400.00 of $3000, today -$600.00 with limits +$1550 / -$1000",
                "5 MNQ", "$550 risk a trade", file().toString());
        assertThat(again.check(NOON, 0, -399)).isNull();
        assertThat(again.check(NOON, 0, -400)).isNotNull();
        assertThat(limits(EVAL).blocked(NOON)).contains("DAILY LOSS STOP");
    }

    @Test void aMissingOrBrokenFileStartsFresh() throws Exception {
        assertThat(limits(EVAL).check(NOON, 0, 0)).isNull();
        String good = Files.readString(file());
        for (String bad : List.of("", "\u0000\u0001garbage", "phase=EVAL\n", good.replace("phaseProfit=0.0", "phaseProfit=NaN"),
                good.replace("finished=false", "finished=maybe"), good.replace("day=2026-10-14", "day=yesterday"),
                good.replace("phase=EVAL", "phase=OTHER"))) {
            Files.writeString(file(), bad);
            CombinedLimits l = limits(EVAL);
            assertThat(l.check(NOON, 0, 0)).as(bad).isNull();
            assertThat(l.status(NOON, 550)).contains("phase profit +$0.00");
            if (!bad.isEmpty()) assertThat(Files.readString(dir.resolve("combined.state.bad"))).isEqualTo(bad);
        }
        Files.write(file(), new byte[] {(byte) 0xff, (byte) 0xfe, 0});
        assertThat(limits(EVAL).check(NOON, 0, 0)).as("not even text").isNull();
    }

    @Test void aFileThatCannotBeWrittenDoesNotStopTheLimits() throws Exception {
        Files.writeString(dir.resolve("blocker"), "a file, not a folder");
        CombinedLimits l = new CombinedLimits(EVAL, dir.resolve("blocker").resolve("combined.state"), days::add);
        l.booked(-1000, NOON);
        assertThat(l.check(NOON, 0, 0)).contains("DAILY LOSS STOP");
    }

    @Test void aTradeThatVanishedWhileTheEngineWasOffEndsTheDay() {
        limits(EVAL).check(NOON, 0, 0);
        limits(EVAL).opening(LiveStrategy.MOMENTUM);
        CombinedLimits still = limits(EVAL);
        still.afterStart(true, NOON);
        assertThat(still.blocked(NOON)).as("it is still open").isNull();
        CombinedLimits gone = limits(EVAL);
        gone.afterStart(false, NOON);
        assertThat(gone.blocked(NOON)).contains("UNKNOWN RESULT");
        CombinedLimits tomorrow = limits(EVAL);
        assertThat(tomorrow.blocked(chicago("2026-10-15T09:00"))).isNull();
    }

    @Test void theDashboardCanOnlyLowerTheLoss() {
        CombinedLimits l = limits(FUNDED);
        l.tightenDailyLoss(5000);
        assertThat(l.check(NOON, 0, -699)).isNull();
        l.tightenDailyLoss(300);
        assertThat(l.check(NOON, 0, -300)).contains("-$300.00");
    }

    // ── settings ────────────────────────────────────────────────────────

    @Test void thePracticeProfileHoldsTheTestedNumbers() {
        assertThat(Settings.fromConfig(1000)).as("defaults").isEqualTo(EVAL);
        set("engine.props", Path.of("../config/profiles/practice.properties").toString());
        assertThat(LiveStrategy.fromConfig()).isEqualTo(LiveStrategy.COMBINED);
        assertThat(Settings.fromConfig(1000)).isEqualTo(EVAL);
        for (String key : List.of("account.phase", "combined.maxRiskPerTrade", "combined.eval.maxDailyWin", "combined.eval.maxDailyLoss",
                "combined.funded.maxDailyLoss", "combined.phaseTarget")) {
            assertThat(EngineConfig.current().fileProperties()).containsKey(key);
        }
        assertThat(EngineConfig.current().getString("topstep.allowedAccounts", "")).isEqualTo("PRACTICE");
        set("account.phase", "funded");
        assertThat(Settings.fromConfig(1000)).isEqualTo(FUNDED);
    }

    @Test void noLimitCanBeSwitchedOffOrMistyped() {
        for (String key : List.of("combined.maxRiskPerTrade", "combined.eval.maxDailyWin", "combined.eval.maxDailyLoss",
                "combined.funded.maxDailyLoss", "combined.phaseTarget")) {
            for (String bad : List.of("0", "-5", "abc", "NaN", "Infinity")) {
                set(key, bad);
                assertThatThrownBy(() -> Settings.fromConfig(1000)).as(key + "=" + bad).isInstanceOf(IllegalStateException.class).hasMessageContaining(key);
            }
            System.clearProperty(key);
            EngineConfig.reset();
        }
        set("combined.eval.maxDailyLoss", "1001");
        assertThatThrownBy(() -> Settings.fromConfig(1000)).hasMessageContaining("own daily loss limit of $1000");
        set("combined.eval.maxDailyLoss", "500");
        assertThatThrownBy(() -> Settings.fromConfig(1000)).hasMessageContaining("combined.maxRiskPerTrade=550 is more than");
        set("combined.eval.maxDailyLoss", "1000");
        set("account.phase", "LIVE");
        assertThatThrownBy(() -> Settings.fromConfig(1000)).hasMessageContaining("account.phase='LIVE'");
    }
}
