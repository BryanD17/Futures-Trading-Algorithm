package com.topstep.trading.fleet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** V8 spec section 5: both payout paths, the MLL floor, "payout taken", and a restart. Made-up results. */
@DisplayName("PayoutTracker (V8 spec section 5)")
class PayoutTrackerTest {

    @TempDir Path dir;
    private final PayoutTracker.Settings fifty = new PayoutTracker.Settings(150, 5000, 2000, 50_000);

    private static Instant chicago(String t) { return LocalDateTime.parse(t).atZone(ZoneId.of("America/Chicago")).toInstant(); }

    private PayoutTracker tracker(PayoutPath path) {
        return new PayoutTracker("A", path, fifty, dir.resolve("payout.A.state"));
    }

    @Test
    @DisplayName("standard path: five days of >= $150 net, then max request = min(50% of the profit, cap)")
    void standardPath() {
        PayoutTracker t = tracker(PayoutPath.STANDARD);
        String[] days = {"2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04", "2026-12-07"};
        for (int i = 0; i < 4; i++) {
            t.booked(400, chicago(days[i] + "T10:00"));
            t.booked(-200, chicago(days[i] + "T11:00"));
        }
        t.booked(149.99, chicago("2026-12-07T10:00"));
        PayoutTracker.Snapshot s = t.snapshot(chicago("2026-12-07T12:00"), Double.NaN);
        assertThat(s.winningDays()).isEqualTo(4);
        assertThat(s.tradedDays()).isEqualTo(5);
        assertThat(s.daysNeeded()).isEqualTo(5);
        assertThat(s.eligible()).isFalse();
        assertThat(s.maxRequest()).isZero();
        assertThat(s.note()).contains("gross of commissions");
        t.booked(0.01, chicago("2026-12-07T13:00"));
        s = t.snapshot(chicago("2026-12-07T13:01"), Double.NaN);
        assertThat(s.winningDays()).isEqualTo(5);
        assertThat(s.eligible()).isTrue();
        assertThat(s.netSinceReset()).isCloseTo(950, within(0.01));
        assertThat(s.balance()).isCloseTo(50_950, within(0.01));
        assertThat(s.maxRequest()).as("50% of $950 above the start").isCloseTo(475, within(0.01));
        // the cap
        t.booked(20_000, chicago("2026-12-08T10:00"));
        assertThat(t.snapshot(chicago("2026-12-08T11:00"), Double.NaN).maxRequest()).isEqualTo(5000);
        // the engine's balance wins over the tracker's when it is known
        assertThat(t.snapshot(chicago("2026-12-08T11:00"), 52_000).maxRequest()).isEqualTo(1000);
    }

    @Test
    @DisplayName("consistency path: three traded days and best day <= 40% of the net")
    void consistencyPath() {
        PayoutTracker t = tracker(PayoutPath.CONSISTENCY);
        t.booked(1000, chicago("2026-12-01T10:00"));
        t.booked(100, chicago("2026-12-02T10:00"));
        t.booked(100, chicago("2026-12-03T10:00"));
        PayoutTracker.Snapshot s = t.snapshot(chicago("2026-12-03T12:00"), Double.NaN);
        assertThat(s.tradedDays()).isEqualTo(3);
        assertThat(s.daysNeeded()).isEqualTo(3);
        assertThat(s.bestDay()).isEqualTo(1000);
        assertThat(s.consistencyPct()).isCloseTo(83.33, within(0.01));
        assertThat(s.eligible()).isFalse();
        t.booked(1300, chicago("2026-12-04T10:00"));
        s = t.snapshot(chicago("2026-12-04T12:00"), Double.NaN);
        assertThat(s.bestDay()).isEqualTo(1300);
        assertThat(s.consistencyPct()).isCloseTo(52, within(0.01));
        assertThat(s.eligible()).isFalse();
        t.booked(1100, chicago("2026-12-07T10:00"));
        s = t.snapshot(chicago("2026-12-07T12:00"), Double.NaN);
        assertThat(s.consistencyPct()).isCloseTo(36.11, within(0.01));
        assertThat(s.eligible()).isTrue();
        assertThat(s.maxRequest()).isCloseTo(1800, within(0.01));
        // a losing phase has no consistency number and is never eligible
        PayoutTracker loser = new PayoutTracker("B", PayoutPath.CONSISTENCY, fifty, dir.resolve("payout.B.state"));
        for (String d : new String[] {"2026-12-01", "2026-12-02", "2026-12-03"}) loser.booked(-100, chicago(d + "T10:00"));
        PayoutTracker.Snapshot l = loser.snapshot(chicago("2026-12-03T12:00"), Double.NaN);
        assertThat(l.consistencyPct()).isNull();
        assertThat(l.eligible()).isFalse();
    }

    @Test
    @DisplayName("the MLL floor trails the highest end-of-day balance by $2,000 and locks at the starting balance")
    void mllFloor() {
        PayoutTracker t = tracker(PayoutPath.STANDARD);
        PayoutTracker.Snapshot s = t.snapshot(chicago("2026-12-01T10:00"), Double.NaN);
        assertThat(s.mllFloor()).isEqualTo(48_000);
        assertThat(s.roomToMll()).isEqualTo(2000);
        t.booked(1200, chicago("2026-12-01T11:00"));
        assertThat(t.snapshot(chicago("2026-12-01T12:00"), Double.NaN).mllFloor()).as("intraday highs do not move it").isEqualTo(48_000);
        assertThat(t.snapshot(chicago("2026-12-01T17:01"), Double.NaN).mllFloor()).as("the day closed at 51,200").isEqualTo(49_200);
        t.booked(-500, chicago("2026-12-02T10:00"));
        assertThat(t.snapshot(chicago("2026-12-02T17:01"), Double.NaN).mllFloor()).as("a lower close does not lower it").isEqualTo(49_200);
        t.booked(1500, chicago("2026-12-03T10:00"));
        s = t.snapshot(chicago("2026-12-03T17:01"), Double.NaN);
        assertThat(s.mllFloor()).as("52,200 - 2,000 would be above the start: locked there").isEqualTo(50_000);
        assertThat(s.mllLocked()).isTrue();
        assertThat(s.roomToMll()).isCloseTo(2200, within(0.01));
    }

    @Test
    @DisplayName("payout taken: the day counts restart, the balance drops by the amount, the floor is the starting balance")
    void payoutTaken() throws Exception {
        PayoutTracker t = tracker(PayoutPath.STANDARD);
        for (String d : new String[] {"2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04", "2026-12-07"}) t.booked(300, chicago(d + "T10:00"));
        Instant when = chicago("2026-12-08T09:00");
        t.payoutTaken(700, when);
        PayoutTracker.Snapshot s = t.snapshot(when, Double.NaN);
        assertThat(s.winningDays()).isZero();
        assertThat(s.tradedDays()).isZero();
        assertThat(s.netSinceReset()).isZero();
        assertThat(s.eligible()).isFalse();
        assertThat(s.balance()).isCloseTo(50_800, within(0.01));
        assertThat(s.mllFloor()).isEqualTo(50_000);
        assertThat(s.lastPayoutAt()).isEqualTo(when);
        assertThat(s.lastPayoutAmount()).isEqualTo(700);
        // restart: everything is in the state file
        PayoutTracker again = tracker(PayoutPath.STANDARD);
        PayoutTracker.Snapshot r = again.snapshot(when, Double.NaN);
        assertThat(r.balance()).isCloseTo(50_800, within(0.01));
        assertThat(r.lastPayoutAmount()).isEqualTo(700);
        assertThat(r.mllLocked()).isTrue();
        assertThat(Files.readString(dir.resolve("payout.A.state"))).contains("payouts=700.0", "mllLocked=true");
        // a broken file starts fresh and is kept
        Files.writeString(dir.resolve("payout.A.state"), "cumulative=abc\n");
        assertThat(tracker(PayoutPath.STANDARD).snapshot(when, Double.NaN).balance()).isEqualTo(50_000);
        assertThat(Files.exists(dir.resolve("payout.A.state.bad"))).isTrue();
    }

    @Test
    @DisplayName("an Express Funded account starts at $0: the request is half of the balance")
    void expressStartsAtZero() {
        PayoutTracker t = new PayoutTracker("X", PayoutPath.STANDARD, new PayoutTracker.Settings(150, 5000, 2000, 0), dir.resolve("payout.X.state"));
        for (String d : new String[] {"2026-12-01", "2026-12-02", "2026-12-03", "2026-12-04", "2026-12-07"}) t.booked(200, chicago(d + "T10:00"));
        PayoutTracker.Snapshot s = t.snapshot(chicago("2026-12-07T12:00"), Double.NaN);
        assertThat(s.eligible()).isTrue();
        assertThat(s.maxRequest()).isEqualTo(500);
        assertThat(s.mllFloor()).as("highest close so far $800, minus the $2,000 MLL").isEqualTo(-1200);
    }

    @Test
    @DisplayName("the broker's days fill the tracker, again and again without adding up, and raise the floor of finished days")
    void brokerDays() {
        PayoutTracker t = tracker(PayoutPath.STANDARD);
        java.time.LocalDate dec31 = java.time.LocalDate.parse("2026-12-31"), jan4 = java.time.LocalDate.parse("2027-01-04");
        java.util.Map<java.time.LocalDate, double[]> days = java.util.Map.of(dec31, new double[] {1530.20, 6}, jan4, new double[] {-100, 1});
        PayoutTracker.Snapshot s = null;
        for (int i = 0; i < 3; i++) {
            t.syncDays(days, chicago("2027-01-04T10:00"));
            s = t.snapshot(chicago("2027-01-04T10:00"), Double.NaN);
        }
        assertThat(s.tradedDays()).isEqualTo(2);
        assertThat(s.winningDays()).isEqualTo(1);
        assertThat(s.bestDay()).isEqualTo(1530.20);
        assertThat(s.netSinceReset()).isCloseTo(1430.20, within(0.001));
        assertThat(s.balance()).isCloseTo(51_430.20, within(0.001));
        assertThat(s.mllFloor()).as("$51,530.20 at the end of Dec 31, minus $2,000").isCloseTo(49_530.20, within(0.001));
        t.payoutTaken(500, chicago("2027-01-04T11:00"));
        t.syncDays(days, chicago("2027-01-04T12:00"));
        assertThat(t.snapshot(chicago("2027-01-04T12:00"), Double.NaN).tradedDays()).as("nothing from before the payout comes back").isZero();
    }
}
