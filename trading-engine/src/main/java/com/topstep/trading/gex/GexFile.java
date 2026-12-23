package com.topstep.trading.gex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * Reads what {@code tools/gex_fetch.py} writes. {@code *.csv} is the history format (one row per
 * day and underlying), anything else the daily JSON. Strict: one bad entry rejects the file.
 * Formats: docs/v7/GEX_AND_TREND.md.
 */
public final class GexFile {

    private static final ObjectMapper JSON = new ObjectMapper();

    private GexFile() {}

    public static List<GexSnapshot> load(Path file) throws IOException {
        try {
            return file.toString().endsWith(".csv") ? csv(Files.readAllLines(file)) : json(file);
        } catch (RuntimeException e) {
            throw new IOException(file.getFileName() + ": " + e.getMessage(), e);
        }
    }

    private static List<GexSnapshot> json(Path file) throws IOException {
        JsonNode list = JSON.readTree(file.toFile()).path("snapshots");
        if (!list.isArray()) throw new IllegalArgumentException("no \"snapshots\" array");
        List<GexSnapshot> out = new ArrayList<>();
        for (JsonNode n : list) {
            out.add(snapshot(k -> n.path(k).isValueNode() && !n.path(k).isNull() ? n.path(k).asText() : ""));
        }
        return out;
    }

    private static List<GexSnapshot> csv(List<String> lines) {
        List<GexSnapshot> out = new ArrayList<>();
        List<String> header = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            List<String> cells = Arrays.stream(line.split(",", -1)).map(String::strip).toList();
            if (header == null) {
                header = cells;
                continue;
            }
            List<String> h = header;
            try {
                out.add(snapshot(k -> h.indexOf(k) >= 0 && h.indexOf(k) < cells.size() ? cells.get(h.indexOf(k)) : ""));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("line " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        return out;
    }

    private static GexSnapshot snapshot(Function<String, String> field) {
        return new GexSnapshot(Instant.parse(field.apply("asOf")), field.apply("underlying"),
                number(field, "spot"), number(field, "futuresPrice"), number(field, "netGex"),
                number(field, "callWall"), number(field, "putWall"), number(field, "flip"));
    }

    private static double number(Function<String, String> field, String key) {
        String v = field.apply(key);
        return v.isEmpty() ? Double.NaN : Double.parseDouble(v);
    }
}
