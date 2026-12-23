package com.topstep.trading.news.calendar;

import com.topstep.trading.news.model.Currency;
import com.topstep.trading.news.model.EconomicEvent;
import com.topstep.trading.news.model.EventImpact;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Immutable calendar made of independent feeds. {@link #at(Instant)} answers from the
 * feeds that are valid at a MARKET time, so live and backtest use the same rules and
 * no wall clock is involved. A stale feed is ignored, never trusted.
 */
public final class NewsCalendar {

    public static final ZoneId ET = ZoneId.of("America/New_York");
    /** A downloaded schedule is trusted this long after the last good download. */
    public static final Duration MAX_AGE = Duration.ofHours(72);

    public static final String BLS = "bls";
    public static final String BEA = "bea";
    public static final String FOMC = "fomc";
    /** Owner-supplied CSV; when present it is the only feed. */
    public static final String IMPORT = "import";
    /** Weekly export the owner downloaded; adds forecasts and the non-agency releases. */
    public static final String WEEKLY = "weekly";
    private static final List<String> AGENCIES = List.of(BLS, BEA, FOMC);

    public static final NewsCalendar EMPTY = new NewsCalendar(List.of());

    /** @param actualAt when the actual became known; an actual is invisible before that */
    public record Entry(EconomicEvent event, Double actual, Instant actualAt) {
        public Entry {
            Objects.requireNonNull(event, "event");
            if (actual != null && actualAt == null) actualAt = event.getScheduledTime();
        }

        public Instant time() { return event.getScheduledTime(); }

        public Double actualKnownAt(Instant t) {
            return actual == null || actualAt.isAfter(t) ? null : actual;
        }
    }

    /** One source, valid for decisions in [validFrom, validTo]. */
    public record Feed(String source, boolean downloaded, List<Entry> entries, Instant validFrom, Instant validTo) {
        public Feed {
            List<Entry> sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparing(Entry::time));
            entries = List.copyOf(sorted);
        }

        /** A schedule fetched from its publisher at {@code fetchedAt}. */
        public static Feed downloaded(String source, List<Entry> entries, Instant fetchedAt) {
            return new Feed(source, true, entries, Instant.MIN, fetchedAt.plus(MAX_AGE));
        }

        /** A fixed file: valid from the ET day of its first row to the end of the ET day of its last row. */
        public static Feed fixed(String source, List<Entry> entries) {
            if (entries.isEmpty()) return new Feed(source, false, entries, Instant.MAX, Instant.MIN);
            Instant first = entries.stream().map(Entry::time).min(Comparator.naturalOrder()).orElseThrow();
            Instant last = entries.stream().map(Entry::time).max(Comparator.naturalOrder()).orElseThrow();
            return new Feed(source, false, entries,
                    first.atZone(ET).toLocalDate().atStartOfDay(ET).toInstant(),
                    last.atZone(ET).toLocalDate().plusDays(1).atStartOfDay(ET).toInstant().minusNanos(1));
        }

        boolean validAt(Instant t) { return !t.isBefore(validFrom) && !t.isAfter(validTo); }

        Instant lastTime() { return entries.isEmpty() ? Instant.MIN : entries.get(entries.size() - 1).time(); }
    }

    /** @param usable false = nothing covers this time; @param warning "" or what is missing/stale */
    public record View(boolean usable, List<Entry> highImpactUsd, String warning) {}

    private final List<Feed> feeds;

    public NewsCalendar(List<Feed> feeds) {
        this.feeds = List.copyOf(feeds);
    }

    public List<Feed> feeds() { return feeds; }

    public View at(Instant t) {
        List<Feed> imports = feeds.stream().filter(f -> f.source().equals(IMPORT)).toList();
        if (!imports.isEmpty()) {
            List<Entry> rows = new ArrayList<>();
            for (Feed f : imports) if (f.validAt(t)) rows.addAll(f.entries());
            boolean ok = imports.stream().anyMatch(f -> f.validAt(t));
            return new View(ok, highUsd(rows), ok ? "" : "the calendar file does not cover this date");
        }
        List<Entry> rows = new ArrayList<>();
        boolean weekly = false;
        for (Feed f : feeds) {
            if (f.source().equals(WEEKLY) && f.validAt(t)) {
                rows.addAll(f.entries());
                weekly = true;
            }
        }
        List<String> missing = new ArrayList<>();
        boolean usable = weekly;
        for (String agency : AGENCIES) {
            Feed live = null;
            Feed bundled = null;
            for (Feed f : feeds) {
                if (!f.source().equals(agency) || !f.validAt(t)) continue;
                if (f.downloaded()) live = f; else bundled = f;
            }
            if (live != null) rows.addAll(live.entries());
            if (bundled != null) {
                // The live schedule wins for the period it covers (a release can be moved).
                Instant superseded = live == null ? Instant.MIN : live.lastTime();
                for (Entry e : bundled.entries()) if (e.time().isAfter(superseded)) rows.add(e);
            }
            if (live != null || bundled != null) usable = true;
            else if (!weekly) missing.add(agency);
        }
        return new View(usable, highUsd(rows),
                missing.isEmpty() ? "" : "calendar missing or stale: " + String.join(", ", missing));
    }

    private static List<Entry> highUsd(List<Entry> rows) {
        return rows.stream()
                .filter(e -> e.event().getImpact() == EventImpact.HIGH && e.event().getCurrency() == Currency.USD)
                .sorted(Comparator.comparing(Entry::time))
                .toList();
    }
}
