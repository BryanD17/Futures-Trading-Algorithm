package com.topstep.trading.follower;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.follower.MirrorStore.Lot;
import com.topstep.trading.strategy.InstrumentCharacteristics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One follower account. The leader's threads only set flags and offer to a bounded queue; one worker thread
 * does everything else.
 *
 * <ul>
 *   <li>An exit is a counter ({@link Sym#exits}), not a queue entry: it cannot be dropped, overtakes waiting
 *       fills, and makes every fill reported before it void.</li>
 *   <li>An entry is sent once. If its outcome is unclear, the account is flattened and watched until the order
 *       can no longer appear.</li>
 *   <li>An exit is finished only when the relay shows no position and none of our bracket orders; until then
 *       it is repeated and nothing new is opened.</li>
 *   <li>Positions the follower did not open are never touched; they only block copying.</li>
 * </ul>
 */
final class AccountMirror {

    private static final Logger log = LoggerFactory.getLogger(AccountMirror.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final int LEVEL_TRIES = 5;

    /**
     * @param http    limit for one request
     * @param poll    pause between two looks at the same thing
     * @param confirm how long an accepted entry may take to show up with its stop
     * @param watch   how long an unclear entry can still appear (the relay gives Tradovate 30 s)
     * @param health  how often an open position and its stop are checked
     */
    record Timing(Duration http, Duration poll, Duration confirm, Duration watch, Duration health) {
        static final Timing LIVE = new Timing(Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofSeconds(12),
                Duration.ofSeconds(45), Duration.ofSeconds(30));
    }

    private record Fill(Sym sym, long exits, boolean isLong, int qty, int leaderNet, double price, double stop,
                        double target, Instant at) {}

    private record Levels(long exits, double stop, double target) {}

    private record Price(double value, Instant at) {}

    private static final class Sym {
        final String symbol;
        final double tick;
        // written by the leader's threads
        final AtomicLong exits = new AtomicLong();
        volatile String exitReason = "";
        volatile Levels levels;
        volatile Price last;
        /** No more copies while {@link #exits} has this value (the follower is done with this trade). */
        volatile long blocked = -1;
        // worker only
        long exitsDone;
        String forced;              // the follower's own reason to leave
        volatile int side;          // +1 / -1 = we own (or may own) a position; 0 = we own nothing (read by the other accounts)
        final List<Lot> lots = new ArrayList<>();
        String instrument;
        Integer seen;               // last position read; null = unknown
        int attempts;
        long nextTry;
        long unclearUntil;          // an entry may still appear until then
        int badChecks;
        long nextCheck;
        int levelTries;
        long nextLevelTry;

        Sym(String symbol) {
            this.symbol = symbol;
            this.tick = InstrumentCharacteristics.getProfile(symbol).getTickSize();
            this.instrument = symbol + "1!";
        }

        boolean exiting() { return exitsDone < exits.get() || forced != null; }
    }

    private final String label;
    private final FollowerConfig cfg;
    private final CrossTradeRelay relay;
    private final MirrorStore store;
    private final Clock clock;
    private final Timing timing;
    private final Map<String, Sym> syms = new ConcurrentHashMap<>();
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(64);
    private static final Object WAKE = new Object();
    private final Thread worker;
    private volatile boolean stopped;
    private volatile long stopBy;
    private volatile String killed;
    private volatile Map<String, Integer> leaderAtStart;
    private volatile List<AccountMirror> peers = List.of();
    // worker only
    private boolean synced;
    private boolean memoryLost;

    AccountMirror(String label, FollowerConfig cfg, CrossTradeRelay relay, MirrorStore store, Clock clock, Timing timing) {
        this.label = label;
        this.cfg = cfg;
        this.relay = relay;
        this.store = store;
        this.clock = clock;
        this.timing = timing;
        this.worker = new Thread(this::run, "lucid-follower " + label);
        this.worker.setDaemon(true);
    }

    void start() { worker.start(); }

    /** All follower accounts: none may be long while another is short (H4; Lucid calls that hedging). */
    void peers(List<AccountMirror> all) { peers = List.copyOf(all); }

    private boolean holds(int side) { return syms.values().stream().anyMatch(s -> s.side == side); }

    /** No new copies from now on; an exit that is already under way may still finish until the deadline. */
    void stop(long deadlineNanos) {
        stopBy = deadlineNanos;
        stopped = true;
        queue.offer(WAKE);
    }

    void awaitStop() throws InterruptedException {
        worker.join(Math.max(1, (stopBy - System.nanoTime()) / 1_000_000));
        if (worker.isAlive()) worker.interrupt();
    }

    // ── leader's threads: no I/O, no waiting ────────────────────────────

    void fill(String symbol, boolean isLong, int qty, int leaderNet, double price, double stop, double target, Instant at) {
        Sym s = sym(symbol);
        if (s == null) {
            skip(symbol, "not a contract the follower trades");
            return;
        }
        if (!queue.offer(new Fill(s, s.exits.get(), isLong, qty, leaderNet, price, stop, target, at))) {
            skip(symbol, "queue full");
        }
    }

    void levels(String symbol, double stop, double target) {
        Sym s = sym(symbol);
        if (s == null) return;
        synchronized (s) {
            long now = s.exits.get();
            Levels old = s.levels != null && s.levels.exits == now ? s.levels : new Levels(now, Double.NaN, Double.NaN);
            s.levels = new Levels(now, Double.isNaN(stop) ? old.stop : stop, Double.isNaN(target) ? old.target : target);
        }
        queue.offer(WAKE);
    }

    /**
     * A partial close would leave the attached stops larger than the position, and they would then open the
     * opposite side. So the follower leaves completely and skips the rest of this trade.
     */
    void leaderReduced(String symbol) {
        Sym s = sym(symbol);
        if (s == null) return;
        s.exitReason = "leader took partial profit";
        s.blocked = s.exits.incrementAndGet();
        queue.offer(WAKE);
    }

    void leaderClosed(String symbol, String reason) {
        Sym s = sym(symbol);
        if (s != null) exit(s, "leader closed: " + reason);
    }

    void flattenAll(String reason) { syms.values().forEach(s -> exit(s, "leader flattened: " + reason)); }

    void kill(String reason) {
        killed = reason;
        syms.values().forEach(s -> exit(s, "kill switch: " + reason));
    }

    void killReset() { killed = null; }

    void price(String symbol, double price, Instant at) {
        Sym s = sym(symbol);
        if (s != null) s.last = new Price(price, at);
    }

    void leaderSynced(Map<String, Integer> signed) {
        leaderAtStart = Map.copyOf(signed);
        queue.offer(WAKE);
    }

    private void exit(Sym s, String reason) {
        s.exitReason = reason;
        s.exits.incrementAndGet();
        queue.offer(WAKE);
    }

    private Sym sym(String symbol) {
        // Micros only: the Lucid size cap is counted in micros.
        return EngineConfig.SYMBOLS.contains(symbol) ? syms.computeIfAbsent(symbol, Sym::new) : null;
    }

    // ── worker ──────────────────────────────────────────────────────────

    private void run() {
        try {
            for (MirrorStore.Owned o : store.load()) {
                Sym s = sym(o.symbol());
                if (s == null) throw new IOException("unknown symbol");
                s.side = o.side();
                s.lots.addAll(o.lots());
            }
        } catch (IOException | RuntimeException e) {
            memoryLost = true;
            alert("memory", "the file with the follower's open positions is unreadable (" + e.getClass().getSimpleName()
                    + "). NOTHING WILL BE COPIED. Check this account in Tradovate, then delete the file.");
        }
        while (!stopped || exitPending() && System.nanoTime() < stopBy) {
            try {
                step();
            } catch (InterruptedException e) {
                break;   // only awaitStop() interrupts
            } catch (RuntimeException e) {
                // Class and place only: a message can contain the address, the account or the key.
                alert("worker", e.getClass().getSimpleName() + (e.getStackTrace().length > 0 ? " at " + e.getStackTrace()[0] : ""));
                try {
                    Thread.sleep(timing.poll.toMillis());   // never spin beside the leader
                } catch (InterruptedException i) {
                    break;
                }
            }
        }
        for (Sym s : syms.values()) {
            if (s.side != 0) alert("stopped", s.symbol + " is still open while the follower stops. "
                    + "Its stop and target stay at the broker.");
        }
    }

    private boolean exitPending() { return syms.values().stream().anyMatch(s -> s.side != 0 && s.exiting()); }

    private void step() throws InterruptedException {
        syncWithLeader();
        for (Sym s : syms.values()) {
            LocalTime t = LocalTime.ofInstant(clock.instant(), ET);
            if (s.side != 0 && s.forced == null && !t.isBefore(cfg.flattenAtEt()) && t.isBefore(cfg.reopenEt())) {
                force(s, "daily close");
            }
            if (s.exiting()) {
                leave(s);
            } else if (s.side != 0) {
                moveLevels(s);
                check(s);
            }
        }
        if (queue.poll(Math.min(200, timing.poll.toMillis()), TimeUnit.MILLISECONDS) instanceof Fill f) copy(f);
    }

    /** After a restart: keep a copied position only while the leader still holds that side. */
    private void syncWithLeader() {
        Map<String, Integer> leader = leaderAtStart;
        if (synced || leader == null) return;
        for (Sym s : syms.values()) {
            if (s.side == 0) continue;
            int qty = s.lots.stream().mapToInt(l -> l.qty).sum();
            // No lots = the engine died while the entry was on its way; it may still arrive.
            if (qty == 0) s.unclearUntil = System.nanoTime() + timing.watch.toNanos();
            if (qty == 0 || leader.getOrDefault(s.symbol, 0) * s.side < qty) {
                force(s, "restart: the leader no longer holds this position");
            } else {
                log.info("[FOLLOWER {}] {} resumed after a restart ({} contracts)", label, s.symbol, qty);
            }
        }
        synced = true;
    }

    // ── entry ───────────────────────────────────────────────────────────

    private void copy(Fill f) throws InterruptedException {
        Sym s = f.sym;
        String no = refusal(f);
        CrossTradeRelay.Positions before = null;
        if (no == null) {
            before = relay.positions();
            no = before == null ? "the account's position is unknown" : conflict(f, before);
        }
        int qty = 0;
        if (no == null) {
            qty = Math.min(Math.min(f.qty, f.leaderNet - Math.abs(before.of(s.symbol))), cfg.maxContracts() - before.gross());
            // Everything again: the read took time.
            no = qty <= 0 ? "size limit reached" : refusal(f);
        }
        if (no != null) {
            skip(s.symbol, no);
            return;
        }

        int sideBefore = s.side;
        s.side = f.isLong ? 1 : -1;
        if (!save()) {   // must be on disk before the order exists
            s.side = sideBefore;
            skip(s.symbol, "cannot write the follower's position file");
            return;
        }
        String tag = "v7-" + UUID.randomUUID();
        s.unclearUntil = System.nanoTime() + timing.http.plus(timing.watch).toNanos();
        CrossTradeRelay.Placed p = relay.place(s.symbol, f.isLong, qty, f.stop, f.target, s.tick, tag);
        if (p.outcome() == Transport.Outcome.REFUSED) {
            s.side = sideBefore;
            s.unclearUntil = 0;
            save();
            alert("entry", s.symbol + " entry refused: " + p.note());
            return;
        }
        if (p.stopId() != null && p.targetId() != null) {
            s.lots.add(new Lot(qty, p.stopId(), p.targetId(), f.stop, f.target));
            save();
        }
        if (p.outcome() == Transport.Outcome.UNKNOWN || p.entryId() == null || p.stopId() == null || p.targetId() == null) {
            force(s, "entry " + tag + " is unclear (" + p.note() + "); it is not repeated");
            return;
        }
        confirm(f, qty, before.of(s.symbol), p);
    }

    /** Reasons not to copy that need no request. */
    private String refusal(Fill f) {
        Sym s = f.sym;
        if (f.exits != s.exits.get()) return "the leader has already left";
        if (s.exiting()) return "the previous position is not confirmed closed";
        if (killed != null) return "kill switch";
        if (stopped) return "the engine is shutting down";
        if (memoryLost) return "the follower's position file is unreadable";
        if (!synced) return "the leader has not reported its positions yet";
        if (s.blocked == f.exits) return "the follower already left this trade";
        LocalTime t = LocalTime.ofInstant(clock.instant(), ET);
        if (!t.isBefore(cfg.noEntryAfterEt()) && t.isBefore(cfg.reopenEt())) return "too close to Lucid's daily close";
        int dir = f.isLong ? 1 : -1;
        if (f.qty <= 0 || f.at == null || !((f.price - f.stop) * dir > 0) || !((f.target - f.price) * dir > 0)) {
            return "the fill has no valid stop and target";
        }
        for (AccountMirror m : peers) {
            if (m != this && m.holds(-dir)) return "another follower account still holds the opposite side";
        }
        // Both directions: a time in the future means the clocks disagree.
        long age = Math.abs(Duration.between(f.at, clock.instant()).toMillis());
        if (age > cfg.maxAgeSeconds() * 1000L) return "the leader's fill is " + age + " ms old";
        Price last = s.last;
        if (last != null && !last.at.isBefore(f.at)) {
            if (Math.abs(last.value - f.price) > cfg.maxDriftTicks() * s.tick) return "price moved away from the leader's fill";
            if ((last.value - f.stop) * dir <= 0 || (f.target - last.value) * dir <= 0) return "price is already at the stop or target";
        }
        return null;
    }

    private String conflict(Fill f, CrossTradeRelay.Positions p) {
        Sym s = f.sym;
        int dir = f.isLong ? 1 : -1;
        for (Map.Entry<String, Integer> e : p.net().entrySet()) {
            if (e.getValue() * dir > 0) continue;
            // Same symbol: the leader turned round. Another symbol can be a leader trade of its own: keep it.
            if (e.getKey().equals(s.symbol) && s.side != 0) force(s, "opposite to the leader");
            return "the account holds the opposite side in " + e.getKey();
        }
        int net = p.of(s.symbol);
        if (net != 0 && s.side == 0) return "the account holds a position the follower did not open";
        if (net == 0 && s.side != 0) {
            s.blocked = f.exits;
            closedByBroker(s);
            return "the follower's own stop or target already closed this trade";
        }
        return null;
    }

    /** Accepted is not filled: wait for the contracts and their stop. */
    private void confirm(Fill f, int qty, int before, CrossTradeRelay.Placed p) throws InterruptedException {
        Sym s = f.sym;
        long deadline = System.nanoTime() + timing.confirm.toNanos();
        int expected = before + qty * s.side;
        CrossTradeRelay.Positions now = null;
        Set<String> working = null;
        while (System.nanoTime() < deadline) {
            if (f.exits != s.exits.get()) return;   // leave() takes over; unclearUntil is still set
            now = relay.positions();
            if (now != null && now.of(s.symbol) == expected) {
                s.unclearUntil = 0;
                s.instrument = now.instruments().get(s.symbol);
                working = relay.workingOrders();
                if (protectedBy(s, working) == Math.abs(expected)) {
                    s.nextCheck = System.nanoTime() + timing.health.toNanos();
                    log.info("[FOLLOWER {}] copied {} {} {} (now {}), stop {} target {}", label,
                            f.isLong ? "BUY" : "SELL", qty, s.symbol, expected, f.stop, f.target);
                    return;
                }
            }
            Thread.sleep(timing.poll.toMillis());
        }
        working = relay.workingOrders();
        if (now != null && now.of(s.symbol) == before && working != null && !working.contains(p.entryId())
                && !working.contains(p.stopId()) && !working.contains(p.targetId())) {
            // Tradovate can still reject an accepted order about a second later.
            s.lots.remove(s.lots.size() - 1);
            s.unclearUntil = 0;
            if (before == 0) s.side = 0;
            save();
            alert("entry", s.symbol + " entry was accepted but never filled (rejected by the broker)");
            return;
        }
        force(s, "the copied entry or its stop could not be confirmed");
    }

    private static int protectedBy(Sym s, Set<String> working) {
        return working == null ? -1 : s.lots.stream().filter(l -> working.contains(l.stopId)).mapToInt(l -> l.qty).sum();
    }

    // ── while open ──────────────────────────────────────────────────────

    private void moveLevels(Sym s) throws InterruptedException {
        Levels want = s.levels;
        if (want == null || want.exits != s.exits.get() || System.nanoTime() < s.nextLevelTry) return;
        boolean ok = true;
        boolean changed = false;
        for (Lot l : s.lots) {
            if ((want.stop - l.stop) * s.side > 0) {   // only ever closer; false for NaN
                boolean done = relay.change(l.stopId, "stopPrice", want.stop, s.tick).ok();
                if (done) l.stop = want.stop;
                ok &= done;
                changed |= done;
            }
            if (!Double.isNaN(want.target) && want.target != l.target) {
                boolean done = relay.change(l.targetId, "limitPrice", want.target, s.tick).ok();
                if (done) l.target = want.target;
                ok &= done;
                changed |= done;
            }
        }
        if (changed) save();
        if (ok) {
            s.levelTries = 0;
            return;
        }
        alert("levels", s.symbol + " stop or target could not be moved; the previous one stays in place");
        s.nextLevelTry = System.nanoTime() + timing.poll.toNanos() * 2;
        if (++s.levelTries >= LEVEL_TRIES) {
            s.levelTries = 0;
            synchronized (s) {
                if (s.levels == want) s.levels = null;
            }
        }
    }

    private void check(Sym s) throws InterruptedException {
        if (System.nanoTime() < s.nextCheck) return;
        s.nextCheck = System.nanoTime() + timing.health.toNanos();
        CrossTradeRelay.Positions p = relay.positions();
        int net = p == null ? 0 : p.of(s.symbol);
        if (p != null && net == 0) {
            s.blocked = s.exits.get();
            closedByBroker(s);
        } else if (net * s.side < 0) {
            force(s, "the account is on the opposite side of the leader");
        } else if (p != null && protectedBy(s, relay.workingOrders()) == Math.abs(net)) {
            s.badChecks = 0;
        } else {
            alert("check", s.symbol + " position or stop could not be verified");
            // Twice in a row, because a stop or target may be filling right now.
            if (++s.badChecks >= 2 && p != null) force(s, "the stop does not match the position");
        }
    }

    // ── exit ────────────────────────────────────────────────────────────

    private void force(Sym s, String why) {
        if (s.forced == null) {
            s.seen = null;
            s.attempts = 0;
            s.nextTry = 0;
        }
        s.forced = why;
        s.blocked = s.exits.get();
        alert("flatten", s.symbol + " flattening: " + why);
    }

    /** Flat by its own bracket: no close order needed, only the check that no bracket order is left. */
    private void closedByBroker(Sym s) {
        log.info("[FOLLOWER {}] {} was closed by its own stop or target", label, s.symbol);
        s.forced = "closed at the broker";
        s.seen = 0;
        s.attempts = 0;
        s.nextTry = 0;
    }

    private void leave(Sym s) throws InterruptedException {
        long exits = s.exits.get();
        if (s.side == 0) {
            finished(s, exits);
            return;
        }
        if (exits != s.exitsDone && s.forced == null) {   // a leader exit starts at once, whatever ran before
            s.forced = s.exitReason;
            s.seen = null;
            s.attempts = 0;
            s.nextTry = 0;
            log.info("[FOLLOWER {}] {} flattening: {}", label, s.symbol, s.exitReason);
        }
        if (System.nanoTime() < s.nextTry) return;

        String answer = "";
        if (s.seen == null || s.seen != 0) answer = relay.close(s.instrument);
        s.seen = null;
        for (int i = 0; i < 3 && (s.seen == null || s.seen != 0); i++) {
            if (i > 0) Thread.sleep(timing.poll.toMillis());
            CrossTradeRelay.Positions p = relay.positions();
            s.seen = p == null ? null : (Integer) p.of(s.symbol);
            if (p != null && p.instruments().containsKey(s.symbol)) s.instrument = p.instruments().get(s.symbol);
        }
        if (s.seen == null || s.seen != 0) {
            again(s, "NOT CONFIRMED FLAT (" + (s.seen == null ? "position unknown" : "position " + s.seen)
                    + ", close: " + answer + ")");
            return;
        }
        // A leftover stop would open a new position later.
        Set<String> working = relay.workingOrders();
        boolean clean = working != null;
        for (Lot l : s.lots) {
            for (String id : List.of(l.stopId, l.targetId)) {
                if (working == null || working.contains(id)) {
                    relay.cancel(id);
                    clean = false;
                }
            }
        }
        if (!clean) {
            again(s, "is flat, but its stop/target orders are not confirmed gone");
            return;
        }
        if (System.nanoTime() < s.unclearUntil) {
            s.nextTry = System.nanoTime() + timing.poll.toNanos() * 5;
            return;
        }
        s.side = 0;
        s.lots.clear();
        s.instrument = s.symbol + "1!";
        save();
        // An entry whose answer never came has a stop and target the follower cannot name.
        long strangers = working.stream().filter(id -> syms.values().stream().flatMap(o -> o.lots.stream())
                .noneMatch(l -> id.equals(l.stopId) || id.equals(l.targetId))).count();
        if (strangers > 0) {
            alert("orders", s.symbol + " is flat, but " + strangers + " working order(s) the follower does not know "
                    + "remain in this account. If they are not yours, CANCEL THEM IN TRADOVATE: a leftover stop opens a position.");
        }
        log.info("[FOLLOWER {}] {} flat ({})", label, s.symbol, s.forced);
        finished(s, exits);
    }

    private void again(Sym s, String what) {
        s.attempts++;
        long wait = Math.min(15, 1L << Math.min(s.attempts - 1, 4));
        s.nextTry = System.nanoTime() + timing.poll.toNanos() * wait;
        alert("flatten", s.symbol + " " + what + ", attempt " + s.attempts
                + ". Trying again; CLOSE IT IN TRADOVATE if this continues.");
    }

    private static void finished(Sym s, long exits) {
        s.exitsDone = exits;   // an exit that arrived meanwhile stays open and is handled next
        s.forced = null;
        s.attempts = 0;
        s.unclearUntil = 0;
        s.badChecks = 0;
        s.levelTries = 0;
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private boolean save() {
        List<MirrorStore.Owned> owned = new ArrayList<>();
        for (Sym s : syms.values()) {
            if (s.side != 0) owned.add(new MirrorStore.Owned(s.symbol, s.side, List.copyOf(s.lots)));
        }
        try {
            store.save(owned);
            return true;
        } catch (IOException e) {
            alert("memory", "cannot write the position file (" + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    private void skip(String symbol, String why) {
        log.warn("[FOLLOWER {}] {} NOT COPIED: {}", label, symbol, why);
    }

    private void alert(String site, String message) {
        EngineTelemetry.error("Follower." + site, "FOLLOWER " + label + ": " + message);
    }
}
