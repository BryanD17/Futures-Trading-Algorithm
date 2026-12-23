package com.topstep.trading.news.calendar;

import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.news.calendar.NewsCalendar.Entry;
import com.topstep.trading.news.calendar.NewsCalendar.Feed;
import com.topstep.trading.news.model.Currency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * All calendar I/O. Reads the files once at construction, then (only after
 * {@link #start()}) one daemon thread keeps the calendar fresh. Readers take the
 * immutable {@link #calendar()} and never wait.
 *
 * <p>An owner-supplied CSV at {@code news.calendarFile} is read-only and switches the
 * network off: that is the backtest mode.
 */
public final class CalendarRefresher {

    /** The only network access; replaced in tests. */
    public interface Http {
        /** Body of a 200 answer; {@code body == null} = GET. Anything else throws. */
        String send(String url, String body) throws IOException, InterruptedException;
    }

    private static final Logger log = LoggerFactory.getLogger(CalendarRefresher.class);

    static final Map<String, String> SCHEDULES = Map.of(
            NewsCalendar.BLS, "https://www.bls.gov/schedule/news_release/bls.ics",
            NewsCalendar.BEA, "https://www.bea.gov/news/schedule/ics/online-calendar-subscription.ics");
    public static final String WEEKLY_FILE = "ff_calendar_thisweek.json";
    static final Duration REFRESH = Duration.ofHours(12);
    static final Duration FIRST_RETRY = Duration.ofMinutes(5);
    static final Duration MAX_RETRY = Duration.ofHours(6);
    static final Duration ACTUALS_WINDOW = Duration.ofMinutes(120);
    /** Below the 25 a day BLS allows without a key. */
    static final int BLS_DAILY_BUDGET = 20;

    private final Path file;
    private final Path weeklyFile;
    private final Clock clock;
    private final Http http;
    private final boolean ownerFile;

    private final Map<String, Feed> downloaded = new LinkedHashMap<>();
    private final List<Feed> bundled = new ArrayList<>();
    private Feed weekly;
    private long weeklyStamp = Long.MIN_VALUE;
    private final Map<String, Instant> nextTry = new HashMap<>();
    private final Map<String, Integer> failures = new HashMap<>();
    private final Map<String, Entry> actuals = new HashMap<>();
    private Instant lastActualsTry = Instant.MIN;
    private LocalDate budgetDay;
    private int budgetUsed;

    private volatile NewsCalendar calendar = NewsCalendar.EMPTY;
    private ScheduledExecutorService worker;

    public CalendarRefresher(Path file) {
        this(file, Clock.systemUTC(), jdkHttp());
    }

    public CalendarRefresher(Path file, Clock clock, Http http) {
        this.file = file.toAbsolutePath();
        this.weeklyFile = this.file.resolveSibling(WEEKLY_FILE);
        this.clock = clock;
        this.http = http;
        String text = read(this.file);
        this.ownerFile = text != null && !CalendarFormats.isCache(text);
        if (ownerFile) {
            List<Entry> rows = new ArrayList<>();
            CalendarFormats.readCsv(text).values().forEach(rows::addAll);
            calendar = new NewsCalendar(List.of(Feed.fixed(NewsCalendar.IMPORT, rows)));
            log.info("news calendar: {} rows from {}", rows.size(), this.file);
            return;
        }
        if (text != null) CalendarFormats.readCache(text).forEach(f -> downloaded.put(f.source(), f));
        loadBundled();
        loadWeekly();
        publish();
    }

    public NewsCalendar calendar() { return calendar; }

    /** Start the background thread (idempotent; no-op with an owner-supplied file). */
    public synchronized void start() {
        if (ownerFile || worker != null) return;
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "news-calendar");
            t.setDaemon(true);
            return t;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                EngineTelemetry.error("CalendarRefresher.tick", e);   // keep the schedule alive
            }
        }, 0, 60, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        if (worker != null) worker.shutdownNow();
        worker = null;
    }

    /** One pass of the background work: whatever is due now. */
    void tick() {
        if (ownerFile) return;
        Instant now = clock.instant();
        loadWeekly();
        boolean fetched = false;
        for (Map.Entry<String, String> s : SCHEDULES.entrySet()) {
            if (now.isBefore(nextTry.getOrDefault(s.getKey(), Instant.MIN))) continue;
            fetched |= refresh(s.getKey(), s.getValue(), now);
        }
        if (fetched) writeCache();
        fetchActuals(now);
        publish();
    }

    private boolean refresh(String source, String url, Instant now) {
        try {
            List<Entry> rows = CalendarFormats.readIcs(http.send(url, null), source);
            if (rows.isEmpty()) throw new IOException("no known release in the answer");
            downloaded.put(source, Feed.downloaded(source, rows, now));
            failures.remove(source);
            nextTry.put(source, now.plus(REFRESH));
            return true;
        } catch (IOException | RuntimeException e) {
            int n = failures.merge(source, 1, Integer::sum);
            Duration wait = FIRST_RETRY.multipliedBy(1L << Math.min(n - 1, 10));
            nextTry.put(source, now.plus(wait.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : wait));
            EngineTelemetry.error("CalendarRefresher." + source, "download failed (" + n + "): " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Ask BLS only while a release that has a forecast still lacks its actual. */
    private void fetchActuals(Instant now) {
        List<Entry> open = new ArrayList<>();
        if (weekly != null) {
            for (Entry e : weekly.entries()) {
                // USD only: the export lists "CPI m/m" and "Unemployment Rate" for other countries too
                if (e.event().getCurrency() == Currency.USD
                        && e.event().hasForecast() && BlsActuals.supports(e.event().getName())
                        && !actuals.containsKey(e.event().getId())
                        && !e.time().isAfter(now) && e.time().plus(ACTUALS_WINDOW).isAfter(now)) open.add(e);
            }
        }
        if (open.isEmpty()) return;
        boolean early = open.stream().anyMatch(e -> e.time().plusSeconds(900).isAfter(now));
        if (lastActualsTry.isAfter(now.minus(Duration.ofMinutes(early ? 3 : 10)))) return;
        LocalDate day = now.atZone(NewsCalendar.ET).toLocalDate();
        if (!day.equals(budgetDay)) {
            budgetDay = day;
            budgetUsed = 0;
        }
        if (budgetUsed >= BLS_DAILY_BUDGET) return;
        budgetUsed++;
        lastActualsTry = now;
        try {
            Map<String, Double> values = BlsActuals.parse(http.send(BlsActuals.URL, BlsActuals.requestBody()),
                    YearMonth.from(day).minusMonths(1));
            Instant known = clock.instant();
            for (Entry e : open) {
                Double v = values.get(e.event().getName().toLowerCase(Locale.ROOT).trim());
                if (v != null) actuals.put(e.event().getId(), new Entry(e.event(), v, known));
            }
        } catch (IOException | RuntimeException e) {
            EngineTelemetry.error("CalendarRefresher.blsApi", String.valueOf(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void publish() {
        List<Feed> feeds = new ArrayList<>(downloaded.values());
        feeds.addAll(bundled);
        if (weekly != null) {
            feeds.add(new Feed(weekly.source(), false,
                    weekly.entries().stream().map(e -> actuals.getOrDefault(e.event().getId(), e)).toList(),
                    weekly.validFrom(), weekly.validTo()));
        }
        calendar = new NewsCalendar(feeds);
    }

    private void loadBundled() {
        try (InputStream in = CalendarRefresher.class.getResourceAsStream("/news/official_releases.csv")) {
            if (in == null) throw new IOException("news/official_releases.csv is not on the classpath");
            CalendarFormats.readCsv(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .forEach((source, rows) -> bundled.add(Feed.fixed(source, rows)));
        } catch (IOException e) {
            EngineTelemetry.error("CalendarRefresher.bundled", e);
        }
    }

    private void loadWeekly() {
        try {
            if (!Files.isRegularFile(weeklyFile)) return;
            long stamp = Files.getLastModifiedTime(weeklyFile).toMillis();
            if (stamp == weeklyStamp) return;
            weeklyStamp = stamp;
            weekly = CalendarFormats.readWeeklyJson(Files.readString(weeklyFile));
        } catch (IOException | RuntimeException e) {
            EngineTelemetry.error("CalendarRefresher.weekly", weeklyFile + ": " + e.getMessage());
        }
    }

    private void writeCache() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, CalendarFormats.writeCache(new ArrayList<>(downloaded.values())));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EngineTelemetry.error("CalendarRefresher.cache", e);
        }
    }

    private static String read(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p) : null;
        } catch (IOException e) {
            EngineTelemetry.error("CalendarRefresher.read", e);
            return null;
        }
    }

    private static Http jdkHttp() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return (url, body) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "futures-engine-calendar/1.0");
            if (body == null) b.GET();
            else b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            // The request timeout ends with the headers; this also bounds a body that stalls.
            var pending = client.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> r;
            try {
                r = pending.get(45, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException e) {
                pending.cancel(true);
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                throw new IOException(cause.getClass().getSimpleName() + " from " + URI.create(url).getHost()
                        + (cause.getMessage() == null ? "" : ": " + cause.getMessage()), cause);
            }
            if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " from " + URI.create(url).getHost());
            return r.body();
        };
    }
}
