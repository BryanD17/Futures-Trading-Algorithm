package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.strategy.TradingSessionCalendar;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * V8 spec section 3: makes an opposing position between two accounts under one login impossible from the engine's
 * side. Fail closed: a stale ledger blocks every entry; exits are never asked.
 *
 * <h2>Entry check ({@link #check})</h2>
 * <ol>
 *   <li>fleet paused after a detected hedge (until {@link #acknowledge}) → BLOCK</li>
 *   <li>ledger not reconciled within {@code 2 x hedge.reconcileSeconds} → BLOCK ("ledger stale")</li>
 *   <li>outside the strategy's operating window (spec 3.4) → BLOCK</li>
 *   <li>another account holds a position in the root's group on the opposite side → BLOCK</li>
 *   <li>another account has a working entry in the group on the opposite side → BLOCK</li>
 *   <li>another account holds the same side → allowed, logged {@code SAME_SIDE}</li>
 * </ol>
 *
 * <h2>Detected hedge ({@link #reconcile})</h2>
 * Opposing positions in one group across accounts: {@code HEDGE_DETECTED}, the engine-managed position(s) involved are
 * flattened through the {@link Flattener} ({@code hedge.autoFlatten=true}), and every entry is blocked until an
 * operator acknowledges.
 */
public final class HedgeInterlock implements EntryGate {

    /** {@code hedge.*} settings. */
    public record Settings(List<Set<String>> groups, int reconcileSeconds, boolean autoFlatten) {

        public static Settings fromConfig(EngineConfig config) {
            return new Settings(parseGroups(config.getString("hedge.groups", "MNQ,NQ;MES,ES")),
                    Math.max(1, config.getInt("hedge.reconcileSeconds", 30)),
                    config.getBoolean("hedge.autoFlatten", true));
        }

        /** {@code "MNQ,NQ;MES,ES"} → two groups. A root that is in no group is its own group. */
        public static List<Set<String>> parseGroups(String text) {
            List<Set<String>> out = new ArrayList<>();
            for (String g : (text == null ? "" : text).split(";")) {
                Set<String> set = new TreeSet<>();
                for (String r : g.split(",")) {
                    String root = FleetLedger.normalizeRoot(r);
                    if (!root.isEmpty()) set.add(root);
                }
                if (!set.isEmpty()) out.add(Collections.unmodifiableSet(set));
            }
            return Collections.unmodifiableList(out);
        }

        /** The roots correlated with {@code root} (itself included). */
        public Set<String> groupOf(String root) {
            String r = FleetLedger.normalizeRoot(root);
            for (Set<String> g : groups) if (g.contains(r)) return g;
            return Set.of(r);
        }

        public long staleAfterSeconds() { return 2L * reconcileSeconds; }

        public String describeGroups() {
            StringBuilder sb = new StringBuilder();
            for (Set<String> g : groups) sb.append(sb.length() == 0 ? "" : ";").append(String.join(",", g));
            return sb.toString();
        }
    }

    /** Who the accounts are: the interlock talks in keys ({@code A}) and the ledger in ids. */
    public interface AccountLookup {
        /** The TopstepX id of a key, or null when unknown. */
        String idOf(String key);
        /** The key of an id, or null for an account the engine does not run. */
        String keyOf(String id);
        /** What the key runs, or null when unknown. */
        StrategyKind strategyOf(String key);

        static AccountLookup of(AccountRegistry registry) {
            return new AccountLookup() {
                @Override public String idOf(String key) { return registry.has(key) ? registry.get(key).id() : null; }
                @Override public String keyOf(String id) { return registry.byId(id).map(AccountConfig::key).orElse(null); }
                @Override public StrategyKind strategyOf(String key) { return registry.has(key) ? registry.get(key).strategy() : null; }
            };
        }

        /** Fixed key → id map; every key runs {@code strategy} (tests). */
        static AccountLookup of(Map<String, String> keyToId, StrategyKind strategy) {
            Map<String, String> idToKey = new LinkedHashMap<>();
            keyToId.forEach((k, v) -> idToKey.put(v, k));
            return new AccountLookup() {
                @Override public String idOf(String key) { return keyToId.get(key); }
                @Override public String keyOf(String id) { return idToKey.get(id); }
                @Override public StrategyKind strategyOf(String key) { return keyToId.containsKey(key) ? strategy : null; }
            };
        }
    }

    /** Closes the engine-managed position of an account (spec 3.3). The runner implements it; it never blocks. */
    public interface Flattener {
        void flatten(String accountId, String reason);

        Flattener NONE = (accountId, reason) -> { };
    }

    /** The answer to one entry check. */
    public record Decision(boolean allowed, HedgeEvent.Kind kind, String reason, String otherAccount) {
        public static final Decision ALLOW = new Decision(true, null, null, null);

        static Decision block(HedgeEvent.Kind kind, String reason, String other) { return new Decision(false, kind, reason, other); }
    }

    /** {@code GET /api/hedge/status}. */
    public record Status(long ledgerAgeSeconds, boolean stale, boolean detected, boolean pausedForHedge,
                         List<PositionRow> positions, int blocksToday, HedgeEvent lastEvent, Settings settings) {
        public record PositionRow(String accountId, String account, boolean managed, String root, Side side, int qty) {
            public Map<String, Object> toApiMap() {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("accountId", accountId);
                m.put("account", account);
                m.put("managed", managed);
                m.put("root", root);
                m.put("side", side.name());
                m.put("qty", qty);
                return m;
            }
        }

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ledgerAgeSeconds", ledgerAgeSeconds == Long.MAX_VALUE ? null : ledgerAgeSeconds);
            m.put("stale", stale);
            m.put("detected", detected);
            m.put("pausedForHedge", pausedForHedge);
            List<Map<String, Object>> ps = new ArrayList<>();
            for (PositionRow p : positions) ps.add(p.toApiMap());
            m.put("positions", ps);
            m.put("blocksToday", blocksToday);
            m.put("lastEvent", lastEvent == null ? null : lastEvent.toApiMap());
            Map<String, Object> s = new LinkedHashMap<>();
            List<List<String>> groups = new ArrayList<>();   // the dashboard contract: [["MNQ","NQ"],["ES","MES"]]
            for (Set<String> g : settings.groups()) groups.add(new ArrayList<>(g));
            s.put("groups", groups);
            s.put("groupsText", settings.describeGroups());
            s.put("reconcileSeconds", settings.reconcileSeconds());
            s.put("autoFlatten", settings.autoFlatten());
            m.put("settings", s);
            return m;
        }
    }

    public static final int EVENT_CAPACITY = 500;

    private final Settings settings;
    private final FleetLedger ledger;
    private final AccountLookup accounts;
    private final Clock clock;
    private volatile Flattener flattener = Flattener.NONE;
    private volatile EventBus bus;
    private final Map<StrategyKind, OperatingWindows> windows = new EnumMap<>(StrategyKind.class);

    private final Deque<HedgeEvent> events = new ArrayDeque<>();
    private volatile boolean detected;
    private volatile boolean paused;
    /** "A:MNQ:LONG|B:MNQ:SHORT" of the hedges already reported, so one reconcile after another does not repeat them. */
    private final Set<String> reported = new LinkedHashSet<>();

    public HedgeInterlock(Settings settings, FleetLedger ledger, AccountLookup accounts) {
        this(settings, ledger, accounts, Clock.systemUTC());
    }

    public HedgeInterlock(Settings settings, FleetLedger ledger, AccountLookup accounts, Clock clock) {
        this.settings = Objects.requireNonNull(settings);
        this.ledger = Objects.requireNonNull(ledger);
        this.accounts = Objects.requireNonNull(accounts);
        this.clock = Objects.requireNonNull(clock);
    }

    public Settings settings() { return settings; }
    public FleetLedger ledger() { return ledger; }

    /** The runner installs how a managed position is closed. */
    public void setFlattener(Flattener f) { this.flattener = f == null ? Flattener.NONE : f; }

    /** Telemetry goes on this bus too (when it runs); the ring always records it. */
    public void setEventBus(EventBus bus) { this.bus = bus; }

    /** Spec 3.4: when {@code kind} may enter. Unset = any time. */
    public synchronized void setWindow(StrategyKind kind, OperatingWindows w) {
        if (w == null || w.isAny()) windows.remove(kind); else windows.put(kind, w);
    }

    public synchronized OperatingWindows windowOf(StrategyKind kind) { return windows.getOrDefault(kind, OperatingWindows.ANY); }

    // ── the entry check (spec 3.2) ──────────────────────────────────────

    @Override
    public boolean allow(String accountKey, String root, Side side) {
        return check(accountKey, root, side).allowed();
    }

    public Decision check(String accountKey, String root, Side side) {
        return check(accountKey, root, side, clock.instant());
    }

    /** The full answer, with the reason the strategy logs and the dashboard shows. */
    public synchronized Decision check(String accountKey, String root, Side side, Instant now) {
        String r = FleetLedger.normalizeRoot(root);
        String myId = accounts.idOf(accountKey);
        if (paused) {
            return blocked(now, accountKey, null, r, side, HedgeEvent.Kind.HEDGE_BLOCK,
                    "fleet entries paused: a hedge was detected and nobody acknowledged it yet");
        }
        long age = ledger.ageSeconds(now);
        if (age > settings.staleAfterSeconds()) {
            String ageText = age == Long.MAX_VALUE ? "never reconciled" : "last reconcile " + age + " s ago, limit " + settings.staleAfterSeconds() + " s";
            return blocked(now, accountKey, null, r, side, HedgeEvent.Kind.STALE, "ledger stale (" + ageText + ")");
        }
        StrategyKind kind = accounts.strategyOf(accountKey);
        OperatingWindows w = kind == null ? OperatingWindows.ANY : windows.getOrDefault(kind, OperatingWindows.ANY);
        if (!w.contains(now)) {
            return blocked(now, accountKey, null, r, side, HedgeEvent.Kind.HEDGE_BLOCK,
                    "outside the " + kind + " operating window " + w);
        }
        Set<String> group = settings.groupOf(r);
        for (Map.Entry<String, FleetLedger.LedgerPosition> e : ledger.positionsExcept(myId)) {
            FleetLedger.LedgerPosition p = e.getValue();
            if (!group.contains(p.root())) continue;
            if (p.side() != side) {
                String other = label(e.getKey());
                return blocked(now, accountKey, other, r, side, HedgeEvent.Kind.HEDGE_BLOCK,
                        "would hedge against " + other + " (" + p.side() + " " + p.qty() + " " + p.root() + ")");
            }
        }
        for (Map.Entry<String, FleetLedger.LedgerOrder> e : ledger.workingEntriesExcept(myId)) {
            FleetLedger.LedgerOrder o = e.getValue();
            if (!group.contains(o.root())) continue;
            if (o.side() != side) {
                String other = label(e.getKey());
                return blocked(now, accountKey, other, r, side, HedgeEvent.Kind.HEDGE_BLOCK,
                        "opposing entry working on " + other + " (" + o.side() + " " + o.qty() + " " + o.root() + ")");
            }
        }
        for (Map.Entry<String, FleetLedger.LedgerPosition> e : ledger.positionsExcept(myId)) {
            FleetLedger.LedgerPosition p = e.getValue();
            if (group.contains(p.root()) && p.side() == side) {
                String other = label(e.getKey());
                record(now, HedgeEvent.Kind.SAME_SIDE, accountKey, other, r, side.name(),
                        accountKey + " enters " + side + " " + r + " while " + other + " holds " + p.side() + " " + p.qty() + " " + p.root() + " (not a hedge)");
                return new Decision(true, HedgeEvent.Kind.SAME_SIDE, "same side as " + other, other);
            }
        }
        return Decision.ALLOW;
    }

    private Decision blocked(Instant now, String key, String other, String root, Side side, HedgeEvent.Kind kind, String why) {
        record(now, kind, key, other, root, side.name(), key + " " + side + " " + root + " BLOCKED: " + why);
        return Decision.block(kind, why, other);
    }

    /** Key when the engine runs the account, else the id. */
    private String label(String accountId) {
        String k = accounts.keyOf(accountId);
        return k != null ? k : ledger.displayName(accountId);
    }

    // ── reconcile (spec 3.1, 3.3) ───────────────────────────────────────

    /** The connector layer calls this every {@code hedge.reconcileSeconds} with every account under the login. */
    public void reconcile(List<FleetLedger.AccountSnapshot> snapshots) {
        reconcile(snapshots, clock.instant());
    }

    public synchronized void reconcile(List<FleetLedger.AccountSnapshot> snapshots, Instant now) {
        ledger.reconcile(snapshots, now);
        List<Map.Entry<String, FleetLedger.LedgerPosition>> all = ledger.positionsExcept(null);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < all.size(); i++) {
            for (int j = i + 1; j < all.size(); j++) {
                Map.Entry<String, FleetLedger.LedgerPosition> a = all.get(i), b = all.get(j);
                if (a.getKey().equalsIgnoreCase(b.getKey())) continue;
                FleetLedger.LedgerPosition pa = a.getValue(), pb = b.getValue();
                if (pa.side() == pb.side() || !settings.groupOf(pa.root()).contains(pb.root())) continue;
                String sig = a.getKey() + ":" + pa.root() + ":" + pa.side() + "|" + b.getKey() + ":" + pb.root() + ":" + pb.side();
                seen.add(sig);
                if (reported.contains(sig)) continue;
                reported.add(sig);
                onHedge(now, a.getKey(), pa, b.getKey(), pb);
            }
        }
        reported.retainAll(seen);
    }

    private void onHedge(Instant now, String idA, FleetLedger.LedgerPosition pa, String idB, FleetLedger.LedgerPosition pb) {
        String la = label(idA), lb = label(idB);
        detected = true;
        paused = true;
        String text = String.format(Locale.ROOT, "HEDGE: %s holds %s %d %s and %s holds %s %d %s. Entries paused on every account until acknowledged.",
                la, pa.side(), pa.qty(), pa.root(), lb, pb.side(), pb.qty(), pb.root());
        record(now, HedgeEvent.Kind.HEDGE_DETECTED, la, lb, pa.root(), pa.side().name(), text);
        EngineTelemetry.error("HedgeInterlock", text);
        if (!settings.autoFlatten()) return;
        for (String id : List.of(idA, idB)) {
            if (!ledger.isManaged(id)) continue;
            String l = label(id);
            FleetLedger.LedgerPosition p = id.equals(idA) ? pa : pb;
            String why = "hedge against " + (id.equals(idA) ? lb : la) + " in " + p.root();
            record(now, HedgeEvent.Kind.AUTO_FLATTEN, l, id.equals(idA) ? lb : la, p.root(), p.side().name(),
                    "flattening " + l + " " + p.side() + " " + p.qty() + " " + p.root() + ": " + why);
            try {
                flattener.flatten(id, why);
            } catch (RuntimeException e) {
                EngineTelemetry.error("HedgeInterlock.autoFlatten", e);
            }
        }
    }

    /** The operator saw the banner. Entries resume; a hedge that is still there is reported again at the next reconcile. */
    public synchronized void acknowledge(String who) {
        boolean was = paused || detected;
        String w = who == null || who.isBlank() ? "operator" : who;
        paused = false;
        detected = false;
        reported.clear();
        record(clock.instant(), HedgeEvent.Kind.ACK, w, null, "", "",
                was ? "hedge acknowledged by " + w + ": entries resume" : "acknowledge by " + w + " (nothing was paused)");
    }

    public boolean isPaused() { return paused; }
    public boolean isDetected() { return detected; }

    // ── events and status ───────────────────────────────────────────────

    private void record(Instant at, HedgeEvent.Kind kind, String account, String other, String root, String side, String text) {
        HedgeEvent e = new HedgeEvent(at, kind, account, other, root, side, text);
        synchronized (events) {
            if (events.size() == EVENT_CAPACITY) events.removeFirst();
            events.addLast(e);
        }
        EngineTelemetry.publish(bus, new GateDecisionEvent(root, at, EngineTelemetry.sessionOf(at), "FLEET", kind.name(), text, 0, 0));
        System.out.println("[HEDGE] " + kind + " " + text);
    }

    /** Newest first, at most {@code limit}. */
    public List<HedgeEvent> events(int limit) {
        List<HedgeEvent> out;
        synchronized (events) {
            out = new ArrayList<>(events);
        }
        Collections.reverse(out);
        return out.size() > limit ? new ArrayList<>(out.subList(0, Math.max(0, limit))) : out;
    }

    public Status status() { return status(clock.instant()); }

    public synchronized Status status(Instant now) {
        long age = ledger.ageSeconds(now);
        List<Status.PositionRow> rows = new ArrayList<>();
        for (FleetLedger.AccountSnapshot s : ledger.snapshots()) {
            for (FleetLedger.LedgerPosition p : s.positions()) {
                rows.add(new Status.PositionRow(s.accountId(), label(s.accountId()), ledger.isManaged(s.accountId()), p.root(), p.side(), p.qty()));
            }
        }
        LocalDate today = TradingSessionCalendar.sessionDate(now);
        int blocks = 0;
        HedgeEvent last = null;
        synchronized (events) {
            for (HedgeEvent e : events) {
                if ((e.kind() == HedgeEvent.Kind.HEDGE_BLOCK || e.kind() == HedgeEvent.Kind.STALE)
                        && TradingSessionCalendar.sessionDate(e.at()).equals(today)) blocks++;
            }
            last = events.peekLast();
        }
        return new Status(age, age > settings.staleAfterSeconds(), detected, paused, rows, blocks, last, settings);
    }

    /** Forget events and the paused state; the ledger is not touched (tests). */
    public synchronized void resetForTests() {
        synchronized (events) {
            events.clear();
        }
        detected = false;
        paused = false;
        reported.clear();
    }

    /** One line for the boot summary. */
    public String describe() {
        return "hedge interlock: groups " + settings.describeGroups() + ", reconcile every " + settings.reconcileSeconds()
                + " s (stale after " + settings.staleAfterSeconds() + " s), autoFlatten=" + settings.autoFlatten()
                + ", windows MM " + windowOf(StrategyKind.MM) + " / TSS " + windowOf(StrategyKind.TSS);
    }

    /** Builds the default operating windows (spec 3.4) from the configuration. */
    public static Map<StrategyKind, OperatingWindows> defaultWindows(EngineConfig config, boolean anyAccountRunsMm) {
        Map<StrategyKind, OperatingWindows> out = new EnumMap<>(StrategyKind.class);
        out.put(StrategyKind.MM, OperatingWindows.parse("hedge.window.MM", config.getString("hedge.window.MM", "10:00-15:30")));
        String tss = config.getRaw("hedge.window.TSS");
        if (tss != null) {
            out.put(StrategyKind.TSS, OperatingWindows.parse("hedge.window.TSS", tss));
            return out;
        }
        int legs = Math.max(1, config.getInt("tss.legsPerWindow", 3));
        List<OperatingWindows.Window> ws = new ArrayList<>();
        for (String name : config.getString("tss.windows", "ASIA_OPEN,LONDON_OPEN").split(",")) {
            java.time.LocalTime start = tssWindowStart(name.trim().toUpperCase(Locale.ROOT));
            if (start == null) continue;
            if ("LONDON_CLOSE".equals(name.trim().toUpperCase(Locale.ROOT)) && anyAccountRunsMm) continue;   // overlaps MM's hours
            ws.add(new OperatingWindows.Window(start, start.plusMinutes(15L * legs)));
        }
        out.put(StrategyKind.TSS, OperatingWindows.of(ws));
        return out;
    }

    /** Spec section 4: the New York start of a TSS window, or null for an unknown name. */
    static java.time.LocalTime tssWindowStart(String name) {
        switch (name) {
            case "ASIA_OPEN": return java.time.LocalTime.of(20, 0);
            case "LONDON_OPEN": return java.time.LocalTime.of(3, 0);
            case "LONDON_CLOSE": return java.time.LocalTime.of(10, 45);
            case "NY_AM": return java.time.LocalTime.of(9, 30);
            case "NY_PM_CLOSE": return java.time.LocalTime.of(15, 30);
            default: return null;
        }
    }
}
