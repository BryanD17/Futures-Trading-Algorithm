package com.topstep.trading.fleet;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * V8 spec section 3.1: what every account under the login holds, in one thread-safe object. Per account id: the open
 * positions (root, side, qty, average price, since), the working entry orders, the last reconcile time and where the
 * row came from ({@code fill} = the engine's own events, {@code api} = {@code Position/searchOpen} +
 * {@code Order/searchOpen}).
 *
 * <p>Updated synchronously from every fill and order event the engine produces, and replaced wholesale by
 * {@link #reconcile} every {@code hedge.reconcileSeconds} for <b>every</b> account under the login, including accounts
 * the engine does not trade. Keys are account ids as the API knows them (numeric id or name), never account keys.
 */
public final class FleetLedger {

    public enum Source { FILL, API }

    /** One open position as the ledger knows it. */
    public record LedgerPosition(String root, Side side, int qty, double avgPrice, Instant since) {
        public LedgerPosition {
            root = normalizeRoot(root);
            if (qty <= 0) throw new IllegalArgumentException("qty must be > 0");
        }
    }

    /** One working entry order (stops and targets of an open position are not entries and are not kept). */
    public record LedgerOrder(String orderId, String root, Side side, int qty, Instant since) {
        public LedgerOrder {
            root = normalizeRoot(root);
        }
    }

    /** Everything about one account at one moment; what {@link #reconcile} takes and {@link #snapshot} returns. */
    public record AccountSnapshot(String accountId, String displayName, boolean managed, List<LedgerPosition> positions,
                                  List<LedgerOrder> workingEntries, Instant at, Source source) {
        public AccountSnapshot {
            Objects.requireNonNull(accountId, "accountId");
            displayName = displayName == null ? accountId : displayName;
            positions = List.copyOf(positions == null ? List.of() : positions);
            workingEntries = List.copyOf(workingEntries == null ? List.of() : workingEntries);
        }

        public boolean isFlat() { return positions.isEmpty() && workingEntries.isEmpty(); }

        public LedgerPosition position(String root) {
            String r = normalizeRoot(root);
            for (LedgerPosition p : positions) if (p.root().equals(r)) return p;
            return null;
        }
    }

    private final Map<String, AccountSnapshot> rows = new LinkedHashMap<>();
    /** Account ids the engine trades (set by the registry wiring); others are "visible under the login". */
    private final Set<String> managed = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, String> names = new LinkedHashMap<>();
    private Instant lastReconcile;

    /** Product root of a symbol or contract id: {@code MNQ}, {@code MNQZ6}, {@code CON.F.US.MNQ.Z26} all give {@code MNQ}. */
    public static String normalizeRoot(String symbolOrRoot) {
        if (symbolOrRoot == null) return "";
        String s = symbolOrRoot.trim().toUpperCase(Locale.ROOT);
        if (s.startsWith("CON.")) {
            String[] parts = s.split("\\.");
            if (parts.length >= 4) s = parts[3];
        }
        switch (s) {
            case "EP": return "ES";
            case "ENQ": return "NQ";
            default: break;
        }
        // strip a month/year suffix: MNQZ6, MNQZ26, MNQ.Z26, ESH7
        int i = 0;
        while (i < s.length() && Character.isLetter(s.charAt(i))) i++;
        String letters = s.substring(0, i);
        String rest = s.substring(i);
        if (rest.isEmpty()) return letters;
        if (rest.matches("\\d{1,2}") && letters.length() > 1) return letters.substring(0, letters.length() - 1);
        if (rest.startsWith(".") && !letters.isEmpty()) return letters;
        return s;   // M2K, 6E: a root with a digit inside stays as it is
    }

    // ── managed accounts ────────────────────────────────────────────────

    /** The engine trades these ids; a hedge on one of them is auto-flattened (spec 3.3). */
    public synchronized void setManaged(Map<String, String> idToDisplayName) {
        managed.clear();
        names.clear();
        if (idToDisplayName == null) return;
        managed.addAll(idToDisplayName.keySet());
        names.putAll(idToDisplayName);
    }

    public synchronized boolean isManaged(String accountId) { return accountId != null && managed.contains(accountId); }

    public synchronized String displayName(String accountId) {
        String n = names.get(accountId);
        if (n != null) return n;
        AccountSnapshot s = rows.get(accountId);
        return s != null ? s.displayName() : accountId;
    }

    // ── synchronous updates from the engine's own events (source FILL) ──

    /** A fill opened or changed a position; {@code qty <= 0} clears it. */
    public synchronized void position(String accountId, String root, Side side, int qty, double avgPrice, Instant now) {
        AccountSnapshot s = row(accountId, now);
        List<LedgerPosition> ps = new ArrayList<>(s.positions());
        String r = normalizeRoot(root);
        LedgerPosition existing = s.position(r);
        ps.removeIf(p -> p.root().equals(r));
        if (qty > 0) {
            Instant since = existing != null && existing.side() == side ? existing.since() : now;
            ps.add(new LedgerPosition(r, side, qty, avgPrice, since));
        }
        rows.put(accountId, new AccountSnapshot(accountId, s.displayName(), s.managed(), ps, s.workingEntries(), now, Source.FILL));
    }

    /** The position in {@code root} is gone. */
    public synchronized void flat(String accountId, String root, Instant now) {
        position(accountId, root, Side.LONG, 0, 0, now);
    }

    /** An entry order is working. */
    public synchronized void workingEntry(String accountId, String orderId, String root, Side side, int qty, Instant now) {
        AccountSnapshot s = row(accountId, now);
        List<LedgerOrder> os = new ArrayList<>(s.workingEntries());
        os.removeIf(o -> o.orderId().equals(orderId));
        os.add(new LedgerOrder(orderId, root, side, qty, now));
        rows.put(accountId, new AccountSnapshot(accountId, s.displayName(), s.managed(), s.positions(), os, now, Source.FILL));
    }

    /** An entry order filled, was cancelled or rejected. */
    public synchronized void entryDone(String accountId, String orderId, Instant now) {
        AccountSnapshot s = rows.get(accountId);
        if (s == null) return;
        List<LedgerOrder> os = new ArrayList<>(s.workingEntries());
        if (!os.removeIf(o -> o.orderId().equals(orderId))) return;
        rows.put(accountId, new AccountSnapshot(accountId, s.displayName(), s.managed(), s.positions(), os, now, Source.FILL));
    }

    private AccountSnapshot row(String accountId, Instant now) {
        AccountSnapshot s = rows.get(accountId);
        if (s != null) return s;
        return new AccountSnapshot(accountId, displayName(accountId), isManaged(accountId), List.of(), List.of(), now, Source.FILL);
    }

    // ── reconcile from the API (source API) ─────────────────────────────

    /**
     * Replaces every row with what the API reported, for every account under the login, and stamps the reconcile
     * time. Accounts that were in the ledger and are not in {@code snapshots} are dropped (they are gone from the
     * login). A snapshot's {@code managed} flag is ignored: the registry decides that.
     */
    public synchronized void reconcile(List<AccountSnapshot> snapshots, Instant now) {
        Map<String, AccountSnapshot> next = new LinkedHashMap<>();
        for (AccountSnapshot s : snapshots) {
            next.put(s.accountId(), new AccountSnapshot(s.accountId(), s.displayName(), isManaged(s.accountId()),
                    s.positions(), s.workingEntries(), now, Source.API));
        }
        rows.clear();
        rows.putAll(next);
        lastReconcile = now;
    }

    /** Only this account's row from the API (the single-account engine's own broker view). Does not stamp the fleet reconcile. */
    public synchronized void reconcileOne(AccountSnapshot s, Instant now) {
        rows.put(s.accountId(), new AccountSnapshot(s.accountId(), s.displayName(), isManaged(s.accountId()),
                s.positions(), s.workingEntries(), now, Source.API));
    }

    public synchronized Instant lastReconcile() { return lastReconcile; }

    /** Seconds since the last fleet-wide reconcile; {@code Long.MAX_VALUE} before the first. */
    public synchronized long ageSeconds(Instant now) {
        return lastReconcile == null ? Long.MAX_VALUE : Math.max(0, now.getEpochSecond() - lastReconcile.getEpochSecond());
    }

    // ── read ────────────────────────────────────────────────────────────

    public synchronized AccountSnapshot snapshot(String accountId) { return rows.get(accountId); }

    /** Every row, in insertion order. */
    public synchronized List<AccountSnapshot> snapshots() { return new ArrayList<>(rows.values()); }

    /** Positions of every account except {@code exceptAccountId} (null = all), with their account ids. */
    public synchronized List<Map.Entry<String, LedgerPosition>> positionsExcept(String exceptAccountId) {
        List<Map.Entry<String, LedgerPosition>> out = new ArrayList<>();
        for (AccountSnapshot s : rows.values()) {
            if (exceptAccountId != null && s.accountId().equalsIgnoreCase(exceptAccountId)) continue;
            for (LedgerPosition p : s.positions()) out.add(Map.entry(s.accountId(), p));
        }
        return Collections.unmodifiableList(out);
    }

    public synchronized List<Map.Entry<String, LedgerOrder>> workingEntriesExcept(String exceptAccountId) {
        List<Map.Entry<String, LedgerOrder>> out = new ArrayList<>();
        for (AccountSnapshot s : rows.values()) {
            if (exceptAccountId != null && s.accountId().equalsIgnoreCase(exceptAccountId)) continue;
            for (LedgerOrder o : s.workingEntries()) out.add(Map.entry(s.accountId(), o));
        }
        return Collections.unmodifiableList(out);
    }

    /** Why this account is not flat (positions or working entries), null when it is. */
    public synchronized String notFlatReason(String accountId) {
        AccountSnapshot s = rows.get(accountId);
        if (s == null || s.isFlat()) return null;
        StringBuilder sb = new StringBuilder();
        for (LedgerPosition p : s.positions()) sb.append(p.side()).append(' ').append(p.qty()).append(' ').append(p.root()).append(" open; ");
        for (LedgerOrder o : s.workingEntries()) sb.append("entry ").append(o.side()).append(' ').append(o.qty()).append(' ').append(o.root()).append(" working; ");
        return sb.substring(0, sb.length() - 2);
    }

    /** Everything (tests). */
    public synchronized void clear() {
        rows.clear();
        lastReconcile = null;
    }
}
