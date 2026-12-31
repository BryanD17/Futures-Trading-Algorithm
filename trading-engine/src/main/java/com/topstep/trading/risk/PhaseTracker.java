package com.topstep.trading.risk;

import com.topstep.trading.strategy.TradingSessionCalendar;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * V8: the Topstep trading day and the phase of ONE account, extracted from {@link CombinedLimits} so that every strategy
 * (MM, TSS) shares it. Decides and remembers; it sends nothing. The caller closes and cancels when {@link #blocked}
 * gives a reason.
 *
 * <p>The engine books its own trades before fees. {@link #reconcile} then replaces both the day and the phase profit with
 * what the broker has: net of fees and with the trades the owner made by hand. The day rolls at 17:00 Chicago time. Every
 * booking is written to disk at once, so a restart neither re-opens an ended day nor forgets the phase profit.
 *
 * <p>State files are per account: {@link #stateFile(Path, String, String)} gives {@code combined.A.state},
 * {@code tss.B.state}; {@link #migrateLegacy(Path, Path)} renames today's {@code combined.state} once.
 */
public final class PhaseTracker {

    public enum Phase {
        EVAL, FUNDED;

        public static Phase parse(String key, String raw) {
            String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
            for (Phase p : values()) if (p.name().equals(v)) return p;
            throw new IllegalStateException(key + "='" + raw + "' is not one of EVAL, FUNDED");
        }
    }

    private static final double EPS = 1e-6;
    /** An evaluation passes on net profit: the open trade aims this much higher, for its own closing costs. */
    static final double COST_CUSHION = 25;

    /**
     * @param maxDailyWin  $ of the phase's daily win cap; infinite when only the phase target caps a day
     * @param maxDailyLoss positive $
     */
    public record Limits(Phase phase, double maxDailyWin, double maxDailyLoss, double phaseTarget) {}

    /** {@code <strategyPrefix>.<accountKey>.state} in {@code dir}, e.g. {@code combined.A.state}. */
    public static Path stateFile(Path dir, String strategyPrefix, String accountKey) {
        return dir.resolve(strategyPrefix + "." + accountKey + ".state");
    }

    /**
     * Once: a single-account state file written before V8 becomes the file of account A. Nothing happens when the
     * legacy file is missing or the new one already exists. A failed rename is reported and the legacy file is read in
     * place by nobody, so the phase would start at $0: the caller keeps the legacy path in that case.
     *
     * @return the path to use
     */
    public static Path migrateLegacy(Path legacy, Path target) {
        if (!Files.exists(legacy) || Files.exists(target)) return target;
        try {
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.move(legacy, target, StandardCopyOption.ATOMIC_MOVE);
            System.out.println("[PHASE] " + legacy.getFileName() + " renamed to " + target.getFileName() + " (per-account state files since V8)");
            return target;
        } catch (IOException e) {
            System.err.println("[PHASE] WARNING cannot rename " + legacy + " to " + target + ": " + e.getMessage() + " — keeping the old file");
            return legacy;
        }
    }

    private final String label;
    private final String phaseKey;
    private final Limits limits;
    private final DayStateFile file;
    private final Consumer<LocalDate> onNewDay;
    /** {@link Limits#maxDailyLoss}, or less when tightened while running. */
    private double maxDailyLoss;

    // ── what the file holds ──
    /** Topstep trading day {@link #dayPnl} and {@link #ended} belong to; null before the first use. */
    private LocalDate day;
    private double dayPnl;
    /** Why this day is over; empty while it is not. */
    private String ended = "";
    /** Booked since the phase started, today included. */
    private double phaseProfit;
    /** The phase target was reached: no trades until the owner starts a new phase. */
    private boolean finished;
    /** Who opened the latest trade (a strategy name); null when unknown. */
    private String owner;
    /** An order or a trade is open, or its result is not booked yet. */
    private boolean exposed;
    /** The phase profit was {@link #anchorProfit} at this time, by the broker's books; null before the first {@link #reconcile}. */
    private Instant anchorAt;
    private double anchorProfit;

    // ── not saved ──
    /** Grows with everything the engine books or opens. */
    private long revision;
    private Instant lastBooked = Instant.EPOCH;
    private BrokerSync lastSync;

    /**
     * @param label    log prefix, e.g. {@code COMBINED} or {@code TSS B}
     * @param phaseKey the config key that holds the phase, named in the end-of-phase message, e.g. {@code account.phase}
     * @param onNewDay told the new trading day, before anything of it is counted
     */
    public PhaseTracker(String label, String phaseKey, Limits limits, Path stateFile, Consumer<LocalDate> onNewDay) {
        this.label = label;
        this.phaseKey = phaseKey;
        this.limits = limits;
        this.maxDailyLoss = limits.maxDailyLoss();
        this.file = new DayStateFile(stateFile);
        this.onNewDay = onNewDay;
        load();
    }

    private void load() {
        Map<String, String> m = file.load();
        if (m.isEmpty()) {
            log("no saved state in " + file.path() + ": phase " + limits.phase() + " starts at $0");
            return;
        }
        try {
            Phase saved = Phase.valueOf(String.valueOf(m.get("phase")));
            double pnl = DayStateFile.number(m, "dayPnl"), profit = DayStateFile.number(m, "phaseProfit");
            boolean isFinished = DayStateFile.flag(m, "finished"), isExposed = DayStateFile.flag(m, "exposed");
            LocalDate date = LocalDate.parse(m.getOrDefault("day", ""));
            String by = m.getOrDefault("owner", "").isEmpty() ? null : m.get("owner");
            // A trade that is still open keeps its owner, whatever happens to the phase.
            owner = by;
            exposed = isExposed;
            if (saved != limits.phase()) {
                log("NEW PHASE: " + phaseKey + " changed from " + saved + " to " + limits.phase() + ", so the phase profit starts at $0 (it was "
                        + usd(profit) + ")");
                return;
            }
            day = date;
            dayPnl = pnl;
            phaseProfit = profit;
            finished = isFinished;
            ended = m.getOrDefault("ended", "");
            if (!m.getOrDefault("anchorAt", "").isEmpty()) {
                anchorProfit = DayStateFile.number(m, "anchorProfit");
                anchorAt = Instant.parse(m.get("anchorAt"));
            }
        } catch (RuntimeException e) {   // DateTimeParseException is not an IllegalArgumentException
            file.discard(e.getMessage());
        }
    }

    private void save() {
        Map<String, String> m = new TreeMap<>();
        m.put("phase", limits.phase().name());
        m.put("phaseProfit", String.valueOf(phaseProfit));
        m.put("finished", String.valueOf(finished));
        m.put("day", String.valueOf(day));
        m.put("dayPnl", String.valueOf(dayPnl));
        m.put("ended", ended);
        m.put("owner", owner == null ? "" : owner);
        m.put("exposed", String.valueOf(exposed));
        if (anchorAt != null) {
            m.put("anchorAt", anchorAt.toString());
            m.put("anchorProfit", String.valueOf(anchorProfit));
        }
        file.save(m);
    }

    public Limits limits() { return limits; }
    public Phase phase() { return limits.phase(); }
    public Path path() { return file.path(); }

    /** The dashboard may lower the daily loss limit, never raise it. */
    public synchronized void tightenDailyLoss(double dollars) {
        if (dollars > 0) maxDailyLoss = Math.min(limits.maxDailyLoss(), dollars);
    }

    public synchronized double maxDailyLoss() { return maxDailyLoss; }

    // ── the day ─────────────────────────────────────────────────────────

    /** $ at which today ends as a win: the phase's cap, or less when the phase target is closer. */
    public synchronized double winLimit(Instant now) {
        roll(now);
        double cushion = anchorAt != null && limits.phase() == Phase.EVAL ? COST_CUSHION : 0;
        return Math.min(limits.maxDailyWin(), limits.phaseTarget() + cushion - (phaseProfit - dayPnl));
    }

    private void roll(Instant now) {
        LocalDate today = TradingSessionCalendar.sessionDate(now);   // 18:00 New York is 17:00 Chicago, all year
        if (today.equals(day)) return;
        if (day != null) log("new trading day " + today + "; " + day + " booked " + usd(dayPnl) + ", phase profit " + usd(phaseProfit));
        day = today;
        dayPnl = 0;
        ended = "";
        onNewDay.accept(today);
        save();
    }

    /** A closed trade, or a part of one. */
    public synchronized void booked(double pnl, Instant now) {
        roll(now);
        dayPnl += pnl;
        phaseProfit += pnl;
        revision++;
        lastBooked = now;
        finishAtTarget();
        save();
    }

    private void finishAtTarget() {
        if (finished || phaseProfit < limits.phaseTarget() - EPS) return;
        finished = true;
        log("!".repeat(60));
        log(finishedText());
        log("!".repeat(60));
    }

    // ── the broker's books ──────────────────────────────────────────────

    /** Where the phase stood when a read of the broker's books began. */
    public record SyncPoint(long revision, LocalDate day, Instant dayStart, Instant since, Instant lastBooked) {}

    /**
     * What the broker's books say, all net of fees.
     *
     * @param phaseNet  profit of the whole phase when the balance gives it (a Combine: balance minus its start), else null
     * @param sinceNet  everything executed since {@link SyncPoint#since}
     * @param dayNet    everything executed today
     * @param handNet   the part of {@code dayNet} the owner made by hand, {@code handTrades} its closed trades
     * @param days      net $ and closed trades by trading day, as far back as was read
     */
    public record BrokerSync(Double phaseNet, double sinceNet, double dayNet, double handNet, int handTrades,
                             Map<LocalDate, double[]> days, Instant at) {}

    public synchronized SyncPoint syncPoint(Instant now) {
        roll(now);
        Instant dayStart = TradingSessionCalendar.d1BucketStart(now);
        return new SyncPoint(revision, day, dayStart, anchorAt == null ? dayStart : anchorAt, lastBooked);
    }

    /**
     * The broker's numbers replace the engine's. Only while the account is flat, with books read after {@code point}.
     * An ended day stays ended. A passed EVALUATION goes on when the account turns out to be below the target after all
     * (fees, or a loss made by hand); a FUNDED hand-off is never taken back, because the owner trades there from then on.
     *
     * @return false when the engine booked or opened something since {@code point}: nothing was changed, read again
     */
    public synchronized boolean reconcile(SyncPoint point, BrokerSync s, Instant now) {
        roll(now);
        if (point.revision() != revision || !point.day().equals(day)) return false;
        double before = phaseProfit, dayBefore = dayPnl;
        double base = anchorAt == null ? phaseProfit - dayPnl : anchorProfit;
        phaseProfit = s.phaseNet() != null ? s.phaseNet() : base + s.sinceNet();
        dayPnl = s.dayNet();
        anchorAt = point.dayStart();
        anchorProfit = phaseProfit - dayPnl;
        if (Math.abs(phaseProfit - before) >= 0.005 || Math.abs(dayPnl - dayBefore) >= 0.005) {
            log(String.format(Locale.ROOT, "TopstepX has the account at %s in this phase and %s today, after fees (the engine had %s and %s). "
                            + "By hand today: %s in %d trade(s). Still to go: $%.2f", usd(phaseProfit), usd(dayPnl), usd(before), usd(dayBefore),
                    usd(s.handNet()), s.handTrades(), Math.max(0, limits.phaseTarget() - phaseProfit)));
        }
        if (finished && limits.phase() == Phase.EVAL && phaseProfit < limits.phaseTarget() - EPS) {
            finished = false;
            log("the evaluation is not passed yet: " + usd(phaseProfit) + " after fees");
        }
        finishAtTarget();
        lastSync = s;
        save();
        return true;
    }

    /**
     * Ends the day when it has reached a limit.
     *
     * @param openBest  $ of the open position at the best price of the last minute, {@code openWorst} at the worst
     * @return why no trade may be open or opened now, null while trading goes on
     */
    public synchronized String check(Instant now, double openBest, double openWorst) {
        roll(now);
        if (ended.isEmpty() && !finished) {
            double win = winLimit(now);
            if (dayPnl + openWorst <= -maxDailyLoss + EPS) {
                end(String.format(Locale.ROOT, "DAILY LOSS STOP: the day was at %s, limit -$%.2f", usd(dayPnl + openWorst), maxDailyLoss));
            } else if (dayPnl + openBest >= win - EPS) {
                end(String.format(Locale.ROOT, "DAILY WIN STOP: the day was at %s, limit +$%.2f%s", usd(dayPnl + openBest), win,
                        win < limits.maxDailyWin() ? " (what was left to the phase target)" : ""));
            }
        }
        return blocked(now);
    }

    /** The day ends for a reason of the strategy's own (e.g. TSS: enough stop-outs). Nothing happens when it is over already. */
    public synchronized void endDay(String why, Instant now) {
        roll(now);
        if (ended.isEmpty() && !finished) end(why);
    }

    private void end(String why) {
        ended = why;
        log(why + ": no more trades until 17:00 Chicago time");
        save();
    }

    /** Why nothing may be open or opened now, null while trading goes on. */
    public synchronized String blocked(Instant now) {
        roll(now);
        return finished ? finishedText() : ended.isEmpty() ? null : ended;
    }

    private String finishedText() {
        String target = String.format(Locale.ROOT, "(+$%,.0f)", limits.phaseTarget());
        return limits.phase() == Phase.EVAL
                ? "EVAL PASSED " + target + ": stop. Activate the funded account, set " + phaseKey + "=FUNDED, reset state"
                : "HANDOFF: big day done " + target + ". The owner trades the $250 days himself.";
    }

    // ── the open trade ──────────────────────────────────────────────────

    /** An entry of {@code strategy} is about to be sent. */
    public synchronized void opening(String strategy) {
        owner = strategy;
        exposed = true;
        revision++;
        save();
    }

    /** The strategy name given to {@link #opening}, or null. */
    public synchronized String owner() { return owner; }

    /** @param open an order rests, a trade is open, or a close is not booked yet */
    public synchronized void exposed(boolean open) {
        exposed = open;
        if (day != null) save();
    }

    /**
     * Engine start, after the broker's positions were read. When a trade was open at the last stop and is gone now, its
     * result is unknown and so is what is left of today's limits: no more trades today.
     */
    public synchronized void afterStart(boolean open, Instant now) {
        boolean lost = exposed && !open;
        LocalDate then = day;
        roll(now);
        exposed(open);
        if (!lost) return;
        String what = "an order or trade that was open when the engine stopped is gone now";
        if (day.equals(then)) unknownResult(what, now);
        else warnUnknown(what);
    }

    /** A trade ended and nobody knows its result, so nobody knows what is left of today's limits: the day ends. */
    public synchronized void unknownResult(String what, Instant now) {
        roll(now);
        warnUnknown(what);
        if (ended.isEmpty()) end("UNKNOWN RESULT: " + what);
    }

    private void warnUnknown(String what) {
        log("WARNING: " + what + ". Its result is not in the phase profit of " + usd(phaseProfit)
                + " until the account is flat and TopstepX's own numbers are read. Without that, stop the engine and correct phaseProfit in " + file.path());
    }

    // ── read-outs (dashboard) ───────────────────────────────────────────

    /** A point-in-time copy for the API; rolls the day first. */
    public record Snapshot(Phase phase, LocalDate day, double dayPnl, double phaseProfit, double phaseTarget, String ended,
                           boolean finished, double winLimit, double maxDailyLoss, boolean exposed, String owner, BrokerSync sync) {
        /** $ made by hand today; null while the broker's books of today are not read. */
        public Double handToday() { return syncedToday() ? sync.handNet() : null; }
        public int handTradesToday() { return syncedToday() ? sync.handTrades() : 0; }
        private boolean syncedToday() { return sync != null && TradingSessionCalendar.sessionDate(sync.at()).equals(day); }
        /** $ the day may still lose before it ends. */
        public double dayLossRoom() { return Math.max(0, maxDailyLoss + dayPnl); }
        /** $ the day may still make before it ends; the phase target caps it. */
        public double dayWinRoom() { return Double.isInfinite(winLimit) ? Double.POSITIVE_INFINITY : Math.max(0, winLimit - dayPnl); }
        public boolean dayEnded() { return !ended.isEmpty(); }
        public boolean dayEndedAsWin() { return ended.startsWith("DAILY WIN STOP"); }
    }

    public synchronized Snapshot snapshot(Instant now) {
        double win = winLimit(now);
        return new Snapshot(limits.phase(), day, dayPnl, phaseProfit, limits.phaseTarget(), ended, finished, win, maxDailyLoss, exposed, owner, lastSync);
    }

    /** One line for a boot summary. */
    public synchronized String status(Instant now) {
        double win = winLimit(now);
        String blocked = blocked(now);
        return String.format(Locale.ROOT, "phase %s, phase profit %s of $%.0f, today %s with limits +$%.0f / -$%.0f, state in %s%s",
                limits.phase(), usd(phaseProfit), limits.phaseTarget(), usd(dayPnl), Math.max(0, win), maxDailyLoss, file.path(),
                blocked == null ? "" : ", NO TRADES NOW: " + blocked);
    }

    static String usd(double v) { return String.format(Locale.ROOT, "%s$%.2f", v < 0 ? "-" : "+", Math.abs(v)); }

    private void log(String s) { System.out.println("[" + label + "] " + s); }
}
