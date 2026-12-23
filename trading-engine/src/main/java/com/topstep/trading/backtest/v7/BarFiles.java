package com.topstep.trading.backtest.v7;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Reads 1-minute bars. Every accepted format stamps a bar with its OPEN time, which is what the
 * engine expects ({@code Candle.timestamp} = bar open):
 * <ul>
 *   <li>Databento {@code ohlcv-1m} CSV ({@code ts_event,rtype,publisher_id,instrument_id,open,high,low,
 *       close,volume[,symbol]}): ts_event = interval START, ns since epoch or ISO; prices 1e-9
 *       fixed point or decimal;</li>
 *   <li>repo tape JSON ({@code [{"t","o","h","l","c","v"}]});</li>
 *   <li>repo bars CSV ({@code ts_et,ts_utc,open,high,low,close,volume}).</li>
 * </ul>
 * A path may be one file or a directory (all .csv / .csv.gz / *_1m.json files in it, by name).
 */
final class BarFiles {

    private BarFiles() {}

    /** One row; {@code contract} is "" when the source does not say which contract it is. */
    record Raw(long ts, String contract, double open, double high, double low, double close, long volume) {}

    static List<Raw> load(Path path, String root) throws IOException {
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(path)) {
            try (Stream<Path> s = Files.list(path)) {
                s.filter(BarFiles::isBarFile).sorted().forEach(files::add);
            }
        } else {
            files.add(path);
        }
        if (files.isEmpty()) throw new IOException("no .csv, .csv.gz or _1m.json bar file in " + path);
        List<Raw> out = new ArrayList<>();
        for (Path f : files) {
            String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".zst")) {
                throw new IOException(f + " is zstd-compressed; run: zstd -d '" + f + "'  (or download with compression = none)");
            }
            // In a shared folder a file without a symbol column is told apart by its name only.
            boolean mine = files.size() == 1 || name.contains(root.toLowerCase(Locale.ROOT));
            if (!name.endsWith(".json")) readCsv(f, root, mine, out);
            else if (mine) readJson(f, out);
        }
        if (out.isEmpty()) throw new IOException("no " + root + " bars in " + path);
        return out;
    }

    private static boolean isBarFile(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        // Databento batch folders also hold metadata.json, manifest.json, condition.json, symbology.json/.csv
        return !n.startsWith("symbology") && (n.endsWith(".csv") || n.endsWith(".csv.gz") || n.endsWith("_1m.json"));
    }

    private static void readJson(Path f, List<Raw> out) throws IOException {
        JsonNode arr = new ObjectMapper().readTree(f.toFile());
        for (JsonNode b : arr) {
            out.add(new Raw(OffsetDateTime.parse(b.get("t").asText()).toEpochSecond(), "",
                    b.get("o").asDouble(), b.get("h").asDouble(), b.get("l").asDouble(), b.get("c").asDouble(),
                    b.get("v").asLong()));
        }
    }

    private static void readCsv(Path f, String root, boolean mine, List<Raw> out) throws IOException {
        // MNQ.v.0 / MNQ.c.0 (continuous) or MNQZ6 / MNQZ26 (dated). Spreads (MNQZ6-MNQH7) never match.
        Pattern continuous = Pattern.compile(Pattern.quote(root) + "(\\.[A-Za-z]+\\.\\d+)?");
        Pattern dated = Pattern.compile(Pattern.quote(root) + "[FGHJKMNQUVXZ]\\d{1,2}");
        Map<String, String> intern = new HashMap<>();
        try (InputStream raw = Files.newInputStream(f);
             InputStream in = f.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16)) {
            String head = r.readLine();
            if (head == null) throw new IOException(f + " is empty");
            Map<String, Integer> col = new HashMap<>();
            String[] names = head.replace("\uFEFF", "").split(",");
            for (int i = 0; i < names.length; i++) col.put(names[i].trim().toLowerCase(Locale.ROOT), i);
            int ts = col.containsKey("ts_event") ? col.get("ts_event") : need(col, "ts_utc", f);
            int o = need(col, "open", f), h = need(col, "high", f), l = need(col, "low", f);
            int c = need(col, "close", f), v = need(col, "volume", f);
            int sym = col.getOrDefault("symbol", -1), id = col.getOrDefault("instrument_id", -1);
            int rtype = col.getOrDefault("rtype", -1);
            if (sym < 0 && !mine) return;
            String line;
            int n = 1;
            while ((line = r.readLine()) != null) {
                n++;
                if (line.isBlank()) continue;
                String[] x = line.split(",", -1);
                try {
                    if (rtype >= 0 && !x[rtype].isBlank() && Integer.parseInt(x[rtype].trim()) != 33) {
                        throw new IllegalArgumentException("rtype " + x[rtype] + " is not 33 (ohlcv-1m)");
                    }
                    String s = sym >= 0 ? x[sym].trim() : "";
                    boolean isDated = dated.matcher(s).matches();
                    if (!s.isEmpty() && !isDated && !continuous.matcher(s).matches()) continue; // other product or spread
                    String contract = isDated ? s : id >= 0 ? x[id].trim() : "";
                    out.add(new Raw(time(x[ts].trim()), intern.computeIfAbsent(contract, k -> k),
                            price(x[o]), price(x[h]), price(x[l]), price(x[c]), Long.parseLong(x[v].trim())));
                } catch (RuntimeException e) {
                    throw new IOException(f + " line " + n + ": " + e.getMessage(), e);
                }
            }
        }
    }

    private static int need(Map<String, Integer> col, String name, Path f) throws IOException {
        Integer i = col.get(name);
        if (i == null) throw new IOException(f + ": column '" + name + "' missing; found " + col.keySet());
        return i;
    }

    /** Epoch seconds from ns-since-epoch digits or an ISO time with a zone. A time without a zone is refused. */
    static long time(String s) {
        if (!s.isEmpty() && s.chars().allMatch(Character::isDigit)) {
            if (s.length() != 19) throw new IllegalArgumentException("timestamp " + s + " is not nanoseconds");
            return Math.floorDiv(Long.parseLong(s), 1_000_000_000L);
        }
        String iso = s.replace(' ', 'T');
        return iso.endsWith("Z") ? Instant.parse(iso).getEpochSecond() : OffsetDateTime.parse(iso).toEpochSecond();
    }

    /** Decimal, or Databento fixed point (integer x 1e-9). */
    static double price(String s) {
        String t = s.trim();
        if (t.isEmpty()) return Double.NaN;
        if (t.indexOf('.') < 0) {
            long n = Long.parseLong(t);
            if (n == Long.MAX_VALUE) return Double.NaN; // Databento "undefined price"
            if (Math.abs(n) >= 100_000_000L) return n / 1e9;
        }
        return Double.parseDouble(t);
    }
}
