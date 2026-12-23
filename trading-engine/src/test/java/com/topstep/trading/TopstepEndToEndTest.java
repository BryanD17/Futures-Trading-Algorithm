package com.topstep.trading;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.connector.FakeTopstepX;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.connector.TopstepConnector;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.Position;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.follower.LeaderEvents;
import com.topstep.trading.strategy.HtfSeriesRegistry;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * config/profiles/practice.properties (with live.strategy=V7, except where a test says otherwise), the real LiveEngineRunner and the real TopstepConnector
 * over HTTP against a stateful fake gateway on 127.0.0.1. The setup comes from the repo's real tape; what the market does
 * afterwards is scripted. Only market data is short-cut (the tape is handed to the connector's listeners).
 */
class TopstepEndToEndTest {

    private static final Instant LIVE_FROM = Instant.parse("2026-09-23T07:50:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONTRACT = "CON.F.US.MNQ.Z26";

    @TempDir Path dir;
    private final Map<String, String> saved = new LinkedHashMap<>();
    private final PrintStream console = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private final TapeClock clock = new TapeClock();
    private final List<GateDecisionEvent> decisions = new CopyOnWriteArrayList<>();
    private final List<StrategySignalEvent> signals = new CopyOnWriteArrayList<>();
    private final List<String> followed = new CopyOnWriteArrayList<>();
    private FakeTopstepX fake;
    private Exchange exchange;
    private TapeConnector connector;
    private LiveEngineRunner runner;

    // ── the fake market ─────────────────────────────────────────────────

    private static final class TapeClock extends Clock {
        volatile Instant now = LIVE_FROM;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return Clock.fixed(now, z); }
        @Override public Instant instant() { return now; }
    }

    /** Order book and position behind the fake HTTP gateway. TopstepX status: 1 open, 2 filled, 3 cancelled. */
    private static final class Exchange {
        static final class Resting {
            long id; int type; int side; int size; int filled; double price; int status = 1; double notional;
            boolean open() { return status == 1; }
        }
        final Map<Long, Resting> orders = new LinkedHashMap<>();
        final List<String> ops = new ArrayList<>();
        int position;
        double average;
        double price;
        double cash;

        synchronized String place(String body) {
            JsonNode n = read(body);
            assertThat(n.path("contractId").asText()).isEqualTo(CONTRACT);
            Resting r = new Resting();
            r.id = 1000 + orders.size();
            r.type = n.path("type").asInt();
            r.side = n.path("side").asInt();
            r.size = n.path("size").asInt();
            r.price = r.type == 4 ? n.path("stopPrice").asDouble() : n.path("limitPrice").asDouble();
            if (r.type == 4 && (r.side == 1 ? r.price >= price : r.price <= price)) {
                ops.add("REJECT STOP " + r.price);
                return "{\"success\":false,\"errorCode\":2,\"errorMessage\":\"stop on the wrong side\"}";
            }
            orders.put(r.id, r);
            ops.add("PLACE " + (r.type == 4 ? "STOP " : r.type == 2 ? "MARKET " : "LIMIT ") + (r.side == 0 ? "BUY " : "SELL ") + r.size + " @ " + r.price);
            if (r.type == 2) fill(r, r.size, price);
            return "{\"orderId\":" + r.id + ",\"success\":true,\"errorCode\":0}";
        }

        synchronized String cancel(String body) {
            Resting r = orders.get(read(body).path("orderId").asLong());
            if (r == null || !r.open()) return "{\"success\":false,\"errorCode\":5,\"errorMessage\":\"not open\"}";
            r.status = 3;
            ops.add("CANCEL " + r.id);
            return "{\"success\":true,\"errorCode\":0}";
        }

        synchronized String search(boolean openOnly) {
            StringBuilder s = new StringBuilder();
            for (Resting r : orders.values()) {
                if (openOnly && !r.open()) continue;
                s.append(s.isEmpty() ? "" : ",").append("{\"id\":").append(r.id).append(",\"contractId\":\"").append(CONTRACT)
                        .append("\",\"status\":").append(r.status).append(",\"type\":").append(r.type).append(",\"side\":").append(r.side)
                        .append(",\"size\":").append(r.size).append(r.type == 4 ? ",\"stopPrice\":" : ",\"limitPrice\":").append(r.price)
                        .append(",\"fillVolume\":").append(r.filled);
                if (r.filled > 0) s.append(",\"filledPrice\":").append(r.notional / r.filled);
                s.append('}');
            }
            return "{\"orders\":[" + s + "],\"success\":true,\"errorCode\":0}";
        }

        synchronized String positions() {
            return "{\"positions\":[" + (position == 0 ? "" : "{\"contractId\":\"" + CONTRACT + "\",\"type\":" + (position > 0 ? 1 : 2)
                    + ",\"size\":" + Math.abs(position) + ",\"averagePrice\":" + average + "}") + "],\"success\":true}";
        }

        private void fill(Resting r, int qty, double px) {
            r.filled += qty;
            r.notional += qty * px;
            if (r.filled == r.size) r.status = 2;
            int signed = r.side == 0 ? qty : -qty;
            if (position == 0 || (position > 0) == (signed > 0)) average = (average * Math.abs(position) + px * qty) / (Math.abs(position) + qty);
            position += signed;
            cash -= signed * px;
            ops.add("FILL " + r.id + " " + qty + " @ " + px);
        }

        /** The market trades at px; {@code most} caps the contracts that trade there. */
        synchronized void trade(double px, int most) {
            price = px;
            for (Resting r : new ArrayList<>(orders.values())) {
                if (!r.open() || most == 0) continue;
                boolean buy = r.side == 0;
                boolean hit = r.type == 4 ? (buy ? px >= r.price : px <= r.price) : (buy ? px <= r.price : px >= r.price);
                if (!hit) continue;
                int q = Math.min(most, r.size - r.filled);
                most -= q;
                fill(r, q, r.type == 4 ? px : r.price);
            }
        }

        /** Contracts still working in orders of this type and side. */
        synchronized int working(int type, int side) {
            return orders.values().stream().filter(r -> r.open() && r.type == type && r.side == side).mapToInt(r -> r.size - r.filled).sum();
        }

        synchronized List<Resting> entries() {
            return orders.values().stream().filter(r -> r.open() && r.type == 1 && r.side == 0).toList();
        }

        synchronized boolean flat() { return position == 0 && orders.values().stream().noneMatch(Resting::open); }

        private static JsonNode read(String s) {
            try {
                return JSON.readTree(s);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** The real connector; only the bars come from the tape instead of History/retrieveBars. */
    private final class TapeConnector extends TopstepConnector {
        final Map<String, MarketDataListener> listeners = new ConcurrentHashMap<>();
        final boolean dailyHistory;

        TapeConnector(boolean dailyHistory) {
            super(fake.url(), "u", "k", "PRAC-V2-123-45678", false);
            this.dailyHistory = dailyHistory;
        }

        @Override public void subscribeMarketData(String symbol, MarketDataListener l) {
            listeners.put(symbol, l);
            for (Candle c : tape(symbol)) if (c.getTimestamp().isBefore(LIVE_FROM)) l.onCandle(c);
            if (!dailyHistory) return;
            // As TopstepConnector.seedHigherTimeframes: hourly bars before the 1m history. Quiet made-up prices.
            List<Candle> h1 = new ArrayList<>();
            double base = symbol.equals("MNQ") ? 30500 : symbol.equals("MES") ? 7000 : 4000;
            for (Instant t = LIVE_FROM.truncatedTo(ChronoUnit.DAYS).minus(40, ChronoUnit.DAYS); t.isBefore(Instant.parse("2026-09-21T00:00:00Z"));
                    t = t.plus(1, ChronoUnit.HOURS)) {
                double p = base + h1.size() * 0.25;
                h1.add(new Candle(symbol, t, p, p + 5, p - 5, p + 1, 100));
            }
            HtfSeriesRegistry.get(symbol).ifPresent(m -> m.seedHigherTimeframe(h1));   // MES is an SMT feed without one
        }

        @Override public void unsubscribeMarketData(String symbol) { listeners.remove(symbol); }
    }

    private static List<Candle> tape(String symbol) {
        List<Candle> out = new ArrayList<>();
        try (InputStream in = TopstepEndToEndTest.class.getResourceAsStream("/tape/real_" + symbol + "_1m.json")) {
            if (in == null) return out;
            for (JsonNode b : JSON.readTree(in)) {
                out.add(new Candle(symbol, OffsetDateTime.parse(b.get("t").asText()).toInstant(), b.get("o").asDouble(), b.get("h").asDouble(),
                        b.get("l").asDouble(), b.get("c").asDouble(), b.get("v").asLong()));
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out;
    }

    // ── set-up ──────────────────────────────────────────────────────────

    @BeforeEach
    void start() throws Exception {
        fake = new FakeTopstepX();
        exchange = new Exchange();
        fake.responses.put("/api/Auth/loginKey", "{\"token\":\"secret-session-token\",\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Account/search", "{\"accounts\":[{\"id\":7,\"name\":\"PRAC-V2-123-45678\",\"canTrade\":true,"
                + "\"simulated\":true,\"balance\":150000.0}],\"success\":true}");
        fake.contractSearch.put("MNQ", "{\"contracts\":[{\"id\":\"" + CONTRACT + "\",\"activeContract\":true}]}");
        fake.handlers.put("/api/Order/place", exchange::place);
        fake.handlers.put("/api/Order/cancel", exchange::cancel);
        fake.handlers.put("/api/Order/search", b -> exchange.search(false));
        fake.handlers.put("/api/Order/searchOpen", b -> exchange.search(true));
        fake.handlers.put("/api/Position/searchOpen", b -> exchange.positions());
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void stop() {
        try {
            EngineFacade.getInstance().stop();
        } finally {
            System.setOut(console);
            fake.close();
            saved.forEach((k, v) -> {
                if (v == null) System.clearProperty(k); else System.setProperty(k, v);
            });
            EngineConfig.reset();
            com.topstep.trading.event.EngineTelemetry.resetForTests();
        }
    }

    private void set(String key, String value) {
        saved.putIfAbsent(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    /** @param practiceProfile false = every key at its default
     *  @param data the gamma file, the news file and the daily history exist */
    private void boot(boolean practiceProfile, boolean data) throws Exception {
        if (practiceProfile) set("live.strategy", "V7");
        bootAsConfigured(practiceProfile, data);
    }

    private void bootAsConfigured(boolean practiceProfile, boolean data) throws Exception {
        if (practiceProfile) set("engine.props", Path.of("../config/profiles/practice.properties").toString());
        set("gex.file", dir.resolve("gex.json").toString());
        set("news.calendarFile", dir.resolve("news.csv").toString());
        set("ote.stats.file", dir.resolve("ote").toString());
        set("profile.sim.file", dir.resolve("profiles").toString());
        if (data) {
            Files.writeString(dir.resolve("gex.json"), "{\"version\":1,\"snapshots\":[{\"asOf\":\"2026-09-22T20:00:00Z\",\"underlying\":\"NDX\","
                    + "\"spot\":30000,\"futuresPrice\":30000,\"netGex\":1.0,\"callWall\":32000,\"putWall\":29000,\"flip\":29500}]}");
            Files.writeString(dir.resolve("news.csv"), "date,time,name,currency,impact,category,forecast,actual,previous,unit\n"
                    + "2026-09-22,08:30,Producer Price Index,USD,HIGH,INFLATION,0.3,0.3,0.2,%\n"
                    + "2026-09-23,08:30,Consumer Price Index,USD,HIGH,INFLATION,0.3,,0.2,%\n");
        }
        EngineConfig.reset();
        assertThat(LiveTradingDisabledException.isLiveEnabled()).isEqualTo(practiceProfile);
        connector = new TapeConnector(data);
        runner = new LiveEngineRunner(50_000, ScalpConfig.activeRiskLimits(), connector, clock, dir.resolve("orders.txt"));
        if (practiceProfile) runner.setFollowerForTest(new Recorder());   // otherwise what follower.* says: nothing
        runner.getEventBusForTest().subscribe(GateDecisionEvent.class, decisions::add);
        runner.getEventBusForTest().subscribe(StrategySignalEvent.class, signals::add);
        Thread t = new Thread(runner::start, "e2e-live");
        t.setDaemon(true);
        t.start();
        await("engine running", () -> runner.isRunning() || runner.getStartFailure() != null);
        assertThat(runner.getStartFailure()).isNull();
    }

    /** Live bars from the tape until the engine sends its first order. */
    private void tapeUntilAnOrderRests() throws Exception { tapeUntil(() -> !exchange.entries().isEmpty()); }

    private void tapeUntil(BooleanSupplier done) throws Exception {
        Candle gold = new Candle("MGC", LIVE_FROM, 4000, 4001, 3999, 4000, 10);
        connector.listeners.get("MGC").onCandle(gold);
        List<Candle> mes = tape("MES").stream().filter(c -> !c.getTimestamp().isBefore(LIVE_FROM)).toList();
        int k = 0;
        for (Candle c : tape("MNQ")) {
            if (c.getTimestamp().isBefore(LIVE_FROM)) continue;
            clock.now = c.getTimestamp().plusSeconds(61);
            exchange.price = c.getClose();
            while (k < mes.size() && !mes.get(k).getTimestamp().isAfter(c.getTimestamp())) connector.listeners.get("MES").onCandle(mes.get(k++));
            connector.listeners.get("MNQ").onCandle(c);
            runner.getEventBusForTest().awaitIdle(20_000);
            if (done.getAsBoolean()) return;
            if (c.getTimestamp().isAfter(LIVE_FROM.plus(6, ChronoUnit.HOURS))) break;
        }
        throw new AssertionError("no order; decisions " + decisions.stream().map(d -> d.getCandleTime() + " " + d.getGate() + " " + d.getReason()).toList());
    }

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        for (long end = System.nanoTime() + 40_000_000_000L; !done.getAsBoolean(); Thread.sleep(20)) {
            if (System.nanoTime() > end) throw new AssertionError("timed out: " + what);
        }
    }

    private int enginePosition() {
        Position p = runner.getAccountState().getPosition("MNQ");
        return p == null ? 0 : p.getQuantity();
    }

    /** The market trades, the engine notices (it polls every 2 s), and then H3 must hold: working stops == position. */
    private void trade(double px, int most, int expected) throws Exception {
        exchange.trade(px, most);
        assertThat(exchange.position).as("%s", exchange.ops).isEqualTo(expected);
        settled(expected);
    }

    private void settled(int expected) throws Exception {
        try {
            await("settled", () -> enginePosition() == expected && exchange.position == expected && exchange.working(4, 1) == expected);
        } catch (AssertionError e) {
            throw new AssertionError("wanted " + expected + ", engine " + enginePosition() + ", broker " + exchange.position + ", stops "
                    + exchange.working(4, 1) + ": " + exchange.ops, e);
        }
        assertThat(exchange.working(4, 0)).as("no buy stops").isZero();
    }

    private String advisorLine() {
        return decisions.stream().filter(d -> d.getGate().equals("ADVISOR")).map(GateDecisionEvent::getReason).findFirst().orElse("");
    }

    private final class Recorder implements LeaderEvents {
        @Override public void onFill(String s, boolean isLong, int q, int net, double px, double stop, double target, Instant at) {
            assertThat(stop).isPositive();
            assertThat(target).isGreaterThan(px);
            followed.add("FILL " + q + "/" + net);
        }
        @Override public void onStopChanged(String s, double stop) { followed.add("STOP"); }
        @Override public void onReduced(String s, int net) { followed.add("REDUCED " + net); }
        @Override public void onClosed(String s, String why) { followed.add("CLOSED " + why); }
        @Override public void onFlattenAll(String why) { followed.add("FLATTEN"); }
        @Override public void onKillSwitch(String why) { followed.add("KILL"); }
        @Override public void onLeaderSynced(Map<String, Integer> m) { followed.add("SYNCED " + m); }
        @Override public void shutdown() { followed.add("SHUTDOWN"); }
    }

    // ── scenarios ───────────────────────────────────────────────────────

    @Test
    void practiceProfileWithAllDataFillsInPartsPausesForNewsAndLeavesAtItsTargets() throws Exception {
        boot(true, true);
        String boot = log.toString(StandardCharsets.UTF_8);
        String summary = boot.substring(boot.indexOf("V7 BOOT SUMMARY"));
        console.println(summary.substring(0, summary.indexOf("=====\n", 80)));
        assertThat(summary).contains("PRAC****678", "practice account: YES", "ladder 3-2-1", "calendar loaded, next: Consumer Price Index",
                "MNQ levels from 2026-09-22T20:00:00Z", "follower   OFF").doesNotContain("PRAC-V2-123-45678", "MISSING MNQ");

        tapeUntilAnOrderRests();
        List<Exchange.Resting> rungs = exchange.entries();
        assertThat(rungs.size()).as("%s", exchange.ops).isGreaterThan(1);
        int total = rungs.stream().mapToInt(r -> r.size).sum();
        Exchange.Resting first = rungs.stream().max(java.util.Comparator.comparingDouble(r -> r.price)).orElseThrow();
        // Every advisor of the chain is in the decision log, each with data except order flow (the fake has no trade stream).
        for (String name : List.of("news", "trend", "orderflow", "gex")) assertThat(advisorLine()).contains("| " + name + ": ");
        assertThat(advisorLine()).contains("no or stale order flow", "positive gamma").doesNotContain("warm-up", "no gamma data", "no usable");

        trade(first.price, 1, 1);                        // one contract of the first rung
        trade(first.price, first.size - 1, first.size);  // the rest of it
        assertThat(exchange.working(1, 0)).as("deeper rungs still rest").isEqualTo(total - first.size).isPositive();

        clock.now = Instant.parse("2026-09-23T12:25:30Z");   // 4.5 minutes before CPI
        await("news pause cancels the resting rungs", () -> exchange.working(1, 0) == 0);
        settled(first.size);

        double t1 = signals.get(signals.size() - 1).getSnapshot().target1();
        double last = signals.get(signals.size() - 1).getTargetPrice();
        int runners = t1 == last ? 0 : first.size / 2;
        trade(t1, 100, runners);
        if (runners > 0) trade(last, 100, 0);
        await("flat", exchange::flat);
        assertThat(runner.getAccountState().getRealizedPnL()).isCloseTo(exchange.cash * 2, org.assertj.core.data.Offset.offset(1e-6));
        await("follower told", () -> followed.contains("CLOSED target"));
        assertThat(followed).startsWith("SYNCED {}", "FILL 1/1").anyMatch(f -> f.startsWith("REDUCED"));
        assertThat(log.toString(StandardCharsets.UTF_8)).doesNotContain("secret-session-token");
    }

    @Test
    void theShippedProfileTradesARealV7SetupAtTheCombinedSize() throws Exception {
        bootAsConfigured(true, true);
        assertThat(log.toString(StandardCharsets.UTF_8)).contains("practice account: YES", "strategy   COMBINED (model 1", "phase EVAL",
                "limits +$1550 / -$1000", "at most 5 MNQ and $550 risk a trade");
        tapeUntilAnOrderRests();
        StrategySignalEvent s = signals.get(signals.size() - 1);
        int contracts = (int) Math.min(5, Math.floor(550 / (2 * Math.abs(s.getEntryPrice() - s.getStopPrice()))));
        assertThat(exchange.entries()).as("one limit, no ladder").hasSize(1).allMatch(r -> r.size == contracts && r.price == s.getEntryPrice());
        trade(s.getEntryPrice(), 100, contracts);
        assertThat(exchange.orders.values()).anyMatch(r -> r.open() && r.type == 4 && r.price == s.getStopPrice());
        trade(s.getStopPrice(), 100, 0);
        await("flat", exchange::flat);
        double pnl = runner.getAccountState().getRealizedPnL();
        assertThat(pnl).isBetween(-550.0, -1.0).isCloseTo(exchange.cash * 2, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(Files.readString(dir.resolve("combined.state"))).contains("owner=V7", "phaseProfit=" + pnl);
    }

    @Test
    void underMomentumTheShippedProfileOnlyLogsV7() throws Exception {
        set("live.strategy", "MOMENTUM");
        bootAsConfigured(true, true);
        assertThat(fake.count("/api/History/retrieveBars")).as("30-minute history asked for, none served").isPositive();
        assertThat(log.toString(StandardCharsets.UTF_8)).contains("strategy   MOMENTUM (1 MNQ", "/14 days of history) MISSING HISTORY",
                "!! NO TRADES");
        tapeUntil(() -> decisions.stream().anyMatch(d -> d.getGate().equals("SHADOW")));
        assertThat(signals).isNotEmpty();
        assertThat(exchange.ops).isEmpty();
    }

    @Test
    void withoutAnyDataFileTheSetupStillTradesAndStopsOut() throws Exception {
        boot(true, false);
        assertThat(log.toString(StandardCharsets.UTF_8)).contains("!! DATA MISSING for news, trend, gex");
        tapeUntilAnOrderRests();
        int total = exchange.working(1, 0);
        assertThat(advisorLine()).contains("no usable news calendar", "warm-up", "no or stale order flow", "no gamma data");
        double stop = signals.get(signals.size() - 1).getStopPrice();
        trade(exchange.entries().stream().mapToDouble(r -> r.price).min().orElseThrow(), 100, total);
        trade(stop, 100, 0);
        await("flat", exchange::flat);
        assertThat(runner.getAccountState().getRealizedPnL()).isNegative().isCloseTo(exchange.cash * 2, org.assertj.core.data.Offset.offset(1e-6));
        await("follower told", () -> followed.contains("CLOSED stop"));
    }

    @Test
    void flattenWhilePartlyFilledLeavesNothingBehind() throws Exception {
        boot(true, true);
        tapeUntilAnOrderRests();
        trade(exchange.entries().stream().mapToDouble(r -> r.price).max().orElseThrow(), 2, 2);
        runner.flattenAllPositions("test");
        await("flat", exchange::flat);
        settled(0);
        assertThat(followed).contains("FILL 2/2", "FLATTEN");
        EngineFacade.getInstance().stop();
        assertThat(followed).contains("KILL").endsWith("SHUTDOWN");
        assertThat(exchange.flat()).isTrue();
    }

    @Test
    void withEveryV7KeyAtItsDefaultTheSameTapeSendsOneLimitAndNoV7LayerActs() throws Exception {
        boot(false, true);
        tapeUntilAnOrderRests();
        assertThat(exchange.entries()).hasSize(1);
        StrategySignalEvent s = signals.get(signals.size() - 1);
        assertThat(exchange.entries().get(0).price).isEqualTo(s.getEntryPrice());
        assertThat(advisorLine()).isEmpty();
        assertThat(log.toString(StandardCharsets.UTF_8)).contains("one limit order (ladder OFF)", "orderflow  OFF", "follower   OFF")
                .doesNotContain("DATA MISSING");
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().startsWith("lucid-follower") || t.getName().equals("orderflow-stream"));
        trade(s.getEntryPrice(), 100, exchange.entries().get(0).size);
        trade(s.getStopPrice(), 100, 0);
        await("flat", exchange::flat);
    }
}
