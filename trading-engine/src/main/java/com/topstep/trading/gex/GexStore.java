package com.topstep.trading.gex;

import com.topstep.trading.event.EngineTelemetry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-memory gamma snapshots. {@link #at} only reads memory; {@link #refresh} does the disk
 * work and runs on a daemon thread, re-reading the file when its mtime or size changes.
 */
public final class GexStore {

    private static final long CHECK_SECONDS = 30;
    private static final Map<Path, GexStore> WATCHED = new ConcurrentHashMap<>();

    private final Path file;
    private volatile Map<String, NavigableMap<Instant, GexSnapshot>> byFuture = Map.of();
    private String seen = "";

    /** Not watched: the caller decides when to {@link #refresh}. */
    public GexStore(Path file) { this.file = file; }

    /** The one watched store of this file: loaded now, then checked every 30 s. */
    public static GexStore watched(Path file) {
        return WATCHED.computeIfAbsent(file.toAbsolutePath().normalize(), p -> {
            GexStore store = new GexStore(p);
            store.refresh();
            Watcher.THREAD.scheduleWithFixedDelay(store::refresh, CHECK_SECONDS, CHECK_SECONDS, TimeUnit.SECONDS);
            return store;
        });
    }

    /** Created on first use, so an engine without gamma data never starts the thread. */
    private static final class Watcher {
        static final ScheduledExecutorService THREAD = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "gex-file-watch");
            t.setDaemon(true);
            return t;
        });
    }

    /** Latest snapshot for the future stamped at or before {@code decisionTime}, or null. */
    public GexSnapshot at(String future, Instant decisionTime) {
        NavigableMap<Instant, GexSnapshot> m = byFuture.get(future);
        Map.Entry<Instant, GexSnapshot> e = m == null ? null : m.floorEntry(decisionTime);
        return e == null ? null : e.getValue();
    }

    /** Never throws. A missing or broken file empties the store (no data = no advice). */
    public synchronized void refresh() {
        try {
            String now = "missing";
            if (Files.isRegularFile(file)) {
                BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
                now = a.lastModifiedTime() + "/" + a.size();
            }
            if (now.equals(seen)) return;
            seen = now;
            byFuture = now.equals("missing") ? Map.of() : index(GexFile.load(file));
        } catch (IOException | RuntimeException e) {
            byFuture = Map.of();
            EngineTelemetry.error("GexStore.refresh", "gamma data ignored: " + e.getMessage());
        }
    }

    private static Map<String, NavigableMap<Instant, GexSnapshot>> index(List<GexSnapshot> all) {
        Map<String, NavigableMap<Instant, GexSnapshot>> m = new HashMap<>();
        for (GexSnapshot s : all) m.computeIfAbsent(s.future(), k -> new TreeMap<>()).put(s.asOf(), s);
        return m;
    }
}
