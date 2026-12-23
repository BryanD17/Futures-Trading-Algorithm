package com.topstep.trading.backtest.v7;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.risk.RiskConfig;
import com.topstep.trading.strategy.TradingSessionCalendar;
import com.topstep.trading.strategy.session.SessionClassifier;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One clean, time-ordered 1m series of the front contract at its REAL traded prices.
 *
 * <p><b>Rolls.</b> The series is cut into segments, one per contract. Nothing ever compares two
 * contracts at raw prices: a trade is closed at a segment's end, and the strategy starts each segment
 * fresh, warmed up on the previous contract's bars SHIFTED by the roll gap ({@link #shift}). That
 * keeps true prices in the traded data (needed for gamma walls and any absolute level), which a
 * back-adjusted series would lose.
 *
 * <p><b>Front contract.</b> When a file holds several contracts per minute, a trading day uses the
 * contract with the most volume on the PREVIOUS day (never the same day: that is not known yet) and
 * never rolls back. A continuous file (one row per minute) already made the choice; its
 * {@code instrument_id} shows where.
 */
final class BarSeries {

    /** A hole longer than this ends the session: nothing is held or left resting across it. */
    static final int SESSION_GAP_SECONDS = 30 * 60;

    final String root;
    final double tick;
    final int n;
    final long[] ts;
    final double[] open;
    final double[] high;
    final double[] low;
    final double[] close;
    final long[] volume;
    final int[] seg;
    /** Trading day (18:00 ET roll) as an epoch day. */
    final int[] day;
    /** Topstep 14:45-17:00 CT block or weekend: flat, no resting orders. */
    final boolean[] blocked;
    /** Last bar before a hole, a roll or the end of the data. */
    final boolean[] sessionEnd;
    final List<String> contracts;
    /** Cumulative roll offset per segment. */
    private final double[] cum;
    /** Data findings for the report, in order. */
    final Map<String, String> quality = new LinkedHashMap<>();

    private BarSeries(String root, List<BarFiles.Raw> bars, int[] seg, List<String> contracts, double[] cum) {
        this.root = root;
        this.tick = ContractSpecs.tickSize(root);
        this.n = bars.size();
        this.seg = seg;
        this.contracts = List.copyOf(contracts);
        this.cum = cum;
        ts = new long[n];
        open = new double[n];
        high = new double[n];
        low = new double[n];
        close = new double[n];
        volume = new long[n];
        day = new int[n];
        blocked = new boolean[n];
        sessionEnd = new boolean[n];
        for (int i = 0; i < n; i++) {
            BarFiles.Raw b = bars.get(i);
            ts[i] = b.ts();
            open[i] = b.open();
            high[i] = b.high();
            low[i] = b.low();
            close[i] = b.close();
            volume[i] = b.volume();
            Instant t = Instant.ofEpochSecond(ts[i]);
            day[i] = (int) TradingSessionCalendar.sessionDate(t).toEpochDay();
            blocked[i] = RiskConfig.inNoEntryBlock(t) || SessionClassifier.blocksEntry(t);
        }
        for (int i = 0; i < n; i++) {
            sessionEnd[i] = i == n - 1 || ts[i + 1] - ts[i] > SESSION_GAP_SECONDS || seg[i + 1] != seg[i];
        }
    }

    /** Points to add to a bar of segment {@code from} to put it on segment {@code to}'s price scale. */
    double shift(int from, int to) { return cum[to] - cum[from]; }

    Candle candle(int i, double shift) {
        return new Candle(root, time(i), open[i] + shift, high[i] + shift, low[i] + shift, close[i] + shift, volume[i]);
    }

    Instant time(int i) { return Instant.ofEpochSecond(ts[i]); }

    /** First bar at or after {@code t}; n when none. */
    int firstAtOrAfter(long t) {
        int p = Arrays.binarySearch(ts, t);
        return p >= 0 ? p : -p - 1;
    }

    static BarSeries build(String root, List<BarFiles.Raw> raw) {
        double tick = ContractSpecs.tickSize(root);
        Map<String, Long> bad = new TreeMap<>();
        long outOfOrder = 0;
        Map<String, Long> lastTs = new HashMap<>();
        List<BarFiles.Raw> ok = new ArrayList<>(raw.size());
        for (BarFiles.Raw b : raw) {
            Long prev = lastTs.put(b.contract(), b.ts());
            if (prev != null && b.ts() < prev) outOfOrder++;
            String why = defect(b, tick);
            if (why != null) bad.merge(why, 1L, Long::sum);
            else ok.add(b);
        }
        if (ok.isEmpty()) throw new IllegalArgumentException(root + ": no valid bars (" + bad + ")");
        ok.sort(Comparator.comparingLong(BarFiles.Raw::ts).thenComparing(BarFiles.Raw::contract)
                .thenComparing(Comparator.comparingLong(BarFiles.Raw::volume).reversed()));
        List<BarFiles.Raw> uniq = new ArrayList<>(ok.size());
        long same = 0;
        long conflicting = 0;
        boolean multi = false;
        for (BarFiles.Raw b : ok) {
            BarFiles.Raw p = uniq.isEmpty() ? null : uniq.get(uniq.size() - 1);
            if (p != null && p.ts() == b.ts() && p.contract().equals(b.contract())) {
                if (p.equals(b)) same++; else conflicting++; // the row with more volume is kept
                continue;
            }
            multi |= p != null && p.ts() == b.ts();
            uniq.add(b);
        }
        List<BarFiles.Raw> front = multi ? front(uniq) : uniq;

        int[] seg = new int[front.size()];
        List<String> contracts = new ArrayList<>(List.of(front.get(0).contract()));
        List<Double> cum = new ArrayList<>(List.of(0.0));
        List<String> rolls = new ArrayList<>();
        for (int i = 1; i < front.size(); i++) {
            BarFiles.Raw a = front.get(i - 1);
            BarFiles.Raw b = front.get(i);
            if (!a.contract().equals(b.contract())) {
                double gap = Math.round(gap(uniq, multi, a, b) / tick) * tick;
                contracts.add(b.contract());
                cum.add(cum.get(cum.size() - 1) + gap);
                rolls.add(String.format(Locale.ROOT, "%s %s->%s %+.2f", Instant.ofEpochSecond(b.ts()),
                        a.contract(), b.contract(), gap));
            }
            seg[i] = contracts.size() - 1;
        }
        long span = front.get(front.size() - 1).ts() - front.get(0).ts();
        if (front.get(0).contract().isEmpty() && span > 100L * 86400) {
            throw new IllegalArgumentException(root + ": " + span / 86400 + " days of bars without a contract or"
                    + " instrument_id column, so roll gaps cannot be told from price moves. Use a Databento CSV.");
        }
        BarSeries s = new BarSeries(root, front, seg, contracts, cum.stream().mapToDouble(Double::doubleValue).toArray());
        s.describe(raw.size(), bad, outOfOrder, same, conflicting, rolls);
        return s;
    }

    private static String defect(BarFiles.Raw b, double tick) {
        if (b.ts() % 60 != 0) return "not on a minute";
        for (double x : new double[] {b.open(), b.high(), b.low(), b.close()}) {
            if (!(x > 0)) return "missing or non-positive price";
            if (Math.abs(x / tick - Math.round(x / tick)) > 1e-4) return "price off the tick grid";
        }
        if (b.high() < Math.max(b.open(), b.close()) || b.low() > Math.min(b.open(), b.close())) return "high/low inconsistent";
        return b.volume() < 0 ? "negative volume" : null;
    }

    /** Volume leader of the previous trading day; never back to a contract already left. */
    private static List<BarFiles.Raw> front(List<BarFiles.Raw> all) {
        TreeMap<Long, Map<String, Long>> vol = new TreeMap<>();
        long[] dayOf = new long[all.size()];
        for (int i = 0; i < all.size(); i++) {
            BarFiles.Raw b = all.get(i);
            dayOf[i] = TradingSessionCalendar.sessionDate(Instant.ofEpochSecond(b.ts())).toEpochDay();
            vol.computeIfAbsent(dayOf[i], k -> new TreeMap<>()).merge(b.contract(), b.volume(), Long::sum);
        }
        Map<Long, String> pick = new HashMap<>();
        Set<String> left = new HashSet<>();
        String cur = leader(vol.firstEntry().getValue(), left); // the first day has no previous day
        Long prev = null;
        for (long d : vol.keySet()) {
            String lead = prev == null ? null : leader(vol.get(prev), left);
            if (lead != null && !lead.equals(cur)) {
                left.add(cur);
                cur = lead;
            }
            pick.put(d, cur);
            prev = d;
        }
        List<BarFiles.Raw> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).contract().equals(pick.get(dayOf[i]))) out.add(all.get(i));
        }
        return out;
    }

    private static String leader(Map<String, Long> v, Set<String> left) {
        String best = null;
        for (Map.Entry<String, Long> e : v.entrySet()) {
            if (!left.contains(e.getKey()) && (best == null || e.getValue() > v.get(best))) best = e.getKey();
        }
        return best;
    }

    /**
     * New price minus old price at the roll. With both contracts in the file: the median close
     * difference over the last 60 shared minutes before the roll. Otherwise the new open minus the old
     * close, which also contains the market's own move over that minute or break; it only shifts the
     * warm-up history, never a traded price.
     */
    private static double gap(List<BarFiles.Raw> all, boolean multi, BarFiles.Raw a, BarFiles.Raw b) {
        if (multi) {
            Map<Long, Double> old = new HashMap<>();
            Map<Long, Double> neu = new TreeMap<>(Comparator.reverseOrder());
            for (BarFiles.Raw r : all) {
                if (r.ts() >= b.ts() || r.ts() < b.ts() - 5 * 86400) continue;
                if (r.contract().equals(a.contract())) old.put(r.ts(), r.close());
                if (r.contract().equals(b.contract())) neu.put(r.ts(), r.close());
            }
            double[] d = neu.entrySet().stream().filter(e -> old.containsKey(e.getKey())).limit(60)
                    .mapToDouble(e -> e.getValue() - old.get(e.getKey())).sorted().toArray();
            if (d.length > 0) return d[d.length / 2];
        }
        return b.open() - a.close();
    }

    private void describe(int rows, Map<String, Long> bad, long outOfOrder, long same, long conflicting, List<String> rolls) {
        long zero = 0;
        long holes = 0;
        long missing = 0;
        long longest = 0;
        int longestAt = 0;
        int[] halt = new int[2];
        int[] total = new int[2];
        for (int i = 0; i < n; i++) {
            if (volume[i] == 0) zero++;
            ZonedDateTime z = time(i).atZone(SessionClassifier.ET);
            int dst = z.getZone().getRules().isDaylightSavings(z.toInstant()) ? 1 : 0;
            total[dst]++;
            // 17:00-18:00 ET is the daily halt in summer AND winter; bars there mean shifted timestamps
            if (z.getHour() == 17) halt[dst]++;
            if (i > 0 && ts[i] - ts[i - 1] > 60 && day[i] == day[i - 1]) {
                long m = (ts[i] - ts[i - 1]) / 60 - 1;
                holes++;
                missing += m;
                if (m > longest) {
                    longest = m;
                    longestAt = i;
                }
            }
        }
        quality.put("rows read / bars used", rows + " / " + n);
        quality.put("first / last bar (UTC open)", time(0) + " / " + time(n - 1));
        quality.put("contracts", contracts.size() == 1 && contracts.get(0).isEmpty()
                ? "one (the file does not name it)" : String.join(", ", contracts));
        quality.put("rolls (UTC, gap in points)", rolls.isEmpty() ? "none" : String.join("; ", rolls));
        quality.put("rejected rows", bad.isEmpty() ? "0" : bad.toString());
        quality.put("out of order (sorted)", Long.toString(outOfOrder));
        quality.put("duplicates identical / conflicting", same + " / " + conflicting);
        quality.put("zero-volume bars (kept)", Long.toString(zero));
        quality.put("missing minutes inside trading days", missing + " in " + holes + " holes"
                + (holes == 0 ? "" : ", longest " + longest + " min before " + time(longestAt)));
        boolean shifted = halt[0] > 0.01 * total[0] || halt[1] > 0.01 * total[1];
        quality.put("bars in the 17:00-18:00 ET halt (winter / summer)", halt[0] + " / " + halt[1]
                + (shifted ? " **WARNING: timestamps look shifted (time zone or DST)**" : ""));
    }
}
