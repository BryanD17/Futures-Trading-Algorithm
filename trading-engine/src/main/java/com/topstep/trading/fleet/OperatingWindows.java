package com.topstep.trading.fleet;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * V8 spec section 3.4: the New York clock times in which a strategy may enter. {@code "10:00-15:30"} or several,
 * comma-separated; a window may wrap midnight ({@code "20:00-00:30"}). An empty list means "any time".
 */
public final class OperatingWindows {

    public static final ZoneId ET = ZoneId.of("America/New_York");

    public record Window(LocalTime start, LocalTime end) {
        /** Start inclusive, end exclusive. */
        public boolean contains(LocalTime t) {
            if (start.equals(end)) return true;   // a 24 h window
            return start.isBefore(end) ? !t.isBefore(start) && t.isBefore(end) : !t.isBefore(start) || t.isBefore(end);
        }

        @Override public String toString() { return start + "-" + end; }
    }

    private final List<Window> windows;

    private OperatingWindows(List<Window> windows) { this.windows = List.copyOf(windows); }

    /** No restriction. */
    public static final OperatingWindows ANY = new OperatingWindows(List.of());

    /** @throws IllegalStateException with the key in the message when the text is not {@code HH:MM-HH:MM[,..]} */
    public static OperatingWindows parse(String key, String text) {
        if (text == null || text.isBlank()) return ANY;
        List<Window> out = new ArrayList<>();
        for (String part : text.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            String[] se = p.split("-");
            if (se.length != 2) throw new IllegalStateException(key + "='" + text + "': expected HH:MM-HH:MM");
            try {
                out.add(new Window(LocalTime.parse(se[0].trim()), LocalTime.parse(se[1].trim())));
            } catch (RuntimeException e) {
                throw new IllegalStateException(key + "='" + text + "': expected HH:MM-HH:MM");
            }
        }
        return new OperatingWindows(out);
    }

    public static OperatingWindows of(List<Window> windows) { return new OperatingWindows(windows); }

    public boolean isAny() { return windows.isEmpty(); }

    public List<Window> windows() { return windows; }

    public boolean contains(Instant now) {
        if (windows.isEmpty()) return true;
        LocalTime t = now.atZone(ET).toLocalTime();
        for (Window w : windows) if (w.contains(t)) return true;
        return false;
    }

    @Override public String toString() {
        if (windows.isEmpty()) return "any time";
        StringBuilder sb = new StringBuilder();
        for (Window w : windows) sb.append(sb.length() == 0 ? "" : ",").append(w);
        return sb.append(" ET").toString();
    }
}
