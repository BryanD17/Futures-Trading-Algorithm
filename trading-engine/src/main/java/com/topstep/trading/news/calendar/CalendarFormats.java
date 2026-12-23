package com.topstep.trading.news.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.topstep.trading.news.calendar.NewsCalendar.Entry;
import com.topstep.trading.news.calendar.NewsCalendar.Feed;
import com.topstep.trading.news.model.Currency;
import com.topstep.trading.news.model.EconomicEvent;
import com.topstep.trading.news.model.EventCategory;
import com.topstep.trading.news.model.EventImpact;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure text parsers for the calendar inputs (formats: docs/v7/NEWS.md). A bad row is
 * skipped and logged, never guessed: a release at a wrong time is worse than none.
 */
public final class CalendarFormats {

    private static final Logger log = LoggerFactory.getLogger(CalendarFormats.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter ICS_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
    private static final String FETCHED = "# fetched.";
    static final String HEADER = "date,time,name,currency,impact,category,forecast,actual,previous,unit,actual_at,source";

    private CalendarFormats() {}

    // ── CSV (same columns as MockCalendarProvider plus optional actual_at, source) ──

    /** True when the text is this engine's download cache, false for an owner-supplied file. */
    public static boolean isCache(String csv) {
        return csv.lines().anyMatch(l -> l.startsWith(FETCHED));
    }

    /** Cache: one downloaded feed per source. */
    public static List<Feed> readCache(String csv) {
        Map<String, List<Entry>> rows = readCsv(csv);
        List<Feed> out = new ArrayList<>();
        csv.lines().filter(l -> l.startsWith(FETCHED)).forEach(l -> {
            try {
                String[] kv = l.substring(FETCHED.length()).split("=", 2);
                out.add(Feed.downloaded(kv[0].trim(), rows.getOrDefault(kv[0].trim(), List.of()), Instant.parse(kv[1].trim())));
            } catch (DateTimeException | ArrayIndexOutOfBoundsException e) {
                log.warn("calendar cache: unreadable line skipped: {}", l);
            }
        });
        return out;
    }

    public static String writeCache(List<Feed> feeds) {
        StringBuilder sb = new StringBuilder(HEADER).append('\n');
        for (Feed f : feeds) {
            if (f.downloaded()) {
                sb.append(FETCHED).append(f.source()).append('=').append(f.validTo().minus(NewsCalendar.MAX_AGE)).append('\n');
            }
        }
        for (Feed f : feeds) {
            if (!f.downloaded()) continue;
            for (Entry e : f.entries()) {
                EconomicEvent ev = e.event();
                LocalDateTime et = LocalDateTime.ofInstant(e.time(), NewsCalendar.ET);
                sb.append(et.toLocalDate()).append(',').append(et.toLocalTime()).append(",\"")
                        .append(ev.getName().replace("\"", "")).append("\",").append(ev.getCurrency()).append(',')
                        .append(ev.getImpact()).append(',').append(ev.getCategory()).append(",,,,,,")
                        .append(f.source()).append('\n');
            }
        }
        return sb.toString();
    }

    /** Rows by source; rows without a source go under {@link NewsCalendar#IMPORT}. */
    public static Map<String, List<Entry>> readCsv(String csv) {
        Map<String, List<Entry>> out = new LinkedHashMap<>();
        for (String line : csv.replace("\uFEFF", "").lines().toList()) {
            if (line.isBlank() || line.startsWith("#") || line.toLowerCase(Locale.ROOT).startsWith("date,")) continue;
            String[] p = line.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            try {
                String name = text(p, 2);
                if (name.isEmpty()) throw new IllegalArgumentException("no name");
                Instant time = LocalDate.parse(text(p, 0)).atTime(LocalTime.parse(padHour(text(p, 1))))
                        .atZone(NewsCalendar.ET).toInstant();
                EconomicEvent event = event(name, Currency.valueOf(text(p, 3).toUpperCase(Locale.ROOT)),
                        impact(text(p, 4)), time, number(text(p, 6)), number(text(p, 8)));
                String at = text(p, 10);
                String source = text(p, 11);
                out.computeIfAbsent(source.isEmpty() ? NewsCalendar.IMPORT : source, k -> new ArrayList<>())
                        .add(new Entry(event, number(text(p, 7)), at.isEmpty() ? null : Instant.parse(at)));
            } catch (RuntimeException e) {
                log.warn("calendar row skipped ({}): {}", e.getMessage(), line);
            }
        }
        return out;
    }

    // ── iCalendar (BLS, BEA) ──

    /** Market-moving releases only; unlisted titles and all-day or cancelled items are ignored. */
    public static List<Entry> readIcs(String ics, String source) {
        List<Entry> out = new ArrayList<>();
        String summary = null;
        Instant start = null;
        boolean cancelled = false;
        for (String line : ics.replaceAll("\r?\n[ \t]", "").lines().toList()) {
            String upper = line.toUpperCase(Locale.ROOT);
            if (upper.equals("BEGIN:VEVENT")) {
                summary = null;
                start = null;
                cancelled = false;
            } else if (upper.startsWith("SUMMARY") && line.indexOf(':') > 0) {
                summary = line.substring(line.indexOf(':') + 1).replace("\\,", ",").trim();
            } else if (upper.startsWith("DTSTART")) {
                start = icsTime(line);
            } else if (upper.equals("STATUS:CANCELLED")) {
                cancelled = true;
            } else if (upper.equals("END:VEVENT") && summary != null && start != null && !cancelled
                    && isMajorRelease(summary, source)) {
                out.add(new Entry(event(summary, Currency.USD, EventImpact.HIGH, start, null, null), null, null));
            }
        }
        return out;
    }

    static boolean isMajorRelease(String title, String source) {
        if (source.equals(NewsCalendar.BLS)) {
            return title.equals("Consumer Price Index") || title.equals("Producer Price Index")
                    || title.equals("Employment Situation");
        }
        return title.contains("Personal Income and Outlays")
                || title.matches("(GDP|Gross Domestic Product).*Estimate.*");
    }

    /** UTC ("...Z"), or local in TZID; BLS writes TZID=US-Eastern, which is not a Java zone id. */
    private static Instant icsTime(String line) {
        try {
            int colon = line.lastIndexOf(':');
            String value = line.substring(colon + 1).trim();
            if (value.endsWith("Z")) {
                return LocalDateTime.parse(value.substring(0, value.length() - 1), ICS_TIME).toInstant(ZoneOffset.UTC);
            }
            int tz = line.indexOf("TZID=");
            String id = tz < 0 ? "US-Eastern" : line.substring(tz + 5, colon).split(";")[0].replace("\"", "");
            ZoneId zone = id.equals("US-Eastern") ? NewsCalendar.ET : ZoneId.of(id);
            return LocalDateTime.parse(value, ICS_TIME).atZone(zone).toInstant();
        } catch (DateTimeException e) {
            return null;   // all-day entry or unknown zone
        }
    }

    // ── weekly export JSON: [{title,country,date,impact,forecast,previous}] ──

    public static Feed readWeeklyJson(String json) throws IOException {
        JsonNode root = JSON.readTree(json);
        if (root == null || !root.isArray()) throw new IOException("weekly export is not a JSON list");
        List<Entry> all = new ArrayList<>();
        for (JsonNode n : root) {
            try {
                Currency currency = Currency.valueOf(n.path("country").asText());
                all.add(new Entry(event(n.path("title").asText().trim(), currency, impact(n.path("impact").asText()),
                        OffsetDateTime.parse(n.path("date").asText()).toInstant(),
                        number(n.path("forecast").asText()), number(n.path("previous").asText())), null, null));
            } catch (RuntimeException e) {
                log.debug("weekly export row skipped: {}", n);   // "All" country, holidays
            }
        }
        return Feed.fixed(NewsCalendar.WEEKLY, all);
    }

    // ── shared ──

    static EconomicEvent event(String name, Currency currency, EventImpact impact, Instant time,
                               Double forecast, Double previous) {
        return EconomicEvent.builder().id(time + "|" + name).name(name).currency(currency).impact(impact)
                .category(category(name)).scheduledTime(time).forecast(forecast).previous(previous).unit("").build();
    }

    /** From the title, so every source and the backtest classify the same way. */
    static EventCategory category(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.matches(".*\\b(cpi|ppi|pce)\\b.*") || n.contains("consumer price") || n.contains("producer price")
                || n.contains("personal income and outlays") || n.contains("personal consumption expenditures")) {
            return EventCategory.INFLATION;
        }
        if (n.contains("payroll") || n.contains("employment") || n.contains("jobless") || n.contains("hourly earnings")) {
            return EventCategory.EMPLOYMENT;
        }
        if (n.contains("fomc") || n.contains("federal funds") || n.contains("fed ")) return EventCategory.CENTRAL_BANK;
        if (n.contains("gdp") || n.contains("gross domestic")) return EventCategory.GDP_GROWTH;
        if (n.matches(".*\\b(pmi|ism)\\b.*")) return EventCategory.PMI_SURVEYS;
        if (n.contains("retail sales") || n.contains("consumer")) return EventCategory.CONSUMER;
        return EventCategory.OTHER;
    }

    private static EventImpact impact(String raw) {
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "HIGH", "H", "3" -> EventImpact.HIGH;
            case "MEDIUM", "M", "2" -> EventImpact.MEDIUM;
            case "LOW", "L", "1" -> EventImpact.LOW;
            default -> throw new IllegalArgumentException("impact '" + raw + "'");
        };
    }

    private static String text(String[] p, int i) {
        return i < p.length ? p[i].trim().replace("\"", "").trim() : "";
    }

    private static String padHour(String t) { return t.length() == 4 ? "0" + t : t; }

    /** "0.3%" -> 0.3, "180K" -> 180; actual and forecast must use the same unit. Blank -> null. */
    private static Double number(String raw) {
        String v = raw.trim().replaceAll("[%KMBT,]", "");
        if (v.isEmpty() || v.equals("-")) return null;
        double d = Double.parseDouble(v);
        if (!Double.isFinite(d)) throw new IllegalArgumentException("number '" + raw + "'");
        return d;
    }
}
