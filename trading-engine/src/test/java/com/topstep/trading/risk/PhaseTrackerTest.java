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

    // ── the broker's books ──────────────────────────────────────────────

    private PhaseTracker eval() { return new PhaseTracker("COMBINED", "account.phase", EVAL, dir.resolve("combined.state"), days::add); }

    private static PhaseTracker.BrokerSync books(Double phaseNet, double since, double today, double hand, int trades, Instant at) {
        return new PhaseTracker.BrokerSync(phaseNet, since, today, hand, trades, java.util.Map.of(), at);
    }

    private static final double CENT = 0.001;

    @Test
    @DisplayName("profit made by hand counts: $1,530.20 leaves $1,469.80 to the target, also after a restart and on the next day")
    void profitMadeByHandCounts() {
        PhaseTracker t = eval();
        assertThat(t.reconcile(t.syncPoint(NOON), books(1530.20, 1530.20, 1530.20, 1530.20, 6, NOON), NOON)).isTrue();
        PhaseTracker.Snapshot s = t.snapshot(NOON);
        assertThat(s.phaseProfit()).isEqualTo(1530.20);
        assertThat(s.dayPnl()).isEqualTo(1530.20);
        assertThat(s.handToday()).isEqualTo(1530.20);
        assertThat(s.handTradesToday()).isEqualTo(6);
        assertThat(s.dayWinRoom()).as("the day cap counts it too").isCloseTo(19.80, org.assertj.core.api.Assertions.within(CENT));

        Instant next = chicago("2026-10-15T09:00");
        PhaseTracker again = eval();
        assertThat(again.winLimit(next)).as("what is left, and the closing costs").isCloseTo(1469.80 + PhaseTracker.COST_CUSHION, org.assertj.core.api.Assertions.within(CENT));
        assertThat(again.snapshot(next).handToday()).as("yesterday's trades are not today's").isNull();
    }

    @Test
    @DisplayName("a loss made by hand uses up the day's loss limit and adds to what is left")
    void lossMadeByHandCounts() {
        PhaseTracker t = eval();
        t.reconcile(t.syncPoint(NOON), books(-900.0, -900, -900, -900, 2, NOON), NOON);
        assertThat(t.snapshot(NOON).dayLossRoom()).isEqualTo(100);
        assertThat(t.check(NOON, 0, -99)).isNull();
        assertThat(t.check(NOON, 0, -100)).contains("DAILY LOSS STOP");
    }

    @Test
    @DisplayName("nothing is counted twice: the engine's own bookings are replaced, sync after sync")
    void nothingIsCountedTwice() {
        PhaseTracker t = eval();
        t.booked(500, NOON);
        // the same trade net of fees, and $100 by hand; no balance to go by (practice, funded)
        for (int i = 0; i < 3; i++) {
            assertThat(t.reconcile(t.syncPoint(NOON), books(null, 593.90, 593.90, 100, 1, NOON), NOON)).isTrue();
            assertThat(t.snapshot(NOON).phaseProfit()).isCloseTo(593.90, org.assertj.core.api.Assertions.within(CENT));
        }
        // two days later, with a trade by hand on the day the engine was off: -200, and +50 today
        Instant later = chicago("2026-10-16T09:00");
        PhaseTracker again = eval();
        PhaseTracker.SyncPoint p = again.syncPoint(later);
        assertThat(p.since()).as("from the start of the last synced day").isEqualTo(chicago("2026-10-13T17:00"));
        again.reconcile(p, books(null, 593.90 - 200 + 50, 50, 50, 1, later), later);
        assertThat(again.snapshot(later).phaseProfit()).isCloseTo(443.90, org.assertj.core.api.Assertions.within(CENT));
        assertThat(again.snapshot(later).dayPnl()).isEqualTo(50);
        assertThat(again.syncPoint(later).since()).isEqualTo(chicago("2026-10-15T17:00"));
        again.reconcile(again.syncPoint(later), books(null, 50, 50, 50, 1, later), later);
        assertThat(again.snapshot(later).phaseProfit()).isCloseTo(443.90, org.assertj.core.api.Assertions.within(CENT));
    }

    @Test
    @DisplayName("a trade booked or opened while the books were read makes them worthless")
    void aTradeInBetweenWins() {
        PhaseTracker t = eval();
        PhaseTracker.SyncPoint p = t.syncPoint(NOON);
        t.booked(300, NOON);
        assertThat(t.reconcile(p, books(0.0, 0, 0, 0, 0, NOON), NOON)).isFalse();
        assertThat(t.snapshot(NOON).phaseProfit()).isEqualTo(300);
        p = t.syncPoint(NOON);
        t.opening("MOMENTUM");
        assertThat(t.reconcile(p, books(0.0, 0, 0, 0, 0, NOON), NOON)).isFalse();
        p = t.syncPoint(NOON);
        assertThat(t.reconcile(p, books(0.0, 0, 0, 0, 0, NOON), chicago("2026-10-14T17:01"))).as("another trading day").isFalse();
    }

    @Test
    @DisplayName("an evaluation passes on net profit; a funded hand-off is never taken back")
    void netProfitDecides() {
        PhaseTracker t = eval();
        t.booked(3000, NOON);
        assertThat(t.blocked(NOON)).contains("EVAL PASSED");
        t.reconcile(t.syncPoint(NOON), books(2993.90, 2993.90, 2993.90, 0, 0, NOON), NOON);
        assertThat(t.blocked(NOON)).as("$6.10 short after fees").isNull();
        t.reconcile(t.syncPoint(NOON), books(3000.0, 3000, 3000, 6.10, 1, NOON), NOON);
        assertThat(t.blocked(NOON)).contains("EVAL PASSED");

        PhaseTracker funded = new PhaseTracker("COMBINED", "account.phase", new PhaseTracker.Limits(PhaseTracker.Phase.FUNDED,
                Double.POSITIVE_INFINITY, 700, 3000), dir.resolve("funded.state"), days::add);
        funded.booked(3000, NOON);
        funded.reconcile(funded.syncPoint(NOON), books(null, 2500, 2500, -490, 1, NOON), NOON);
        assertThat(funded.blocked(NOON)).startsWith("HANDOFF");
    }

    @Test
    @DisplayName("an ended day stays ended when the broker's numbers arrive")
    void anEndedDayStaysEnded() {
        PhaseTracker t = eval();
        t.unknownResult("a trade vanished", NOON);
        t.reconcile(t.syncPoint(NOON), books(120.0, 120, 120, 0, 0, NOON), NOON);
        assertThat(t.snapshot(NOON).phaseProfit()).isEqualTo(120);
        assertThat(t.blocked(NOON)).contains("UNKNOWN RESULT");
    }
}
