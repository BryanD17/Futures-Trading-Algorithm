package com.topstep.trading.fleet;

import com.topstep.trading.event.EngineTelemetry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * V8 spec section 2.4: {@code ~/topstep-trading/account_changes.log}, one line per change
 * ({@code time | who | account | field | before -> after}), appended, never rewritten. The dashboard's change log
 * reads the last lines.
 */
public final class AccountChangeLog {

    public static final String FILE_NAME = "account_changes.log";
    /** Account name of a change that is not about one account (the access policy). */
    public static final String FLEET = "fleet";

    public record Change(Instant at, String who, String account, String field, String before, String after) {
        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("at", at.toString());
            m.put("who", who);
            m.put("account", account);
            m.put("field", field);
            // The dashboard contract (docs/v8/DASHBOARD.md deviation 3): before/after are flat field -> value maps.
            Map<String, Object> b = new java.util.LinkedHashMap<>();
            b.put(field, before);
            Map<String, Object> a = new java.util.LinkedHashMap<>();
            a.put(field, after);
            m.put("before", b);
            m.put("after", a);
            return m;
        }
    }

    private final Path file;
    /** The lines written or read in this process, newest last (so the API needs no disk read per call). */
    private final List<Change> recent = new ArrayList<>();
    private static final int KEEP = 500;

    public AccountChangeLog(Path file) {
        this.file = file;
        for (Change c : readAll()) remember(c);
    }

    public Path path() { return file; }

    public synchronized void append(Instant at, String who, String account, String field, String before, String after) {
        Change c = new Change(at, clean(who), clean(account), clean(field), clean(before), clean(after));
        remember(c);
        String line = c.at() + " | " + c.who() + " | " + c.account() + " | " + c.field() + " | " + c.before() + " -> " + c.after() + System.lineSeparator();
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            EngineTelemetry.error("AccountChangeLog.append", e);
        }
        System.out.println("[ACCOUNTS] " + c.who() + " changed " + c.account() + "." + c.field() + ": " + c.before() + " -> " + c.after());
    }

    /** Newest first, at most {@code limit}. */
    public synchronized List<Change> recent(int limit) {
        int n = Math.max(0, Math.min(limit, recent.size()));
        List<Change> out = new ArrayList<>(recent.subList(recent.size() - n, recent.size()));
        Collections.reverse(out);
        return out;
    }

    private void remember(Change c) {
        recent.add(c);
        if (recent.size() > KEEP) recent.remove(0);
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('|', '/').replace("->", "-").replace('\n', ' ').trim();
    }

    private List<Change> readAll() {
        if (!Files.exists(file)) return List.of();
        List<Change> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                Change c = parse(line);
                if (c != null) out.add(c);
            }
        } catch (IOException | RuntimeException e) {
            EngineTelemetry.error("AccountChangeLog.read", e);
        }
        return out;
    }

    static Change parse(String line) {
        String[] p = line.split(" \\| ", -1);
        if (p.length != 5) return null;
        int arrow = p[4].lastIndexOf(" -> ");
        if (arrow < 0) return null;
        try {
            return new Change(Instant.parse(p[0].trim()), p[1], p[2], p[3], p[4].substring(0, arrow), p[4].substring(arrow + 4));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
