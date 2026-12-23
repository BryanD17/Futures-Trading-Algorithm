package com.topstep.trading.execution;

import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.connector.BracketBroker.BrokerOrder;
import com.topstep.trading.connector.BracketBroker.BrokerPosition;
import com.topstep.trading.connector.BracketBroker.BrokerSnapshot;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderStatus;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.entry.EntryPlanner;
import com.topstep.trading.entry.LadderPlan;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.risk.RiskConfig;
import com.topstep.trading.strategy.TradeTier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * V7 LIVE: the resting limits of a laddered entry, from submission until every one of them is
 * filled, cancelled or rejected. A ladder is ONE entry and ONE trade.
 *
 * <h2>Fills</h2>
 * The quantity in an entry callback is the number of contracts filled SINCE the previous callback of
 * that order (PARTIALLY_FILLED ... FILLED). New contracts go to
 * {@link BracketOrderManager#scaleIn}, which places their stop first. Contracts that cannot join (their
 * position is already closing, the ladder was cancelled unfilled, or no stop could be placed) are closed
 * by market. A cancel acknowledgement says nothing about contracts filled just before it, so the broker's
 * position is checked before a cancelled ladder is considered over.
 *
 * <h2>Locking</h2>
 * Order: {@link #lock()}, then the bracket's monitor. {@link #cancelForExit} runs under the bracket's
 * monitor and therefore never takes the lock. Orders are submitted without the lock, so the first rung
 * can be protected while the others are still being sent.
 */
public final class LadderEntryManager {

    /** What the runner does around a ladder; keeps account bookkeeping out of this class. */
    public interface Host {
        /** The first contracts are in and protected. */
        void onOpened(StrategySignalEvent signal, double price);
        /** Contracts joined the bracket (also called for the first ones). */
        void onScaledIn(StrategySignalEvent signal, BracketOrderManager.BracketOrder bracket);
        /** Nothing ever filled and the strategy still waits for this entry. */
        void onUnfilled(StrategySignalEvent signal, String reason);
        /** Contracts that could not join were closed. {@code partOfTrade}: this ladder's trade is already being counted. */
        void onLateFillClosed(StrategySignalEvent signal, int quantity, double entry, double exit, boolean partOfTrade);
        /** An unprotected fill could not be closed either. */
        void onCritical(String symbol, String why);
    }

    /** An acknowledged cancel is final only after the broker's position view had time to catch up. */
    static final long SETTLE_MS = 2_000;
    /** How often a healthy ladder is compared with the broker (missed callbacks). */
    static final long SYNC_MS = 15_000;
    private static final int CLOSE_ATTEMPTS = 3;

    private static final class Rung {
        final Order order;
        volatile String id;          // broker id; null until acknowledged
        volatile boolean done;       // nothing can fill any more
        volatile long goneAt = -1;   // clock ms the broker acknowledged the cancel / said "not open"
        int reported;                // contracts filled according to callbacks (guarded by lock)

        Rung(Order order) { this.order = order; }
    }

    private static final class Ladder {
        final StrategySignalEvent signal;
        final LadderPlan plan;
        final List<Rung> rungs = new ArrayList<>();
        final Instant expiresAt;
        volatile String closed;          // why no more fills are wanted; null = open for fills
        volatile boolean exiting;        // the position started to close: every further fill is late
        volatile boolean releaseLatch = true;
        volatile boolean submitting = true;
        volatile long syncedAt;
        // guarded by lock
        int accounted;
        boolean joined;                  // at least one fill became a bracket
        boolean lateFills;               // broker position and engine position differ on purpose
        boolean finished;
        int version;

        Ladder(StrategySignalEvent signal, LadderPlan plan, Instant expiresAt) {
            this.signal = signal;
            this.plan = plan;
            this.expiresAt = expiresAt;
        }

        String symbol() { return signal.getSymbol(); }
    }

    private final BracketBroker broker;
    private final BracketOrderManager brackets;
    private final ExecutionEngine execution;
    private final Host host;
    private final Path store;
    private final LongSupplier clock;
    private final Object lock = new Object();
    private final Map<String, Ladder> active = new ConcurrentHashMap<>();
    /** Order id -> single-limit entry that filled in parts. */
    private final Map<String, Ladder> takenOver = new ConcurrentHashMap<>();
    /** Orders of a previous run that could not be cancelled yet. */
    private final Set<String> leftovers = ConcurrentHashMap.newKeySet();

    /** @param store file that remembers resting order ids, so a crash cannot orphan them */
    public LadderEntryManager(BracketBroker broker, BracketOrderManager brackets, ExecutionEngine execution,
                              Host host, Path store) {
        this(broker, brackets, execution, host, store, System::currentTimeMillis);
    }

    LadderEntryManager(BracketBroker broker, BracketOrderManager brackets, ExecutionEngine execution,
                       Host host, Path store, LongSupplier clock) {
        this.broker = broker;
        this.brackets = brackets;
        this.execution = execution;
        this.host = host;
        this.store = store;
        this.clock = clock;
        brackets.setRestingEntryCanceller(this::cancelForExit);
    }

    /** Hold this while closing positions, so that no fill is booked half way through. */
    public Object lock() { return lock; }

    public boolean isActive(String symbol) { return active.containsKey(symbol); }

    // ── submission ──────────────────────────────────────────────────────

    /** Rest every rung. Returns false when the symbol already has a ladder. */
    public boolean submit(StrategySignalEvent signal, LadderPlan plan, int ttlMinutes) {
        String symbol = signal.getSymbol();
        Ladder l = new Ladder(signal, plan, Instant.ofEpochMilli(clock.getAsLong()).plus(Duration.ofMinutes(ttlMinutes)));
        l.syncedAt = clock.getAsLong();
        for (EntryLadder.Rung r : plan.rungs()) {
            l.rungs.add(new Rung(Order.builder().symbol(symbol).side(plan.side()).type(OrderType.LIMIT)
                    .quantity(r.quantity()).limitPrice(r.price()).build()));
        }
        if (active.putIfAbsent(symbol, l) != null) return false;
        execution.submitLadder(l.rungs.stream().map(r -> r.order).toList(), plan, signal.getTier(),
                signal.getCandleTime(), l.expiresAt);
        for (Rung r : l.rungs) {
            if (EntryPlanner.stopAlreadyReached(plan.side(), plan.stop(), execution.getLastPrice(symbol))) {
                close(l, "price is already at or beyond the stop", true);
            }
            if (l.closed != null) {
                markDone(l, r);
                continue;
            }
            try {
                String id = broker.submitEntryOrder(r.order, (oid, status, price, qty) -> onUpdate(l, r, status, price, qty));
                r.order.setOrderId(id);
                r.id = id;
                persist();
                System.out.println("[LADDER] " + symbol + " " + plan.side() + " " + r.order.getQuantity() + " @ "
                        + r.order.getLimitPrice() + " resting: " + id);
                if (l.closed != null) cancelRung(l, r, l.closed);   // closed while this one was on its way
            } catch (Exception e) {
                EngineTelemetry.error("LadderEntryManager.submit", e);
                System.err.println("[LADDER] ERROR " + symbol + " limit " + r.order.getQuantity() + " @ "
                        + r.order.getLimitPrice() + " not accepted: " + e.getMessage() + " — the other rungs stay");
                markDone(l, r);
                cancelUnacknowledged(l, r);
            }
        }
        l.submitting = false;
        settle(l, false);
        return true;
    }

    /**
     * An ordinary single-limit entry started to fill in parts. From here on it needs exactly what a
     * ladder needs (protect each increment, stop filling once the position closes), so it becomes a
     * one-rung ladder; pass every further update to {@link #onForeignUpdate}.
     */
    public boolean takeOver(StrategySignalEvent signal, Order resting, LadderPlan plan, int ttlMinutes) {
        Ladder l = new Ladder(signal, plan, resting.getCreatedAt().plus(Duration.ofMinutes(ttlMinutes)));
        l.syncedAt = clock.getAsLong();
        Rung r = new Rung(resting);
        r.id = resting.getOrderId();
        l.rungs.add(r);
        l.submitting = false;
        if (active.putIfAbsent(signal.getSymbol(), l) != null) return false;
        takenOver.put(r.id, l);
        persist();
        return true;
    }

    /** @return true when the order belongs to an entry taken over with {@link #takeOver} */
    public boolean onForeignUpdate(String orderId, OrderStatus status, Double price, Integer qty) {
        Ladder l = orderId == null ? null : takenOver.get(orderId);
        if (l == null) return false;
        onUpdate(l, l.rungs.get(0), status, price, qty);
        if (status == OrderStatus.FILLED || status == OrderStatus.CANCELED || status == OrderStatus.REJECTED) {
            takenOver.remove(orderId);
        }
        return true;
    }

    /** The submit call failed but the order may exist (lost response): look for it and cancel it. */
    private void cancelUnacknowledged(Ladder l, Rung r) {
        BrokerSnapshot snap = snapshot("unacknowledged limit " + l.symbol());
        if (snap == null) return;
        for (BrokerOrder o : snap.ordersFor(l.symbol())) {
            boolean known = l.rungs.stream().anyMatch(x -> o.orderId.equals(x.id));
            if (!known && o.type == BracketBroker.ORDER_TYPE_LIMIT && o.side == l.plan.side()
                    && o.size == r.order.getQuantity() && Math.abs(o.limitPrice - r.order.getLimitPrice()) < 1e-6) {
                leftovers.add(o.orderId);
            }
        }
        cancelLeftovers();
    }

    // ── broker callbacks ────────────────────────────────────────────────

    private void onUpdate(Ladder l, Rung r, OrderStatus status, Double price, Integer qty) {
        if (status == null) return;
        synchronized (lock) {
            switch (status) {
                case FILLED, PARTIALLY_FILLED -> {
                    int room = r.order.getQuantity() - r.reported;
                    r.reported += Math.max(0, Math.min(room, qty != null ? qty : status == OrderStatus.FILLED ? room : 0));
                    r.order.updateStatus(status);
                    if (r.reported == r.order.getQuantity()) markDone(l, r);
                    else if (status == OrderStatus.FILLED && r.goneAt < 0) r.goneAt = clock.getAsLong();
                    int reported = l.rungs.stream().mapToInt(x -> x.reported).sum();
                    double px = price != null && price > 0 ? price : r.order.getLimitPrice();
                    try {
                        account(l, reported - l.accounted, px);
                    } catch (RuntimeException e) {
                        // Counted already: rethrowing would make the connector deliver the same contracts again.
                        EngineTelemetry.error("LadderEntryManager.fill", e);
                        host.onCritical(l.symbol(), "entry fill could not be processed: " + e);
                    }
                }
                case CANCELED -> {
                    r.order.updateStatus(status);
                    if (r.goneAt < 0) r.goneAt = clock.getAsLong();   // settle() looks for contracts filled before it
                    execution.removeOrderById(l.symbol(), r.order.getOrderId());
                }
                case REJECTED -> {
                    r.order.updateStatus(status);
                    markDone(l, r);
                }
                default -> { }
            }
        }
        if (status == OrderStatus.CANCELED || status == OrderStatus.REJECTED || status == OrderStatus.FILLED) {
            settle(l, false);
        }
    }

    /** {@code delta} newly filled contracts: protect them or close them. Caller holds the lock. */
    private void account(Ladder l, int delta, double price) {
        if (delta <= 0) return;
        l.accounted += delta;
        l.version++;
        boolean wanted = !l.exiting && (l.closed == null || l.joined);
        boolean first = !l.joined;
        TradeTier tier = l.signal.getTier();
        if (wanted && brackets.scaleIn(l.symbol(), "LADDER-" + l.signal.getEventId(), delta, price, tier, l.plan, first)) {
            l.joined = true;
            if (first) host.onOpened(l.signal, price);
            BracketOrderManager.BracketOrder b = brackets.getBracket(l.symbol());
            if (b != null) host.onScaledIn(l.signal, b);
            return;
        }
        boolean partOfTrade = l.joined || l.lateFills;   // one ladder is one trade, however many pieces close late
        l.lateFills = true;
        closeByMarket(l, delta, price, partOfTrade);
        if (l.closed == null) {
            l.closed = "a fill could not be protected";
            l.rungs.forEach(r -> cancelRung(l, r, l.closed));
        }
    }

    private void closeByMarket(Ladder l, int quantity, double entry, boolean partOfTrade) {
        String symbol = l.symbol();
        OrderSide exit = l.plan.isLong() ? OrderSide.SELL : OrderSide.BUY;
        System.err.println("[LADDER] " + symbol + " " + quantity + " @ " + entry + " filled but cannot join the position ("
                + (l.closed != null ? l.closed : l.exiting ? "position is closing" : "no stop") + ") — closing by MARKET");
        boolean[] booked = new boolean[1];
        for (int attempt = 1; ; attempt++) {
            try {
                broker.submitOrder(new Order(symbol, exit, OrderType.MARKET, quantity, 0.0), (id, status, px, q) -> {
                    if (status != OrderStatus.FILLED) return;
                    synchronized (booked) {
                        if (booked[0]) return;
                        booked[0] = true;
                    }
                    host.onLateFillClosed(l.signal, quantity, entry, px != null && px > 0 ? px : entry, partOfTrade);
                    brackets.afterLateFillClosed(symbol);
                });
                return;
            } catch (Exception e) {
                EngineTelemetry.error("LadderEntryManager.closeByMarket", e);
                System.err.println("[LADDER] ERROR market close attempt " + attempt + " failed: " + e.getMessage());
                if (attempt == CLOSE_ATTEMPTS) {
                    host.onCritical(symbol, quantity + " unprotected contracts could not be closed: " + e.getMessage());
                    return;
                }
            }
        }
    }

    // ── cancelling ──────────────────────────────────────────────────────

    /**
     * Stop wanting fills and cancel what rests. A position that is already open keeps its bracket.
     *
     * @param releaseLatch tell the host when the ladder turns out never to have filled
     */
    public void cancel(String symbol, String reason, boolean releaseLatch) {
        Ladder l = active.get(symbol);
        if (l == null) return;
        close(l, reason, releaseLatch);
        settle(l, false);
    }

    public void cancelAll(String reason) {
        for (String symbol : active.keySet()) cancel(symbol, reason, true);
    }

    /** Kill switch / stop: there may be no later {@link #poll}, so ask the broker for hidden fills right away. */
    public void shutdown() {
        for (Ladder l : active.values()) {
            close(l, "engine stops", true);
            settle(l, true);
        }
    }

    /** Every position is about to be closed by the caller, who holds {@link #lock()}. */
    public void beforeFlatten(String reason) {
        for (Ladder l : active.values()) {
            // Never filled: stays under observation, so a fill hidden by the cancel is still found and closed.
            if (l.joined) l.exiting = true;
            close(l, reason, true);
        }
    }

    /**
     * A better signal wants the symbol. True when the resting ladder was of a lower tier, never filled
     * and is confirmed gone; false = leave the existing entry in charge.
     */
    public boolean makeWay(String symbol, TradeTier newTier) {
        Ladder l = active.get(symbol);
        if (l == null) return true;
        synchronized (lock) {
            TradeTier tier = l.signal.getTier();
            if (l.accounted == 0 && l.closed != null) l.releaseLatch = true;   // the new signal waits for it too
            if (l.accounted > 0 || l.closed != null || newTier.getLevel() <= tier.getLevel()) return false;
        }
        close(l, "replaced by a " + newTier + " signal", false);
        settle(l, true);
        if (!isActive(symbol)) return true;
        l.releaseLatch = true;   // the new signal is dropped, so the strategy waits for this one again
        return false;
    }

    /** From the bracket, under its monitor: the position starts to close. Takes no lock. */
    private void cancelForExit(String symbol, String reason) {
        Ladder l = active.get(symbol);
        if (l == null) return;
        l.exiting = true;
        close(l, reason, true);
    }

    private void close(Ladder l, String reason, boolean releaseLatch) {
        if (l.closed == null) {
            l.releaseLatch = releaseLatch;
            l.closed = reason;   // before reading ids: submit() writes the id first and then checks this
            System.out.println("[LADDER] " + l.symbol() + " closed for fills: " + reason);
        }
        for (Rung r : l.rungs) cancelRung(l, r, reason);
    }

    private void cancelRung(Ladder l, Rung r, String reason) {
        if (r.done || r.goneAt >= 0 || r.id == null) return;
        if (cancelOrder(r.id, reason)) {
            r.goneAt = clock.getAsLong();
            execution.removeOrderById(l.symbol(), r.order.getOrderId());
        }   // otherwise poll() tries again
    }

    /** True when the order is no longer open at the broker. */
    private boolean cancelOrder(String id, String reason) {
        try {
            broker.cancelOrder(id);
            System.out.println("[LADDER] order " + id + " cancelled: " + reason);
            return true;
        } catch (BracketBroker.OrderNotWorkingException gone) {
            return true;
        } catch (Exception e) {
            EngineTelemetry.error("LadderEntryManager.cancel", e);
            System.err.println("[LADDER] ERROR cancel of " + id + " failed: " + e.getMessage() + " — will be retried");
            return false;
        }
    }

    // ── housekeeping ────────────────────────────────────────────────────

    /** Every few seconds: expiry, the no-entry block, failed cancels, missed callbacks. */
    public void poll() {
        cancelLeftovers();
        brackets.recheckRefusedStops();
        long now = clock.getAsLong();
        Instant t = Instant.ofEpochMilli(now);
        for (Ladder l : active.values()) {
            if (l.closed != null) {
                for (Rung r : l.rungs) cancelRung(l, r, l.closed);
            } else if (!t.isBefore(l.expiresAt)) {
                close(l, "entry.ladder.ttlMinutes passed", true);
            } else if (RiskConfig.inNoEntryBlock(t)) {
                close(l, "14:45-17:00 CT no-entry block", true);
            } else if (now - l.syncedAt >= SYNC_MS) {
                syncWithBroker(l);
            }
            settle(l, false);
        }
    }

    /** Per live candle: once price has been to T1 the setup is played out, filled or not. */
    public void onCandle(Candle c) {
        Ladder l = active.get(c.getSymbol());
        if (l == null || l.closed != null) return;
        Instant from = l.signal.getCandleTime();
        if (from != null && !c.getTimestamp().isAfter(from)) return;
        if (l.plan.reachedT1(c.getHigh(), c.getLow())) cancel(c.getSymbol(), "T1 reached", true);
        else if (RiskConfig.inNoEntryBlock(c.getTimestamp())) cancel(c.getSymbol(), "14:45-17:00 CT no-entry block", true);
    }

    /** Forget the ladder once nothing of it can fill any more. */
    private void settle(Ladder l, boolean immediately) {
        if (l.submitting) return;
        long now = clock.getAsLong();
        boolean unsettled = false;
        for (Rung r : l.rungs) {
            if (r.done) continue;
            if (r.goneAt < 0) return;   // still resting
            unsettled = true;
            if (!immediately && !l.exiting && now - r.goneAt < SETTLE_MS) return;
        }
        // A cancel can hide contracts that filled just before it.
        if (unsettled && !l.exiting && !syncWithBroker(l)) return;
        synchronized (lock) {
            if (l.finished) return;
            l.finished = true;
            l.rungs.forEach(r -> markDone(l, r));
            active.remove(l.symbol(), l);
            if (l.accounted == 0) execution.clearOrderLevelsIfIdle(l.symbol());
        }
        persist();
        if (l.accounted == 0 && l.releaseLatch) {
            host.onUnfilled(l.signal, "ladder unfilled: " + (l.closed != null ? l.closed : "every limit rejected or cancelled"));
        }
    }

    /**
     * Compare with the broker's position and act on fills no callback told us about. Only while the
     * position has not started to close: from then on the two differ for good reasons.
     *
     * @return false when the broker could not be asked
     */
    private boolean syncWithBroker(Ladder l) {
        int version;
        synchronized (lock) { version = l.version; }
        BrokerSnapshot snap = snapshot("ladder " + l.symbol());
        if (snap == null) return false;
        l.syncedAt = clock.getAsLong();
        synchronized (lock) {
            if (l.version != version) return false;   // a fill came in meanwhile: the view is old
            if (l.exiting || l.lateFills) return true;
            BrokerPosition p = snap.position(l.symbol());
            if (p == null || p.isLong != l.plan.isLong()) return true;
            int missed = Math.min(p.size, l.plan.quantity()) - l.accounted;
            if (missed > 0) {
                System.err.println("[LADDER] " + l.symbol() + " broker holds " + p.size + ", callbacks reported "
                        + l.accounted + " — acting on " + missed + " missed contract(s)");
                account(l, missed, p.averagePrice);
            }
            return true;
        }
    }

    private void markDone(Ladder l, Rung r) {
        r.done = true;
        execution.removeOrderById(l.symbol(), r.order.getOrderId());
    }

    private BrokerSnapshot snapshot(String context) {
        try {
            return broker.fetchBrokerSnapshot();
        } catch (Exception e) {
            EngineTelemetry.error("LadderEntryManager.snapshot", e);
            System.err.println("[LADDER] broker view unavailable (" + context + "): " + e.getMessage());
            return null;
        }
    }

    // ── crash recovery ──────────────────────────────────────────────────

    /**
     * Engine start, BEFORE positions are adopted: cancel limits a crashed run left resting. What they
     * filled in the meantime is adopted with a stop by {@link BracketOrderManager#reconcileOnStartup}.
     */
    public void recoverOnStartup() {
        if (!Files.exists(store)) return;
        try {
            for (String id : Files.readAllLines(store)) if (!id.isBlank()) leftovers.add(id.trim());
        } catch (IOException e) {
            EngineTelemetry.error("LadderEntryManager.recover", e);
            System.err.println("[LADDER] ERROR cannot read " + store + ": " + e.getMessage() + " — check resting orders by hand");
        }
        for (int i = 0; i < CLOSE_ATTEMPTS && !leftovers.isEmpty(); i++) cancelLeftovers();
    }

    private void cancelLeftovers() {
        if (leftovers.isEmpty()) return;
        leftovers.removeIf(id -> cancelOrder(id, "left over from an earlier run or a lost response"));
        persist();
    }

    private synchronized void persist() {
        Set<String> ids = new TreeSet<>(leftovers);
        for (Ladder l : active.values()) {
            for (Rung r : l.rungs) if (r.id != null && !r.done) ids.add(r.id);
        }
        try {
            if (ids.isEmpty()) {
                Files.deleteIfExists(store);
                return;
            }
            Files.createDirectories(store.toAbsolutePath().getParent());
            Path tmp = store.resolveSibling(store.getFileName() + ".tmp");
            Files.write(tmp, ids);
            Files.move(tmp, store, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EngineTelemetry.error("LadderEntryManager.persist", e);
            System.err.println("[LADDER] ERROR cannot write " + store + ": " + e.getMessage()
                    + " — a crash now would leave resting limits behind");
        }
    }
}
