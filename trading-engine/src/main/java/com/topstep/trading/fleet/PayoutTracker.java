package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.risk.DayStateFile;
import com.topstep.trading.strategy.TradingSessionCalendar;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * V8 spec section 5: how far one account is from a payout, on either Topstep path. <b>Informational only</b>: nothing
 * here gates a trade; the engine's own limits are in {@code PhaseTracker} / {@code CombinedLimits}. Gross of
 * commissions like the rest of the engine, and it says so.
 *
 * <ul>
 *   <li><b>Standard path</b>: days with net P&amp;L ≥ {@code payout.winningDayDollars} ($150) since the last payout, out of 5.</li>
 *   <li><b>Consistency path</b>: traded days since the last payout, out of 3; best day ÷ net profit must be ≤ 40%.</li>
 *   <li>Max request = min(50% of the profit above the starting balance, {@code payout.requestCap}).</li>
 *   <li>MLL floor: trails the highest end-of-day balance by {@code payout.maxLossLimit}, locks at the starting balance
 *       once it gets there, and is set to the starting balance after a payout.</li>
 * </ul>
 * Days are Topstep trading days (17:00 Chicago roll); the current day counts as soon as it has a booking, so the
 * read-out may show one more day than Topstep until the day locks. State is {@code payout.<key>.state}.
 */
public final class PayoutTracker {

    public static final int STANDARD_DAYS = 5;
    public static final int CONSISTENCY_DAYS = 3;
    public static final double CONSISTENCY_MAX_PCT = 40.0;

    public record Settings(double winningDayDollars, double requestCap, double maxLossLimit, double startingBalance) {
        public static Settings fromConfig(EngineConfig config, double startingBalance) {
            return new Settings(config.getDouble("payout.winningDayDollars", 150), config.getDouble("payout.requestCap", 5000),
                    config.getDouble("payout.maxLossLimit", 2000), startingBalance);
        }
    }

    /** What the dashboard shows. */
    public record Snapshot(PayoutPath path, int winningDays, int daysNeeded, int tradedDays, double bestDay, double netSinceReset,
                           Double consistencyPct, boolean eligible, double maxRequest, double balance, double mllFloor, double roomToMll,
                           boolean mllLocked, Instant lastPayoutAt, double lastPayoutAmount, Instant computedAt, String note) {
        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", path.name());
            m.put("winningDays", winningDays);
            m.put("daysNeeded", daysNeeded);
            m.put("tradedDays", tradedDays);
            m.put("bestDay", bestDay);
            m.put("netSinceReset", netSinceReset);
            m.put("consistencyPct", consistencyPct);
            m.put("eligible", eligible);
            m.put("maxRequest", maxRequest);
            m.put("balance", balance);
            m.put("mllFloor", mllFloor);
            m.put("roomToMll", roomToMll);
            m.put("mllLocked", mllLocked);
            m.put("lastPayoutAt", lastPayoutAt == null ? null : lastPayoutAt.toString());
            m.put("lastPayoutAmount", lastPayoutAmount);
            m.put("computedAt", computedAt.toString());
            m.put("note", note);
            return m;
        }
    }

    private static final String NOTE = "gross of commissions until TopstepX's own trades are read, net after that";

    private final String accountKey;
    private final Settings settings;
    private final DayStateFile file;
    private PayoutPath path;

    // ── persisted ──
    /** Topstep day → [pnl, trades] since the last reset. */
    private final TreeMap<LocalDate, double[]> days = new TreeMap<>();
    /** Booked since the tracker started, payouts subtracted: the balance the tracker believes in. */
    private double cumulative;
    private double highestEod;
    private boolean mllLocked;
    private double payouts;
    private Instant lastPayoutAt;
    private double lastPayoutAmount;
    private LocalDate day;

    public PayoutTracker(String accountKey, PayoutPath path, Settings settings, Path stateFile) {
        this.accountKey = accountKey;
        this.path = path;
        this.settings = settings;
        this.file = new DayStateFile(stateFile);
        this.highestEod = settings.startingBalance();
        load();
    }

    private void load() {
        Map<String, String> m = file.load();
        if (m.isEmpty()) return;
        try {
            cumulative = DayStateFile.number(m, "cumulative");
            highestEod = DayStateFile.number(m, "highestEod");
            payouts = DayStateFile.number(m, "payouts");
            mllLocked = DayStateFile.flag(m, "mllLocked");
            lastPayoutAmount = m.containsKey("lastPayoutAmount") ? DayStateFile.number(m, "lastPayoutAmount") : 0;
            lastPayoutAt = m.getOrDefault("lastPayoutAt", "").isEmpty() ? null : Instant.parse(m.get("lastPayoutAt"));
            day = m.getOrDefault("day", "").isEmpty() ? null : LocalDate.parse(m.get("day"));
            for (Map.Entry<String, String> e : m.entrySet()) {
                if (!e.getKey().startsWith("day.")) continue;
                String[] v = e.getValue().split("/");
                days.put(LocalDate.parse(e.getKey().substring(4)), new double[] {Double.parseDouble(v[0]), v.length > 1 ? Double.parseDouble(v[1]) : 1});
            }
        } catch (RuntimeException e) {
            days.clear();
            cumulative = 0;
            highestEod = settings.startingBalance();
            payouts = 0;
            mllLocked = false;
            lastPayoutAt = null;
            day = null;
            file.discard(e.getMessage());
        }
    }

    private void save() {
        Map<String, String> m = new TreeMap<>();
        m.put("cumulative", String.valueOf(cumulative));
        m.put("highestEod", String.valueOf(highestEod));
        m.put("payouts", String.valueOf(payouts));
        m.put("mllLocked", String.valueOf(mllLocked));
        m.put("lastPayoutAmount", String.valueOf(lastPayoutAmount));
        m.put("lastPayoutAt", lastPayoutAt == null ? "" : lastPayoutAt.toString());
        m.put("day", day == null ? "" : day.toString());
        for (Map.Entry<LocalDate, double[]> e : days.entrySet()) {
            m.put("day." + e.getKey(), e.getValue()[0] + "/" + (int) e.getValue()[1]);
        }
        file.save(m);
    }

    public String accountKey() { return accountKey; }
    public synchronized PayoutPath path() { return path; }
    public synchronized void setPath(PayoutPath p) { this.path = p; }
    public Path stateFile() { return file.path(); }

    /** The balance the tracker believes in: starting balance + booked − payouts. */
    public synchronized double balance() { return settings.startingBalance() + cumulative; }

    private void roll(Instant now) {
        LocalDate today = TradingSessionCalendar.sessionDate(now);
        if (today.equals(day)) return;
        if (day != null) {
            // the day that ended: its closing balance may raise the MLL floor
            double eod = balance();
            if (eod > highestEod) highestEod = eod;
            if (!mllLocked && highestEod - settings.maxLossLimit() >= settings.startingBalance()) mllLocked = true;
        }
        day = today;
        save();
    }

    /** A closed trade, or a part of one (gross). */
    public synchronized void booked(double pnl, Instant now) {
        roll(now);
        double[] d = days.computeIfAbsent(day, k -> new double[] {0, 0});
        d[0] += pnl;
        d[1] += 1;
        cumulative += pnl;
        save();
    }

    /**
     * The broker's own days (net $, closed trades) replace what is stored for them; days it does not name stay, and so
     * does everything up to the last payout. Raises the floor for every day that is over.
     */
    public synchronized void syncDays(Map<LocalDate, double[]> broker, Instant now) {
        roll(now);
        LocalDate paid = lastPayoutAt == null ? LocalDate.MIN : TradingSessionCalendar.sessionDate(lastPayoutAt);
        TreeMap<LocalDate, double[]> merged = new TreeMap<>(days);
        broker.forEach((d, v) -> { if (d.isAfter(paid)) merged.put(d, v.clone()); });
        double base = cumulative;
        for (double[] v : days.values()) base -= v[0];
        double running = settings.startingBalance() + base;
        for (Map.Entry<LocalDate, double[]> e : merged.entrySet()) {
            running += e.getValue()[0];
            if (e.getKey().isBefore(day)) highestEod = Math.max(highestEod, running);
        }
        if (!mllLocked && highestEod - settings.maxLossLimit() >= settings.startingBalance()) mllLocked = true;
        days.clear();
        days.putAll(merged);
        cumulative = running - settings.startingBalance();
        save();
    }

    /** Spec 5: the operator marks a payout in the dashboard; the engine cannot see payouts. Resets the day counts, floor to $0. */
    public synchronized void payoutTaken(double amount, Instant now) {
        if (!(amount >= 0)) throw new IllegalArgumentException("amount must be >= 0");
        roll(now);
        cumulative -= amount;
        payouts += amount;
        lastPayoutAt = now;
        lastPayoutAmount = amount;
        days.clear();
        highestEod = balance();
        mllLocked = true;   // after a payout the floor is the starting balance ($0 of P&L)
        save();
    }

    /** @param currentBalance the account's balance as the engine knows it; NaN = use the tracker's own */
    public synchronized Snapshot snapshot(Instant now, double currentBalance) {
        roll(now);
        double balance = Double.isNaN(currentBalance) ? balance() : currentBalance;
        int winning = 0, traded = 0;
        double best = 0, net = 0;
        for (double[] d : days.values()) {
            if (d[1] > 0) traded++;
            if (d[0] >= settings.winningDayDollars()) winning++;
            best = Math.max(best, d[0]);
            net += d[0];
        }
        Double consistency = net > 0 ? best / net * 100.0 : null;
        boolean eligible = path == PayoutPath.STANDARD
                ? winning >= STANDARD_DAYS && net > 0
                : traded >= CONSISTENCY_DAYS && net > 0 && consistency != null && consistency <= CONSISTENCY_MAX_PCT;
        double profit = Math.max(0, balance - settings.startingBalance());
        double maxRequest = eligible ? Math.min(0.5 * profit, settings.requestCap()) : 0;
        double floor = mllLocked ? settings.startingBalance() : Math.min(settings.startingBalance(), highestEod - settings.maxLossLimit());
        return new Snapshot(path, winning, path == PayoutPath.STANDARD ? STANDARD_DAYS : CONSISTENCY_DAYS, traded, best, net, consistency,
                eligible, maxRequest, balance, floor, balance - floor, mllLocked, lastPayoutAt, lastPayoutAmount, now, NOTE);
    }
}
