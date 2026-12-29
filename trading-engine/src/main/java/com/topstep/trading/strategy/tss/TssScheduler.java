package com.topstep.trading.strategy.tss;

import com.topstep.trading.strategy.TradingSessionCalendar;
import com.topstep.trading.strategy.UsMarketHolidays;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * The legs of one Topstep trading day (17:00 Chicago roll). Leg {@code k} of a window starts {@code 15 k} minutes
 * after the window, lasts 15 minutes, and its signal candle is its first 5-minute candle; the decision is at that
 * candle's close (or the second one's under {@link TssDirection#TWO_CANDLE}).
 *
 * <p>All arithmetic is New York wall-clock through {@link java.time.ZonedDateTime}, never a fixed offset, so a window
 * keeps its wall-clock time across the clock changes and a leg is always exactly 15 minutes after the one before.
 * No clock change falls inside a window: both happen at 02:00.
 */
public final class TssScheduler {

    /**
     * @param index 0-based within the window
     * @param start first minute of the leg (open of its first 1-minute candle)
     */
    public record Leg(TssWindow window, int index, ZonedDateTime start) {
        public Instant startInstant() { return start.toInstant(); }

        public Instant end() { return start.plusMinutes(TssConfig.LEG_MINUTES).toInstant(); }

        /** Open of the n-th (0-based) 5-minute candle of the leg. */
        public Instant candleOpen(int n) { return start.plusMinutes((long) TssConfig.CANDLE_MINUTES * n).toInstant(); }

        /** Which 5-minute candle of the leg (0-based) a 1-minute candle with this open belongs to; -1 outside the leg. */
        public int candleIndex(Instant candleOpen) {
            int m = minute(candleOpen);
            return m < 0 ? -1 : m / TssConfig.CANDLE_MINUTES;
        }

        /** Minute within the leg, 0-14; -1 outside. */
        public int minute(Instant candleOpen) {
            long s = Duration.between(startInstant(), candleOpen).getSeconds();
            return s < 0 || s >= TssConfig.LEG_MINUTES * 60L ? -1 : (int) (s / 60);
        }

        /** "ASIA_OPEN leg 1 (20:00)" */
        public String label() {
            return window + " leg " + (index + 1) + " (" + start.toLocalTime() + ")";
        }
    }

    private final List<TssWindow> windows;
    private final int legsPerWindow;

    public TssScheduler(List<TssWindow> windows, int legsPerWindow) {
        this.windows = List.copyOf(windows);
        this.legsPerWindow = legsPerWindow;
    }

    public TssScheduler(TssConfig c) { this(c.windows(), c.legsPerWindow()); }

    /** The Topstep trading day an instant belongs to (18:00 New York starts the next one). */
    public static LocalDate sessionOf(Instant t) { return TradingSessionCalendar.sessionDate(t); }

    /** Why there is no trading on this day: weekend or a US market holiday / early close; null on a normal day. */
    public static String closed(LocalDate session) {
        DayOfWeek d = session.getDayOfWeek();
        if (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY) return d.toString();
        return UsMarketHolidays.nameOf(session);
    }

    /** Every leg of the trading day {@code session}, in time order; empty when {@link #closed} says so. */
    public List<Leg> legs(LocalDate session) {
        List<Leg> out = new ArrayList<>();
        if (closed(session) != null) return out;
        for (TssWindow w : windows) {
            ZonedDateTime open = ZonedDateTime.of(w.dateFor(session), w.start, TssConfig.NEW_YORK);
            for (int k = 0; k < legsPerWindow; k++) out.add(new Leg(w, k, open.plusMinutes((long) TssConfig.LEG_MINUTES * k)));
        }
        out.sort((a, b) -> a.startInstant().compareTo(b.startInstant()));
        return out;
    }

    /** The first leg of the window {@code w} on this trading day: its first minute's open is the window's open. */
    public static Instant windowOpen(TssWindow w, LocalDate session) {
        return ZonedDateTime.of(w.dateFor(session), w.start, TssConfig.NEW_YORK).toInstant();
    }
}
