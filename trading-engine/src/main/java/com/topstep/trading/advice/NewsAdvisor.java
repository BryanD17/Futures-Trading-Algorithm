package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.news.calendar.CalendarRefresher;
import com.topstep.trading.news.calendar.NewsCalendar;
import com.topstep.trading.news.calendar.NewsCalendar.Entry;
import com.topstep.trading.news.impact.SurpriseCalculator;
import com.topstep.trading.news.model.EconomicRelease;
import com.topstep.trading.news.model.EventCategory;
import com.topstep.trading.strategy.BarAggregationManager;
import com.topstep.trading.strategy.InstrumentCharacteristics;
import com.topstep.trading.strategy.MarketStructureShiftDetector;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * News pause and post-release bias (docs/v7/NEWS.md).
 * <ol>
 *   <li>Skip from {@code news.pauseBeforeMinutes} before to {@code news.pauseAfterMinutes}
 *       after a high-impact USD release, both ends included.</li>
 *   <li>Then, until {@code news.biasMaxMinutes}: result and price reaction must not
 *       conflict with each other or with the trade. A conflict skips until a 15m
 *       market structure shift that starts after the pause points the trade's way.</li>
 * </ol>
 * Uses only {@link SetupSnapshot#decisionTime()}, the calendar in memory and bars from
 * {@link #onCandle}. Without a usable calendar or without bars it passes and says so.
 */
public final class NewsAdvisor implements SignalAdvisor {

    /** Releases this close together are one event (FOMC statement 14:00 + press conference 14:30). */
    static final Duration GROUP_GAP = Duration.ofMinutes(45);
    /** A move under this share of the pre-release 15m range is no reaction. */
    static final double FLAT_SHARE = 0.5;
    private static final int RANGE_BARS = 14;
    private static final int MIN_RANGE_BARS = 4;
    private static final Duration MAX_BAR_GAP = Duration.ofMinutes(10);
    private static final Duration KEEP = Duration.ofHours(26);
    private static final Duration LIVE_BAR_AGE = Duration.ofMinutes(5);

    private final Supplier<NewsCalendar> calendar;
    private final Runnable onLiveBar;
    private final SurpriseCalculator surprises = new SurpriseCalculator();
    private final Map<String, Bars> bars = new ConcurrentHashMap<>();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    public NewsAdvisor(Supplier<NewsCalendar> calendar) {
        this(calendar, () -> { });
    }

    private NewsAdvisor(Supplier<NewsCalendar> calendar, Runnable onLiveBar) {
        this.calendar = Objects.requireNonNull(calendar, "calendar");
        this.onLiveBar = onLiveBar;
    }

    /**
     * From {@code news.calendarFile}. OFF reads nothing. Downloads begin with the first
     * bar stamped "now", so a backtest or a unit test never opens a connection.
     */
    public static NewsAdvisor configured() {
        if (AdvisorChain.configuredMode("news") == Mode.OFF) return new NewsAdvisor(() -> NewsCalendar.EMPTY);
        String path = EngineConfig.current().getString("news.calendarFile", "").trim();
        CalendarRefresher refresher = new CalendarRefresher(path.isEmpty()
                ? Path.of(System.getProperty("user.home", "."), "topstep-trading", "news_calendar.csv") : Path.of(path));
        return new NewsAdvisor(refresher::calendar, refresher::start);
    }

    @Override
    public String name() { return "news"; }

    /** Completed 1m bars, in order. The wall clock here only decides whether to start downloading. */
    @Override
    public void onCandle(Candle candle) {
        if (candle.isPartial()) return;
        bars.computeIfAbsent(key(candle.getSymbol()), Bars::new).add(candle);
        if (candle.getTimestamp().isAfter(Instant.now().minus(LIVE_BAR_AGE))) onLiveBar.run();
    }

    @Override
    public Advice advise(SetupSnapshot setup) {
        Instant t = setup.decisionTime();
        Map<String, Double> f = new TreeMap<>();
        NewsCalendar.View view = calendar.get().at(t);
        if (!view.warning().isEmpty() && warned.add(view.warning() + t.atZone(NewsCalendar.ET).toLocalDate())) {
            EngineTelemetry.error("NewsAdvisor.calendar", view.warning() + " at " + t);
        }
        if (!view.usable()) return pass("no usable news calendar, passed through", view, f);

        List<Entry> events = view.highImpactUsd();
        Entry next = null;
        int last = -1;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).time().isAfter(t)) {
                next = events.get(i);
                break;
            }
            last = i;
        }
        if (next != null) f.put("news.minutesToNext", minutes(t, next.time()));
        if (last >= 0) f.put("news.minutesSinceLast", minutes(events.get(last).time(), t));

        String pause = pause(events, t);
        if (pause != null) return Advice.skip(name(), pause, f);
        if (last < 0) return pass("no release yet", view, f);
        Instant lastTime = events.get(last).time();
        Duration after = setting("news.pauseAfterMinutes", 10);
        if (!t.isBefore(lastTime.plus(setting("news.biasMaxMinutes", 120)))) return pass("no recent release", view, f);

        List<Entry> group = new ArrayList<>();
        for (int i = last; i >= 0; i--) {
            if (!group.isEmpty() && events.get(i).time().plus(GROUP_GAP).isBefore(group.get(0).time())) break;
            group.add(0, events.get(i));
        }
        return afterRelease(setup, group, lastTime.plus(after), view, f);
    }

    /** Resting entries must not fill inside the pause either. No usable calendar blocks nothing. */
    @Override
    public String entryBlock(Instant now) {
        NewsCalendar.View view = calendar.get().at(now);
        return view.usable() ? pause(view.highImpactUsd(), now) : null;
    }

    @Override
    public String dataStatus(Instant now, Collection<String> symbols) {
        NewsCalendar.View view = calendar.get().at(now);
        if (!view.usable()) return "MISSING: no news calendar covers " + now.atZone(NewsCalendar.ET).toLocalDate() + ", no pause will happen";
        String next = view.highImpactUsd().stream().filter(e -> e.time().isAfter(now)).findFirst()
                .map(e -> "next: " + e.event().getName() + " " + e.time().atZone(NewsCalendar.ET).toLocalDate() + " " + et(e.time()))
                .orElse("no later release in it");
        boolean forecasts = view.highImpactUsd().stream().anyMatch(e -> e.event().hasForecast());
        return "calendar loaded, " + next + (forecasts ? "" : "; no forecasts (price reaction alone decides)")
                + (view.warning().isEmpty() ? "" : "; WARNING " + view.warning());
    }

    /** The release whose pause holds {@code t}, both ends included, or null. */
    private static String pause(List<Entry> events, Instant t) {
        Duration before = setting("news.pauseBeforeMinutes", 5);
        Duration after = setting("news.pauseAfterMinutes", 10);
        Entry last = null;
        for (Entry e : events) {   // ascending
            if (e.time().isAfter(t)) {
                if (!t.isBefore(e.time().minus(before))) return e.event().getName() + " at " + et(e.time()) + ", pause before release";
                break;
            }
            last = e;
        }
        return last != null && !t.isAfter(last.time().plus(after))
                ? last.event().getName() + " at " + et(last.time()) + ", pause after release" : null;
    }

    private Advice afterRelease(SetupSnapshot setup, List<Entry> group, Instant pauseEnd,
                                NewsCalendar.View view, Map<String, Double> f) {
        Instant t = setup.decisionTime();
        int side = setup.isLong() ? 1 : -1;
        String names = String.join(" + ", group.stream().map(e -> e.event().getName()).distinct().toList());

        Integer result = isIndex(setup.symbol()) ? resultSign(group, t) : null;
        if (result != null) f.put("news.surpriseSign", (double) result);
        String resultText = result == null ? "no usable result, price reaction only" : "result " + word(result);

        Bars b = bars.get(key(setup.symbol()));
        Reaction r = b == null ? null : b.reaction(group.get(0).time(), group.get(group.size() - 1).time(), pauseEnd, t);
        if (r == null) return pass(names + ": no bars around the release, passed through", view, f);
        double ticks = r.points() / InstrumentCharacteristics.getProfile(setup.symbol()).getTickSize();
        f.put("news.reactionTicks", ticks);

        int res = result == null ? 0 : result;
        boolean split = res != 0 && r.sign() != 0 && res != r.sign();
        int bias = r.sign() != 0 ? r.sign() : res;
        String why = names + ": " + resultText + ", price " + word(r.sign())
                + String.format(Locale.ROOT, " (%+.0f ticks)", ticks);
        if (!split && bias == 0) {
            f.put("news.agreement", 0.0);
            return pass(why + ", no bias", view, f);
        }
        if (!split && bias == side) {
            f.put("news.agreement", 1.0);
            return pass(why + ", agrees with the trade", view, f);
        }
        int mss = b.shiftAfter(pauseEnd, t);
        if (mss == side) {
            f.put("news.agreement", 1.0);
            return pass(why + ", cleared by a 15m MSS " + word(mss), view, f);
        }
        f.put("news.agreement", -1.0);
        return Advice.skip(name(), why + (split ? ", result and price conflict" : ", against the trade")
                + (mss == 0 ? "; waiting for a 15m MSS" : "; 15m MSS " + word(mss)), f);
    }

    /**
     * +1 / -1 for the index, 0 in line or mixed, null when nothing usable is known. Only
     * inflation has a fixed sign (hotter = bearish). Jobs, growth and Fed releases can cut
     * either way depending on the regime, so for them price alone decides.
     */
    private Integer resultSign(List<Entry> group, Instant t) {
        boolean known = false;
        boolean up = false;
        boolean down = false;
        for (Entry e : group) {
            Double actual = e.actualKnownAt(t);
            if (actual == null || !e.event().hasForecast() || e.event().getCategory() != EventCategory.INFLATION) continue;
            EconomicRelease release = EconomicRelease.builder().event(e.event()).actual(actual).releaseTime(e.time()).build();
            surprises.calculateSurprise(release);
            known = true;
            switch (release.getSurpriseDirection()) {
                case BETTER_THAN_EXPECTED -> down = true;   // "better" = higher = good for the dollar, bad for the index
                case WORSE_THAN_EXPECTED -> up = true;
                case INLINE -> { }
            }
        }
        if (!known) return null;
        return up == down ? 0 : up ? 1 : -1;
    }

    private Advice pass(String reason, NewsCalendar.View view, Map<String, Double> f) {
        return Advice.pass(name(), view.warning().isEmpty() ? reason : reason + " [WARNING " + view.warning() + "]", f);
    }

    private static Duration setting(String key, int def) {
        return Duration.ofMinutes(Math.max(0, EngineConfig.current().getInt(key, def)));
    }

    private static double minutes(Instant from, Instant to) { return Duration.between(from, to).toMillis() / 60000.0; }

    private static String et(Instant t) { return t.atZone(NewsCalendar.ET).toLocalTime() + " ET"; }

    private static String word(int sign) { return sign > 0 ? "bullish" : sign < 0 ? "bearish" : "neutral"; }

    /** Gold has no fixed answer to inflation (hedge against it, hurt by higher rates): price decides. */
    private static boolean isIndex(String symbol) { return !key(symbol).endsWith("GC"); }

    private static String key(String symbol) { return symbol.toUpperCase(Locale.ROOT); }

    private record Reaction(double points, int sign) {}

    /** Bars of one symbol. Everything carries the stamp of the bar that made it known, for no look-ahead. */
    private static final class Bars {
        private record Range(Instant knownAt, Instant start, double size) {}
        private record Shift(Instant knownAt, Instant start, int sign) {}

        private final TreeMap<Instant, Double> closes = new TreeMap<>();
        private final Deque<Range> ranges = new ArrayDeque<>();
        private final Deque<Shift> shifts = new ArrayDeque<>();
        private final BarAggregationManager aggregation;
        private final MarketStructureShiftDetector detector = MarketStructureShiftDetector.forStdvOte();

        Bars(String symbol) { aggregation = new BarAggregationManager(symbol, 100); }

        synchronized void add(Candle c) {
            Instant at = c.getTimestamp();
            if (!closes.isEmpty() && !at.isAfter(closes.lastKey())) return;   // replayed or out of order
            closes.put(at, c.getClose());
            Candle m15 = aggregation.processCandle(c).get(BarAggregationManager.Timeframe.M15);
            if (m15 != null) {
                ranges.addLast(new Range(at, m15.getTimestamp(), m15.getRange()));
                MarketStructureShiftDetector.MSS mss = detector.update(m15);
                if (mss != null) shifts.addLast(new Shift(at, m15.getTimestamp(), mss.isBullish ? 1 : -1));
            }
            Instant old = at.minus(KEEP);
            closes.headMap(old).clear();
            while (!ranges.isEmpty() && ranges.peekFirst().knownAt().isBefore(old)) ranges.removeFirst();
            while (!shifts.isEmpty() && shifts.peekFirst().knownAt().isBefore(old)) shifts.removeFirst();
        }

        /** Last close before the first release against the last close inside the pause; null without enough bars. */
        synchronized Reaction reaction(Instant first, Instant last, Instant pauseEnd, Instant t) {
            Map.Entry<Instant, Double> base = closes.lowerEntry(first);
            Map.Entry<Instant, Double> end = closes.floorEntry(t.isBefore(pauseEnd) ? t : pauseEnd);
            if (base == null || end == null || base.getKey().isBefore(first.minus(MAX_BAR_GAP))
                    || end.getKey().isBefore(last) || end.getKey().isBefore(pauseEnd.minus(MAX_BAR_GAP))) return null;
            double sum = 0;
            int n = 0;
            for (var it = ranges.descendingIterator(); it.hasNext() && n < RANGE_BARS; ) {
                Range r = it.next();
                if (r.start().plusSeconds(900).isAfter(first)) continue;
                sum += r.size();
                n++;
            }
            if (n < MIN_RANGE_BARS) return null;
            double points = end.getValue() - base.getValue();
            return new Reaction(points, Math.abs(points) < FLAT_SHARE * sum / n ? 0 : (int) Math.signum(points));
        }

        /** Direction of the newest shift whose 15m bar opened at or after {@code from} and was known at t; 0 = none. */
        synchronized int shiftAfter(Instant from, Instant t) {
            for (var it = shifts.descendingIterator(); it.hasNext(); ) {
                Shift s = it.next();
                if (!s.knownAt().isAfter(t) && !s.start().isBefore(from)) return s.sign();
            }
            return 0;
        }
    }
}
