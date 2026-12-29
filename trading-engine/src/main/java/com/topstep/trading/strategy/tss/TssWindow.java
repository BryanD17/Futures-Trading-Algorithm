package com.topstep.trading.strategy.tss;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The session openings TSS trades, by New York wall-clock time ({@code tss.windows}, docs/v8/MULTI_ACCOUNT_SPEC.md section 4).
 * A window that starts at or after 18:00 belongs to the NEXT Topstep trading day (the day rolls at 17:00 Chicago = 18:00 New York).
 */
public enum TssWindow {
    ASIA_OPEN(LocalTime.of(20, 0)),
    LONDON_OPEN(LocalTime.of(3, 0)),
    LONDON_CLOSE(LocalTime.of(10, 45)),
    NY_AM(LocalTime.of(9, 30)),
    NY_PM_CLOSE(LocalTime.of(15, 30));

    /** 18:00 New York = 17:00 Chicago all year: both zones change their clocks on the same dates. */
    private static final LocalTime SESSION_OPEN = LocalTime.of(18, 0);

    /** New York time at which the window starts. */
    public final LocalTime start;

    TssWindow(LocalTime start) { this.start = start; }

    /** The New York calendar date on which this window of the Topstep trading day {@code session} falls. */
    public LocalDate dateFor(LocalDate session) {
        return start.isBefore(SESSION_OPEN) ? session : session.minusDays(1);
    }

    /**
     * {@code tss.windows} as written in the properties file: names separated by commas, any case, in any order.
     *
     * @return the windows in the order of the trading day (ASIA_OPEN first), each once
     * @throws IllegalStateException on an unknown name or an empty list: guessing would trade the wrong hours
     */
    public static List<TssWindow> parse(String csv) {
        List<TssWindow> out = new ArrayList<>();
        for (String raw : (csv == null ? "" : csv).split(",")) {
            String name = raw.trim().toUpperCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            TssWindow w = Arrays.stream(values()).filter(v -> v.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("tss.windows: '" + raw.trim() + "' is not one of " + Arrays.toString(values())));
            if (!out.contains(w)) out.add(w);
        }
        if (out.isEmpty()) throw new IllegalStateException("tss.windows must name at least one of " + Arrays.toString(values()));
        out.sort((a, b) -> Integer.compare(minutesIntoSession(a), minutesIntoSession(b)));
        return List.copyOf(out);
    }

    /** Minutes after 18:00 New York, so that ASIA_OPEN (20:00) comes before LONDON_OPEN (03:00). */
    static int minutesIntoSession(TssWindow w) {
        int m = w.start.toSecondOfDay() / 60 - SESSION_OPEN.toSecondOfDay() / 60;
        return m < 0 ? m + 24 * 60 : m;
    }
}
