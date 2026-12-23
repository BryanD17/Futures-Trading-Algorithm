package com.topstep.trading.execution;

import com.topstep.trading.event.EngineTelemetry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * V7: ids of the orders THIS engine placed, on disk so that a crash cannot orphan them. Entry limits are
 * cancelled unconditionally at the next start; exits (stops, targets) only once their position is gone.
 * One line per order: {@code ENTRY <id>} or {@code EXIT <id>}.
 */
public final class OrderStore {

    private final Path file;
    private final Set<String> entries = new TreeSet<>();
    private final Set<String> exits = new TreeSet<>();

    public OrderStore(Path file) {
        this.file = file;
        if (!Files.exists(file)) return;
        try {
            for (String line : Files.readAllLines(file)) {
                String[] p = line.trim().split(" ");
                if (p.length == 2 && p[0].equals("ENTRY")) entries.add(p[1]);
                else if (p.length == 2 && p[0].equals("EXIT")) exits.add(p[1]);
            }
        } catch (IOException e) {
            EngineTelemetry.error("OrderStore.read", e);
            System.err.println("[ORDERS] ERROR cannot read " + file + ": " + e.getMessage() + " — check resting orders by hand");
        }
    }

    synchronized Set<String> entries() { return new TreeSet<>(entries); }

    synchronized boolean isExit(String id) { return exits.contains(id); }

    synchronized void replaceEntries(Set<String> ids) {
        if (entries.equals(ids)) return;
        entries.clear();
        entries.addAll(ids);
        write();
    }

    synchronized void addExit(String id) {
        if (exits.add(id)) write();
    }

    synchronized void keepExits(Predicate<String> keep) {
        if (exits.removeIf(keep.negate())) write();
    }

    private void write() {
        List<String> lines = new ArrayList<>();
        entries.forEach(id -> lines.add("ENTRY " + id));
        exits.forEach(id -> lines.add("EXIT " + id));
        try {
            if (lines.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EngineTelemetry.error("OrderStore.write", e);
            System.err.println("[ORDERS] ERROR cannot write " + file + ": " + e.getMessage()
                    + " — a crash now would leave orders behind");
        }
    }
}
