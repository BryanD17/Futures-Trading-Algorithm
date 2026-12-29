package com.topstep.trading.risk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V8: what the extraction from CombinedLimits added — per-account state files, the one-time rename of
 * {@code combined.state}, a strategy's own end of day, and the dashboard snapshot. CombinedLimitsTest covers the rest.
 */
@DisplayName("PhaseTracker (V8, extracted from CombinedLimits)")
class PhaseTrackerTest {

    @TempDir Path dir;
    private static final PhaseTracker.Limits EVAL = new PhaseTracker.Limits(PhaseTracker.Phase.EVAL, 1550, 1000, 3000);
    private static Instant chicago(String t) { return LocalDateTime.parse(t).atZone(ZoneId.of("America/Chicago")).toInstant(); }
    private static final Instant NOON = chicago("2026-10-14T12:00");
    private final List<java.time.LocalDate> days = new ArrayList<>();

    @Test
    @DisplayName("state files are per strategy and account: combined.A.state, tss.B.state")
    void stateFileNames() {
        assertThat(PhaseTracker.stateFile(dir, "combined", "A")).isEqualTo(dir.resolve("combined.A.state"));
        assertThat(PhaseTracker.stateFile(dir, "tss", "B")).isEqualTo(dir.resolve("tss.B.state"));
    }

    @Test
    @DisplayName("today's combined.state is renamed to combined.A.state once; nothing is lost")
    void migratesLegacyFile() throws Exception {
        CombinedLimits old = new CombinedLimits(new CombinedLimits.Settings(CombinedLimits.Phase.EVAL, 550, 1550, 1000, 3000),
                dir.resolve("combined.state"), days::add);
        old.booked(700, NOON);
        Path target = PhaseTracker.migrateLegacy(dir.resolve("combined.state"), PhaseTracker.stateFile(dir, "combined", "A"));
        assertThat(target).isEqualTo(dir.resolve("combined.A.state"));
        assertThat(Files.exists(dir.resolve("combined.state"))).isFalse();
        PhaseTracker t = new PhaseTracker("COMBINED", "accounts.A.phase", EVAL, target, days::add);
        assertThat(t.snapshot(NOON).phaseProfit()).isEqualTo(700);
        // a second call changes nothing; a missing legacy file changes nothing
        assertThat(PhaseTracker.migrateLegacy(dir.resolve("combined.state"), target)).isEqualTo(target);
        assertThat(new PhaseTracker("COMBINED", "accounts.A.phase", EVAL, target, days::add).snapshot(NOON).phaseProfit()).isEqualTo(700);
        // when both exist the new one wins and the old one stays where it is
        Files.writeString(dir.resolve("combined.state"), "phase=EVAL\n");
        assertThat(PhaseTracker.migrateLegacy(dir.resolve("combined.state"), target)).isEqualTo(target);
        assertThat(Files.exists(dir.resolve("combined.state"))).isTrue();
    }

    @Test
    @DisplayName("the end-of-phase message names the account's own phase key")
    void phaseKeyInMessage() {
        PhaseTracker t = new PhaseTracker("TSS B", "accounts.B.phase", EVAL, dir.resolve("tss.B.state"), days::add);
        t.booked(3000, NOON);
        assertThat(t.blocked(NOON)).isEqualTo("EVAL PASSED (+$3,000): stop. Activate the funded account, set accounts.B.phase=FUNDED, reset state");
        assertThat(t.status(NOON)).contains("NO TRADES NOW: EVAL PASSED", dir.resolve("tss.B.state").toString());
    }

    @Test
    @DisplayName("a strategy may end its own day (TSS: enough stop-outs); the dashboard snapshot shows the rooms")
    void endDayAndSnapshot() {
        PhaseTracker t = new PhaseTracker("TSS B", "accounts.B.phase", EVAL, dir.resolve("tss.B.state"), days::add);
        t.booked(-300, NOON);
        PhaseTracker.Snapshot s = t.snapshot(NOON);
        assertThat(s.dayPnl()).isEqualTo(-300);
        assertThat(s.dayLossRoom()).isEqualTo(700);
        assertThat(s.dayWinRoom()).isEqualTo(1850);
        assertThat(s.dayEnded()).isFalse();
        t.endDay("TSS STOP: 1 stop-out today", NOON);
        assertThat(t.blocked(NOON)).isEqualTo("TSS STOP: 1 stop-out today");
        assertThat(t.snapshot(NOON).dayEnded()).isTrue();
        assertThat(t.snapshot(NOON).dayEndedAsWin()).isFalse();
        t.endDay("something else", NOON);
        assertThat(t.blocked(NOON)).as("an ended day keeps its first reason").isEqualTo("TSS STOP: 1 stop-out today");
        assertThat(t.blocked(chicago("2026-10-14T17:00"))).as("a new trading day").isNull();
        assertThat(days).containsExactly(java.time.LocalDate.parse("2026-10-14"), java.time.LocalDate.parse("2026-10-15"));
        // the owner is any strategy name now
        t.opening("TSS");
        assertThat(new PhaseTracker("TSS B", "accounts.B.phase", EVAL, dir.resolve("tss.B.state"), days::add).owner()).isEqualTo("TSS");
        // funded: no daily win cap
        PhaseTracker f = new PhaseTracker("TSS B", "accounts.B.phase", new PhaseTracker.Limits(PhaseTracker.Phase.FUNDED, Double.POSITIVE_INFINITY, 700, 3000),
                dir.resolve("tss.C.state"), days::add);
        assertThat(f.snapshot(NOON).dayWinRoom()).isEqualTo(3000);
        assertThat(f.snapshot(NOON).dayLossRoom()).isEqualTo(700);
    }

    @Test
    @DisplayName("CombinedLimits still answers as before through the tracker")
    void combinedLimitsDelegates() {
        CombinedLimits l = new CombinedLimits(new CombinedLimits.Settings(CombinedLimits.Phase.EVAL, 550, 1550, 1000, 3000),
                dir.resolve("combined.state"), days::add);
        assertThat(l.tracker().phase()).isEqualTo(PhaseTracker.Phase.EVAL);
        l.opening(com.topstep.trading.strategy.LiveStrategy.MOMENTUM);
        assertThat(l.owner()).isEqualTo(com.topstep.trading.strategy.LiveStrategy.MOMENTUM);
        assertThat(l.tracker().owner()).isEqualTo("MOMENTUM");
        assertThat(l.check(NOON, 0, -1000)).contains("DAILY LOSS STOP");
        assertThat(l.tracker().snapshot(NOON).dayEnded()).isTrue();
        assertThat(CombinedLimits.Phase.of(PhaseTracker.Phase.FUNDED)).isEqualTo(CombinedLimits.Phase.FUNDED);
    }
}
