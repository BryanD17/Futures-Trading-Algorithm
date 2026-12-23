package com.topstep.trading.strategy.momentum;

import com.topstep.trading.domain.Candle;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Noise-area momentum, the rules only: no clock, no IO, no orders. Same rules as the back-tested
 * {@code pine/lab/lab3.pine} (branch lab/v7-research, variant "exit 15:30").
 *
 * <p>The regular session, 09:30-16:00 New York, has 13 half-hour slots. At the end of a slot the close is
 * compared with the noise area: the usual size of the move since the open at that time of day.
 * Bars are stored by (day, slot), so a bar that arrives both as a 30-minute bar and as 1-minute candles
 * counts once, and a decision reads only earlier days plus today's completed bars.
 *
 * <p>Thread-safe: candles and the boot status come from different threads.
 */
public final class NoiseAreaMomentum {

    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    public static final LocalTime OPEN = LocalTime.of(9, 30);
    public static final LocalTime CLOSE = LocalTime.of(16, 0);
    /** The position is closed from here on. */
    public static final LocalTime EXIT = LocalTime.of(15, 30);
    public static final int HISTORY_DAYS = 14;

    static final int SLOTS = 13;
    /** The bar that completes at {@link #EXIT}; entries are decided on the bars before it. */
    static final int EXIT_SLOT = 11;
    private static final int SLOT_MINUTES = 30;
    /** 13:00-13:30: CME stops at 13:00 or at 13:15 on early-close days. */
    private static final int EARLY_CLOSE_SLOT = 7;
    /** A step of more than this between two 1m candles means the slot was not really observed. */
    private static final int MAX_STEP_MINUTES = 5;

    /**
     * What the rules want at the end of one slot.
     *
     * @param at         end of the slot
     * @param lastCandle time stamp (open) of the last 1m candle of the slot: the age of the decision
     * @param want       +1 long, -1 short, 0 flat; meaningless when {@code blocked} is set
     * @param blocked    why there is no decision, or null
     */
    public record Decision(Instant at, Instant lastCandle, double close, double upper, double lower, double vwap,
                           int want, String blocked) {}

    private record Bar(double open, double high, double low, double close, double volume) {}

    /** The slot being built from 1m candles. */
    private static final class Building {
        final LocalDate day;
        final int slot;
        double open, high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY, close, volume;
        Instant lastCandle;
        int lastMinute;
        boolean gap;

        Building(LocalDate day, int slot, double open) {
            this.day = day;
            this.slot = slot;
            this.open = open;
            this.lastMinute = slot * SLOT_MINUTES - 1;
        }

        void add(Candle c, int minute) {
            gap |= minute - lastMinute > MAX_STEP_MINUTES || (minute > 0 && lastMinute < 0);   // no 09:30 candle: no open
            lastMinute = minute;
            lastCandle = c.getTimestamp();
            high = Math.max(high, c.getHigh());
            low = Math.min(low, c.getLow());
            close = c.getClose();
            volume += c.getVolume();
        }
    }

    private final TreeMap<LocalDate, Bar[]> days = new TreeMap<>();
    private Building building;
    private Instant newest;

    /** History as completed 30-minute bars (time stamp = open). They win over bars built from 1m candles. */
    public synchronized void seed(List<Candle> thirtyMinuteBars) {
        for (Candle c : thirtyMinuteBars) {
            ZonedDateTime t = c.getTimestamp().atZone(NEW_YORK);
            int minute = sessionMinute(t);
            if (c.isPartial() || minute < 0 || minute % SLOT_MINUTES != 0) continue;
            day(t.toLocalDate())[minute / SLOT_MINUTES] =
                    new Bar(c.getOpen(), c.getHigh(), c.getLow(), c.getClose(), c.getVolume());
        }
    }

    /**
     * Feed every 1m candle (time stamp = open) in order.
     *
     * @param held signed position now; only its sign counts
     * @return the decision when this candle completes a slot, else null
     */
    public synchronized Decision onCandle(Candle c, int held) {
        Instant ts = c.getTimestamp();
        if (c.isPartial() || (newest != null && !ts.isAfter(newest))) return null;
        newest = ts;
        ZonedDateTime t = ts.atZone(NEW_YORK);
        LocalDate today = t.toLocalDate();
        int minute = sessionMinute(t);
        Decision d = null;
        if (building != null && !(building.day.equals(today) && minute >= 0 && minute / SLOT_MINUTES == building.slot)) {
            // The slot's last minute never came: how much is missing?
            boolean sameSession = building.day.equals(today) && minute >= 0;
            int next = sameSession ? minute : (building.slot + 1) * SLOT_MINUTES;
            boolean earlyClose = !sameSession && building.slot == EARLY_CLOSE_SLOT;
            building.gap |= next - building.lastMinute > MAX_STEP_MINUTES && !earlyClose;
            d = complete(held);
        }
        if (minute < 0) return d;
        if (building == null) building = new Building(today, minute / SLOT_MINUTES, c.getOpen());
        building.add(c, minute);
        return minute % SLOT_MINUTES == SLOT_MINUTES - 1 ? complete(held) : d;
    }

    /** Days of unbroken history for the session of {@code now} (the next one after 16:00), at most {@link #HISTORY_DAYS}. */
    public synchronized int daysOfHistory(Instant now) {
        ZonedDateTime t = now.atZone(NEW_YORK);
        LocalDate session = t.toLocalTime().isBefore(CLOSE) ? t.toLocalDate() : t.toLocalDate().plusDays(1);
        int least = HISTORY_DAYS;
        for (int slot = 0; slot < EXIT_SLOT; slot++) least = Math.min(least, (int) noise(session, slot)[1]);
        return least;
    }

    private Decision complete(int held) {
        Building b = building;
        building = null;
        Bar[] today = day(b.day);
        if (!b.gap && today[b.slot] == null) today[b.slot] = new Bar(b.open, b.high, b.low, b.close, b.volume);
        return decide(b, today, Integer.signum(held));
    }

    private Decision decide(Building b, Bar[] today, int held) {
        Instant at = b.day.atTime(OPEN).plusMinutes((b.slot + 1L) * SLOT_MINUTES).atZone(NEW_YORK).toInstant();
        double upper = Double.NaN, lower = Double.NaN, vwap = Double.NaN;
        String blocked = null;
        double[] noise = noise(b.day, b.slot);
        int hole = firstHole(today, b.slot);
        if (hole <= b.slot) {
            blocked = "today's candles have a hole in the half hour from " + OPEN.plusMinutes((long) hole * SLOT_MINUTES);
        } else if (noise[1] < HISTORY_DAYS) {
            blocked = "only " + (int) noise[1] + "/" + HISTORY_DAYS + " days of history";
        } else {
            double open = today[0].open, before = previousClose(b.day);
            upper = Math.max(open, before) * (1 + noise[0]);
            lower = Math.min(open, before) * (1 - noise[0]);
            vwap = vwap(today, b.slot);
        }
        int want = 0;
        if (b.slot >= EXIT_SLOT) blocked = null;   // closing needs no data
        else if (blocked == null) want = want(b.close, upper, lower, vwap, held);
        return new Decision(at, b.lastCandle, b.close, upper, lower, vwap, want, blocked);
    }

    static int want(double close, double upper, double lower, double vwap, int held) {
        if (close > upper && close > vwap) return 1;
        if (close < lower && close < vwap) return -1;
        if (held > 0 && close < Math.max(upper, vwap)) return 0;
        if (held < 0 && close > Math.min(lower, vwap)) return 0;
        return held;
    }

    private static double vwap(Bar[] today, int slot) {
        double money = 0, volume = 0;
        for (int s = 0; s <= slot; s++) {
            Bar b = today[s];
            money += (b.high + b.low + b.close) / 3 * b.volume;
            volume += b.volume;
        }
        return money / Math.max(volume, 1);
    }

    /**
     * {mean |close / day open - 1| of the slot, number of days in it} over the latest 14 days before
     * {@code day} that had the slot. Counting stops at a day with a hole: an older day must not
     * silently take its place.
     */
    private double[] noise(LocalDate day, int slot) {
        double sum = 0;
        int n = 0;
        for (Bar[] bars : days.headMap(day, false).descendingMap().values()) {
            if (n == HISTORY_DAYS || !wholeSession(bars)) break;
            if (bars[slot] == null) continue;   // early close
            sum += Math.abs(bars[slot].close / bars[0].open - 1);
            n++;
        }
        return new double[] {n == 0 ? Double.NaN : sum / n, n};
    }

    private double previousClose(LocalDate day) {
        Bar[] bars = days.lowerEntry(day).getValue();
        return bars[firstHole(bars, SLOTS - 1) - 1].close;
    }

    /** No hole, and the last bar is one a session can end with: 16:00, or an early close at 13:00 / 13:15. */
    private static boolean wholeSession(Bar[] bars) {
        int n = firstHole(bars, SLOTS - 1);
        for (int s = n; s < SLOTS; s++) if (bars[s] != null) return false;
        return n == SLOTS || n == EARLY_CLOSE_SLOT || n == EARLY_CLOSE_SLOT + 1;
    }

    /** First slot without a bar, or {@code upTo + 1}. */
    private static int firstHole(Bar[] bars, int upTo) {
        int s = 0;
        while (s <= upTo && bars[s] != null) s++;
        return s;
    }

    private Bar[] day(LocalDate d) { return days.computeIfAbsent(d, k -> new Bar[SLOTS]); }

    /** Minutes since 09:30 New York, or -1 outside the regular session. */
    private static int sessionMinute(ZonedDateTime t) {
        int m = t.getHour() * 60 + t.getMinute() - OPEN.toSecondOfDay() / 60;
        return m >= 0 && m < SLOTS * SLOT_MINUTES ? m : -1;
    }
}
