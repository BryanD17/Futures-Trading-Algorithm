package com.topstep.trading;

import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.connector.OrderListener;
import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderStatus;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.domain.Position;
import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.entry.LadderPlan;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.execution.BracketOrderManager;
import com.topstep.trading.execution.ExecutionEngine;
import com.topstep.trading.execution.LadderEntryManager;
import com.topstep.trading.execution.LadderTestAccess;
import com.topstep.trading.strategy.TradeTier;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** The LIVE order path (ladder manager, bracket manager, account funnel) on a stateful fake broker. */
class LadderHarness {
    static final String SYM = "MNQ";
    /** 2026-09-28 09:00 CT. */
    static final long T0 = Instant.parse("2026-09-28T14:00:00Z").toEpochMilli();

    static final class Resting {
        final String id; final int type; final OrderSide side; final double price; final OrderListener listener;
        int left;
        Resting(String id, int type, OrderSide side, int qty, double price, OrderListener l) {
            this.id = id; this.type = type; this.side = side; this.left = qty; this.price = price; this.listener = l;
        }
    }

    /** Fills by price; callbacks are queued and delivered by {@link #deliver} in any order. */
    static final class FakeBroker implements BracketBroker {
        final Map<String, Resting> book = new LinkedHashMap<>();
        /** Reports of one order arrive in sequence; those of different orders in any order. */
        final List<Map.Entry<String, Runnable>> callbacks = new ArrayList<>();
        final List<String> ops = new ArrayList<>();
        double price = 30020;
        int position;            // signed
        double average;
        int worst;               // most contracts ever held against the entry direction
        long id = 100;
        int rejectStops, rejectEntries, failCancels, failMarket;
        boolean snapshotDown;
        boolean acceptButThrow;
        /** Money in minus out over every fill, in points x contracts: the truth realized P&L must match when flat. */
        double cash;
        /** Non-null: the position the broker still SHOWS (its view lags behind the fills). */
        BrokerPosition stale;
        /** The broker's view lags and shows no position. */
        boolean showFlat;

        private String rest(int type, OrderSide side, int qty, double px, OrderListener l) {
            String oid = String.valueOf(id++);
            book.put(oid, new Resting(oid, type, side, qty, px, l));
            ops.add("PLACE " + oid + " " + side + (type == ORDER_TYPE_STOP ? " STOP " : " LIMIT ") + qty + " @ " + px);
            return oid;
        }

        @Override public String submitStopOrder(String s, OrderSide side, int qty, double px, OrderListener l) throws IOException {
            assertThat(qty).isPositive();
            boolean wrongSide = side == OrderSide.SELL ? px >= price : px <= price;
            if (wrongSide || rejectStops > 0) {
                if (!wrongSide) rejectStops--;
                ops.add("REJECT " + side + " STOP " + qty + " @ " + px);
                throw new IOException("stop rejected");
            }
            return rest(ORDER_TYPE_STOP, side, qty, px, l);
        }
        @Override public String submitTakeProfitOrder(String s, OrderSide side, int qty, double px, OrderListener l) {
            return rest(ORDER_TYPE_LIMIT, side, qty, px, l);
        }
        @Override public String submitEntryOrder(Order o, OrderListener l) throws IOException {
            if (acceptButThrow) {
                acceptButThrow = false;
                rest(ORDER_TYPE_LIMIT, o.getSide(), o.getQuantity(), o.getLimitPrice(), l);
                throw new IOException("timeout");
            }
            if (rejectEntries > 0) { rejectEntries--; throw new IOException("entry rejected"); }
            String oid = rest(ORDER_TYPE_LIMIT, o.getSide(), o.getQuantity(), o.getLimitPrice(), l);
            o.setOrderId(oid);
            return oid;
        }
        @Override public String submitOrder(Order o, OrderListener l) throws IOException {
            assertThat(o.getType()).isEqualTo(OrderType.MARKET);
            if (failMarket > 0) { failMarket--; throw new IOException("market order failed"); }
            ops.add("MARKET " + o.getSide() + " " + o.getQuantity());
            String oid = "M" + id++;
            move(o.getSide(), o.getQuantity(), price);
            double px = price;
            callbacks.add(Map.entry(oid, () -> l.onOrderUpdate(oid, OrderStatus.FILLED, px, o.getQuantity())));
            return oid;
        }
        @Override public void cancelOrder(String oid) throws IOException {
            if (failCancels > 0) { failCancels--; throw new IOException("network"); }
            Resting r = book.remove(oid);
            if (r == null) throw new OrderNotWorkingException(oid, 5, null);
            ops.add("CANCEL " + oid);
            callbacks.add(Map.entry(oid, () -> r.listener.onOrderUpdate(oid, OrderStatus.CANCELED, null, null)));
        }
        @Override public void trackExistingOrder(String oid, String s, int q, OrderSide side, double p, OrderListener l) {
            Resting r = book.get(oid);
            book.put(oid, new Resting(oid, r.type, r.side, r.left, r.price, l));
        }
        @Override public BrokerSnapshot fetchBrokerSnapshot() {
            if (snapshotDown) return null;
            List<BrokerOrder> orders = new ArrayList<>();
            for (Resting r : book.values()) {
                boolean stop = r.type == ORDER_TYPE_STOP;
                orders.add(new BrokerOrder(r.id, SYM, "C", r.type, r.side, r.left, stop ? r.price : Double.NaN,
                        stop ? Double.NaN : r.price));
            }
            if (showFlat) return new BrokerSnapshot(List.of(), orders);
            if (stale != null) return new BrokerSnapshot(List.of(stale), orders);
            return new BrokerSnapshot(position == 0 ? List.of()
                    : List.of(new BrokerPosition(SYM, "C", position > 0, Math.abs(position), average)), orders);
        }

        private void move(OrderSide side, int qty, double px) {
            int signed = side == OrderSide.BUY ? qty : -qty;
            if (position == 0 || (position > 0) == (signed > 0)) {
                average = (average * Math.abs(position) + px * qty) / (Math.abs(position) + qty);
            }
            position += signed;
            cash -= signed * px;
            if (position == 0) average = 0;
        }

        /** Fill part (or all) of one resting order; the callback carries the increment. */
        void fill(String oid, int qty, double px) { fill(oid, qty, px, true); }

        void fill(String oid, int qty, double px, boolean report) {
            Resting r = book.get(oid);
            r.left -= qty;
            move(r.side, qty, px);
            boolean full = r.left == 0;
            if (full) book.remove(oid);
            ops.add("FILL " + oid + " " + r.side + " " + qty + " @ " + px);
            if (report) {
                callbacks.add(Map.entry(oid, () -> r.listener.onOrderUpdate(oid, full ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED, px, qty)));
            }
        }

        /** The market trades at {@code px}: everything it touches fills. */
        /** Fill every resting order of this kind at px without delivering anything. */
        void fillAll(int type, OrderSide side, double at, double px) {
            price = px;
            for (Resting r : new ArrayList<>(book.values())) {
                if (r.type == type && r.side == side && (Double.isNaN(at) || r.price == at)) fill(r.id, r.left, px);
            }
        }

        void trade(double px) {
            price = px;
            for (Resting r : new ArrayList<>(book.values())) {
                boolean buy = r.side == OrderSide.BUY;
                boolean hit = r.type == ORDER_TYPE_STOP ? (buy ? px >= r.price : px <= r.price)
                                                        : (buy ? px <= r.price : px >= r.price);
                if (hit) fill(r.id, r.left, r.type == ORDER_TYPE_STOP ? px : r.price);
            }
        }

        void deliver(Random shuffle) {
            for (int guard = 0; !callbacks.isEmpty(); guard++) {
                assertThat(guard).as("callbacks settle").isLessThan(500);
                String next = callbacks.get(shuffle == null ? 0 : shuffle.nextInt(callbacks.size())).getKey();
                for (var c : callbacks) {
                    if (c.getKey().equals(next)) {
                        callbacks.remove(c);
                        c.getValue().run();
                        break;
                    }
                }
            }
        }

        int stops(OrderSide side) { return sum(ORDER_TYPE_STOP, side); }
        int limits(OrderSide side) { return sum(ORDER_TYPE_LIMIT, side); }
        private int sum(int type, OrderSide side) {
            return book.values().stream().filter(r -> r.type == type && r.side == side).mapToInt(r -> r.left).sum();
        }

        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean isConnected() { return true; }
        @Override public void subscribeMarketData(String s, MarketDataListener l) {}
        @Override public void unsubscribeMarketData(String s) {}
        @Override public double getAccountBalance() { return 50_000; }
        @Override public String getName() { return "fake"; }
    }

    final FakeBroker broker;
    long now = T0;
    final AccountState account = new AccountState(50_000);
    final ExecutionEngine exec = new ExecutionEngine(account);
    final List<PositionClosedEvent> closed = new ArrayList<>();
    final List<String> unfilled = new ArrayList<>();
    final List<String> critical = new ArrayList<>();
    final BracketOrderManager brackets;
    final LadderEntryManager ladders;

    LadderHarness(Path store) { this(store, new FakeBroker()); }

    LadderHarness(Path store, FakeBroker broker) {
        this.broker = broker;
        exec.setSimulationEnabled(false);
        EventBus bus = org.mockito.Mockito.mock(EventBus.class);
        org.mockito.Mockito.doAnswer(i -> {
            if (i.getArgument(0) instanceof PositionClosedEvent p) closed.add(p);
            return null;
        }).when(bus).publish(org.mockito.ArgumentMatchers.any());
        brackets = LadderTestAccess.brackets(broker, () -> now);
        brackets.setListener(new LiveBracketListener(account, exec, bus, (s, pnl) -> { }));
        brackets.setPositionQuantityProvider(s -> {
            Position p = account.getPosition(s);
            return p == null ? 0 : Math.abs(p.getQuantity());
        });
        ladders = LadderTestAccess.ladders(broker, brackets, exec,
                new LiveLadderHost(account, exec, bus, (s, p) -> { }, (s, b) -> { },
                        (s, why) -> unfilled.add(why), (s, pnl) -> { }, (s, why) -> critical.add(why)), new com.topstep.trading.execution.OrderStore(store), () -> now);
    }

    /** LONG 3 @ 30004, 2 @ 30000, 1 @ 29996, stop 29982, T1 30030, final 30060. */
    static LadderPlan longPlan() {
        return new LadderPlan(OrderSide.BUY, 29982, 30030, 30060, List.of(new EntryLadder.Rung(30004, 3),
                new EntryLadder.Rung(30000, 2), new EntryLadder.Rung(29996, 1)));
    }

    static StrategySignalEvent signal(LadderPlan p, TradeTier tier) {
        return new StrategySignalEvent(p.isLong() ? StrategySignalEvent.SignalType.LONG_ENTRY
                : StrategySignalEvent.SignalType.SHORT_ENTRY, SYM, p.side(), p.rungs().get(0).price(), p.stop(),
                p.finalTarget(), "test", tier, p.quantity(), 2.0, null, false, Instant.ofEpochMilli(T0));
    }

    void submit(LadderPlan p) { assertThat(ladders.submit(signal(p, TradeTier.TIER_2), p, 90)).isTrue(); }

    /** Market trades at px, then every callback arrives, then the invariant must hold. */
    void trade(double px) { broker.trade(px); settle(); }

    void settle() { broker.deliver(null); check(); }

    /** H3: working stops == position, and engine == broker. */
    void check() {
        int pos = broker.position;
        String state = "position " + pos + " after " + broker.ops;
        assertThat(broker.stops(OrderSide.SELL)).as("sell stops, " + state).isEqualTo(Math.max(0, pos));
        assertThat(broker.stops(OrderSide.BUY)).as("buy stops, " + state).isEqualTo(Math.max(0, -pos));
        Position p = account.getPosition(SYM);
        assertThat(p == null ? 0 : p.getQuantity()).as("engine position, " + state).isEqualTo(pos);
    }

    /** Flat everywhere, nothing resting, and every filled contract booked exactly once. */
    void flatAndBooked() {
        check();
        assertThat(broker.position).as("%s", broker.ops).isZero();
        assertThat(broker.book).as("%s", broker.ops).isEmpty();
        assertThat(account.getRealizedPnL()).as("booked == cash, " + broker.ops)
                .isCloseTo(broker.cash * 2, org.assertj.core.data.Offset.offset(1e-6));
    }

    void passSeconds(int s) { now += s * 1000L; ladders.poll(); settle(); }
}
