package com.topstep.trading.orderflow;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * The recent trades of one instrument in a fixed-size ring, and the order-flow numbers
 * derived from them. Pure: no clock, no I/O. Every read is as of a given time and ignores
 * later trades. All methods are synchronized (feed thread writes, engine thread reads).
 *
 * <p>Starts DOWN. {@link #resume} declares "complete from this time on", {@link #gap}
 * declares "data lost". A read needs unbroken data over {@link #LOOKBACK_WINDOWS} windows;
 * otherwise it is empty, because divergence and absorption could not be judged.
 *
 * <p>The constants are round, conventional numbers. None was fitted to data.
 */
public final class OrderFlowTracker {

    /** Divergence and "normal" volume/range are judged over this many windows, the current one included. */
    public static final int LOOKBACK_WINDOWS = 10;
    /** 0.20 = a 60/40 split between aggressive buyers and sellers. */
    public static final double CLEAR_DELTA_RATIO = 0.20;
    /** Absorption: at least this multiple of the average volume of the earlier windows. */
    static final double ABSORPTION_VOLUME = 1.5;
    /** Absorption: price progressed at most this fraction of the average range of the earlier windows. */
    static final double ABSORPTION_PROGRESS = 0.5;
    /** About 437 trades/s sustained over the default 10 minute lookback; beyond that reads are empty. ~8 MB. */
    static final int DEFAULT_CAPACITY = 1 << 18;

    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final LocalTime SESSION_OPEN = LocalTime.of(18, 0);

    private final long[] times;       // epoch nanos, non-decreasing
    private final double[] prices;
    private final long[] sizes;       // volume
    private final long[] signed;      // +buy, -sell, 0 unknown
    private final long[] sessionCum;  // session delta including this print
    private int head;                 // index of the oldest print
    private int count;

    private boolean down = true;
    private long resumedAt;           // feed complete since
    private long coveredSince;        // ring complete since (later than resumedAt once it wraps)
    private long lastTime = Long.MIN_VALUE;
    private long cum;
    private long nextReset = Long.MIN_VALUE;

    public OrderFlowTracker() { this(DEFAULT_CAPACITY); }

    OrderFlowTracker(int capacity) {
        times = new long[capacity];
        prices = new double[capacity];
        sizes = new long[capacity];
        signed = new long[capacity];
        sessionCum = new long[capacity];
    }

    /** Trades were or may have been lost. Nothing is accepted or reported until {@link #resume}. */
    public synchronized void gap() {
        down = true;
        head = 0;
        count = 0;
        cum = 0;
        nextReset = Long.MIN_VALUE;
        lastTime = Long.MIN_VALUE;
    }

    /** The feed is complete from {@code from} on; older trades (a replay after subscribing) are ignored. */
    public synchronized void resume(Instant from) {
        gap();
        resumedAt = nanos(from);
        coveredSince = resumedAt;
        down = false;
    }

    public synchronized boolean isDown() { return down; }

    /** Slightly out-of-order trades take the newest time seen, so they are never visible too early. */
    public synchronized void add(TradePrint p) {
        long t = nanos(p.time());
        if (down || t < resumedAt) return;
        t = Math.max(t, lastTime);
        lastTime = t;
        if (t >= nextReset) {
            cum = 0;
            nextReset = nanos(sessionStart(Instant.ofEpochSecond(0, t)).plusDays(1).toInstant());
        }
        cum += p.signedSize();
        int i;
        if (count == times.length) {
            i = head;
            head = (head + 1) % times.length;
            coveredSince = Math.max(coveredSince, times[i] + 1);
        } else {
            i = index(count++);
        }
        times[i] = t;
        prices[i] = p.price();
        sizes[i] = p.size();
        signed[i] = p.signedSize();
        sessionCum[i] = cum;
    }

    /**
     * Order flow for a trade on one side, using trades in {@code (asOf - window, asOf]}.
     * The swept level is the price band between {@code stop} and {@code entry}: a sweep
     * extreme lies there by construction, and one beyond the stop is a broken level.
     * Empty when the window has no trades or the lookback is not fully covered.
     */
    public synchronized Optional<OrderFlowSnapshot> read(Instant asOf, Duration window, boolean buySide,
                                                         double entry, double stop) {
        long now = nanos(asOf);
        long w = window.toNanos();
        if (w <= 0) throw new IllegalArgumentException("window " + window);
        long from = now - LOOKBACK_WINDOWS * w;
        if (down || coveredSince > from + 1) return Optional.empty();
        int end = firstAfter(now);
        int winStart = firstAfter(now - w);
        if (winStart >= end) return Optional.empty();
        int start = firstAfter(from);

        long delta = 0;
        long volume = 0;
        for (int k = winStart; k < end; k++) {
            delta += signed[index(k)];
            volume += sizes[index(k)];
        }
        int last = index(end - 1);
        ZonedDateTime open = sessionStart(asOf);
        double cumDelta = Double.NaN;
        if (sessionCovered(open)) cumDelta = times[last] >= nanos(open.toInstant()) ? sessionCum[last] : 0;

        // From here a short is a mirrored long: s*price falls into the level, s*delta < 0 is pressure against us.
        int s = buySide ? 1 : -1;
        return Optional.of(new OrderFlowSnapshot(delta, volume, end - winStart, cumDelta,
                divergence(start, end, w, s, s * entry, s * stop),
                absorption(start, winStart, end, now, w, s, s * entry, s * stop, delta, volume),
                (now - times[last]) / 1e9));
    }

    /** New low inside the band vs the lowest low more than one window earlier, with a higher cumulative delta. */
    private boolean divergence(int start, int end, long w, int s, double entry, double stop) {
        int low = lowest(start, end, s);
        int prior = lowest(start, Math.min(low, firstAfter(times[index(low)] - w)), s);
        if (prior < 0) return false;
        double p = s * prices[index(low)];
        if (p < stop || p > entry || p >= s * prices[index(prior)]) return false;
        long between = 0;
        for (int k = prior + 1; k <= low; k++) between += signed[index(k)];
        return s * between > 0;
    }

    private boolean absorption(int start, int winStart, int end, long now, long w, int s,
                               double entry, double stop, long delta, long volume) {
        if (s * delta > -CLEAR_DELTA_RATIO * volume) return false;
        double low = s * prices[index(lowest(winStart, end, s))];
        if (low < stop || low > entry) return false;
        int earlier = LOOKBACK_WINDOWS - 1;
        double[] hi = new double[earlier];
        double[] lo = new double[earlier];
        boolean[] seen = new boolean[earlier];
        long earlierVolume = 0;
        for (int k = start; k < winStart; k++) {
            int i = index(k);
            int b = (int) ((now - times[i]) / w) - 1;
            hi[b] = seen[b] ? Math.max(hi[b], prices[i]) : prices[i];
            lo[b] = seen[b] ? Math.min(lo[b], prices[i]) : prices[i];
            seen[b] = true;
            earlierVolume += sizes[i];
        }
        double range = 0;
        for (int b = 0; b < earlier; b++) {
            if (!seen[b]) return false;   // no "normal" to compare with
            range += hi[b] - lo[b];
        }
        double progress = s * prices[index(winStart)] - low;
        return volume >= ABSORPTION_VOLUME * earlierVolume / earlier
                && progress <= ABSORPTION_PROGRESS * range / earlier;
    }

    /** Logical position of the first lowest s*price in [from, to), or -1. */
    private int lowest(int from, int to, int s) {
        int best = -1;
        for (int k = from; k < to; k++) {
            if (best < 0 || s * prices[index(k)] < s * prices[index(best)]) best = k;
        }
        return best;
    }

    /** Session sums survive the ring wrapping, so only a gap after the open spoils them. */
    private boolean sessionCovered(ZonedDateTime open) { return resumedAt <= nanos(open.toInstant()); }

    private int firstAfter(long t) {
        int lo = 0;
        int hi = count;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (times[index(mid)] > t) hi = mid; else lo = mid + 1;
        }
        return lo;
    }

    private int index(int logical) { return (head + logical) % times.length; }

    static ZonedDateTime sessionStart(Instant at) {
        ZonedDateTime z = at.atZone(ET);
        ZonedDateTime open = z.with(SESSION_OPEN);
        return z.isBefore(open) ? open.minusDays(1) : open;
    }

    private static long nanos(Instant t) {
        return Math.addExact(Math.multiplyExact(t.getEpochSecond(), 1_000_000_000L), t.getNano());
    }
}
