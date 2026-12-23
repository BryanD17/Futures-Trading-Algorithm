package com.topstep.trading.risk;

import com.topstep.trading.event.EngineTelemetry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What must survive a restart, as {@code key=value} lines in one small file the owner can read. Written on every
 * change, through a temporary file, so a crash leaves the old or the new content and never half of one.
 */
public final class DayStateFile {

    private final Path file;
    private Map<String, String> written;

    public DayStateFile(Path file) { this.file = file; }

    public Path path() { return file; }

    /** Empty when there is no file. An unreadable one counts as none, with a warning; never throws. */
    public synchronized Map<String, String> load() {
        Map<String, String> m = new TreeMap<>();
        if (!Files.exists(file)) return m;
        try {
            for (String line : Files.readAllLines(file)) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                int eq = s.indexOf('=');
                if (eq < 1) throw new IOException("line '" + s + "' is not key=value");
                m.put(s.substring(0, eq).trim(), s.substring(eq + 1).trim());
            }
            return m;
        } catch (IOException e) {
            discard(e.getMessage());
            return new TreeMap<>();
        }
    }

    /** The content makes no sense: start fresh, but keep a copy for the owner. */
    public synchronized void discard(String why) {
        Path bad = file.resolveSibling(file.getFileName() + ".bad");
        System.err.println("[STATE] WARNING " + file + " cannot be used (" + why + "): starting fresh. The old file is kept as " + bad);
        try {
            Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EngineTelemetry.error("DayStateFile.discard", e);
        }
    }

    /** Does nothing when nothing changed. A failure is reported and tried again with the next change. */
    public synchronized void save(Map<String, String> state) {
        if (state.equals(written)) return;
        List<String> lines = new TreeMap<>(state).entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList();
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            written = Map.copyOf(state);
        } catch (IOException e) {
            EngineTelemetry.error("DayStateFile.save", e);
            System.err.println("[STATE] ERROR cannot write " + file + ": " + e.getMessage() + " — a restart would forget today's result");
        }
    }

    /** @throws IllegalArgumentException when the value is missing or not a finite number */
    public static double number(Map<String, String> m, String key) {
        String v = m.get(key);
        double d;
        try {
            d = v == null ? Double.NaN : Double.parseDouble(v);
        } catch (NumberFormatException e) {
            d = Double.NaN;
        }
        if (!Double.isFinite(d)) throw new IllegalArgumentException(key + "=" + v + " is not a number");
        return d;
    }

    /** @throws IllegalArgumentException when the value is neither true nor false */
    public static boolean flag(Map<String, String> m, String key) {
        String v = m.get(key);
        if (!"true".equals(v) && !"false".equals(v)) throw new IllegalArgumentException(key + "=" + v + " is not true or false");
        return v.equals("true");
    }
}
