package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.strategy.TradingSessionCalendar;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Daily trend: the last COMPLETED CME day's close against an EMA of daily closes.
 * A trade against that side gets {@code trend.againstMultiplier}; everything else passes.
 *
 * <p>A CME day rolls at 18:00 ET ({@link TradingSessionCalendar}). The day the decision
 * falls in is unfinished and never counts, even if later bars were already fed.
 * The latest 1m bar of a session gives its close; {@link #seedDaily} supplies the days
 * before the 1m history, and any 1m bar of the same session replaces it.
 */
public final class TrendAdvisor implements SignalAdvisor {

    /** Longest normal gap between two session dates is a holiday weekend (4 days). */
    static final int MAX_GAP_DAYS = 5;
    private static final int KEEP_DAYS = 400;

    private record Close(Instant at, double price) {}

    private final Map<String, TreeMap<LocalDate, Close>> closes = new HashMap<>();

    @Override
    public String name() { return "trend"; }

    @Override
    public void onCandle(Candle c) { record(c); }

    /** Stamped at the session open, so it never replaces a 1m close of the same day. */
    @Override
    public void seedDaily(Candle completedDay) { record(completedDay); }

    private synchronized void record(Candle c) {
        Instant at = c.getTimestamp();
        LocalDate day = TradingSessionCalendar.sessionDate(at);
        if (c.isPartial() || !(c.getClose() > 0) || Double.isInfinite(c.getClose())
                || TradingSessionCalendar.inMaintenanceBreak(at)
                || day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY) {
            return;
        }
        TreeMap<LocalDate, Close> days = closes.computeIfAbsent(c.getSymbol(), s -> new TreeMap<>());
        Close old = days.get(day);
        if (old == null || !at.isBefore(old.at())) days.put(day, new Close(at, c.getClose()));
        if (days.size() > KEEP_DAYS) days.pollFirstEntry();
    }

    @Override
    public Advice advise(SetupSnapshot s) {
        EngineConfig cfg = EngineConfig.current();
        int n = cfg.getInt("trend.emaDays", 20);
        if (n < 2) return Advice.pass(name(), "trend.emaDays must be >= 2, got " + n, Map.of());

        LocalDate today = TradingSessionCalendar.sessionDate(s.decisionTime());
        LocalDate lastDay = null;
        List<Double> done = new ArrayList<>();
        synchronized (this) {
            TreeMap<LocalDate, Close> days = closes.get(s.symbol());
            if (days != null) {
                for (var e : days.headMap(today, false).entrySet()) {
                    done.add(e.getValue().price());
                    lastDay = e.getKey();
                }
            }
        }
        if (done.size() < n) return Advice.pass(name(), "warm-up: " + done.size() + "/" + n + " completed days", Map.of());
        if (ChronoUnit.DAYS.between(lastDay, today) > MAX_GAP_DAYS) {
            return Advice.pass(name(), "stale: last completed day " + lastDay, Map.of());
        }

        double ema = ema(done, n);
        double close = done.get(done.size() - 1);
        double sign = Math.signum(close - ema);
        double with = sign * (s.isLong() ? 1 : -1);
        Map<String, Double> f = Map.of(
                "trend.dailySign", sign,
                "trend.distancePct", (close - ema) / ema * 100.0,
                "trend.withTrade", with + 0.0);
        if (with >= 0) return Advice.pass(name(), with > 0 ? "with the daily trend" : "flat", f);
        return Advice.size(name(), cfg.getDouble("trend.againstMultiplier", 0.5), "against the daily trend", f);
    }

    @Override
    public String dataStatus(Instant now, Collection<String> symbols) {
        int n = EngineConfig.current().getInt("trend.emaDays", 20);
        LocalDate today = TradingSessionCalendar.sessionDate(now);
        List<String> out = new ArrayList<>();
        synchronized (this) {
            for (String s : symbols) {
                TreeMap<LocalDate, Close> days = closes.get(s);
                int have = days == null ? 0 : days.headMap(today, false).size();
                out.add((have < n ? "MISSING " : "") + s + " " + have + "/" + n + " days");
            }
        }
        return String.join(", ", out);
    }

    /** Seeded with the simple mean of the first n closes, then the usual 2/(n+1) smoothing. */
    static double ema(List<Double> closes, int n) {
        double e = closes.subList(0, n).stream().mapToDouble(Double::doubleValue).sum() / n;
        double k = 2.0 / (n + 1);
        for (double c : closes.subList(n, closes.size())) e += k * (c - e);
        return e;
    }
}
