package com.topstep.trading.orderflow;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static com.topstep.trading.orderflow.FakeHub.RS;
import static com.topstep.trading.orderflow.MarketHubStream.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Talks only to a server on 127.0.0.1. */
class MarketHubStreamTest {
    private static final String TOKEN = "fake+jwt";
    private static final Instant START = Instant.parse("2026-09-28T14:00:00Z");
    private static final Instant NOW = START.plusSeconds(700);
    private static final String MNQ = "CON.F.US.MNQ.Z26";
    private static final String MES = "CON.F.US.MES.Z26";
    private static final MarketHubStream.Timing FAST = new MarketHubStream.Timing(Duration.ofSeconds(5), Duration.ofSeconds(5),
            Duration.ofMillis(100), Duration.ofMillis(20), Duration.ofMillis(100), Duration.ofMillis(600), Duration.ofMillis(150));

    private final Map<String, OrderFlowTracker> trackers = new ConcurrentHashMap<>();
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent e) {
            logs.add(e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy())));
        }
    };
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private Level level;
    private volatile String token = TOKEN;
    private volatile String renewed;   // what a new login returns; null = the same token again
    private final java.util.concurrent.atomic.AtomicInteger renewals = new java.util.concurrent.atomic.AtomicInteger();
    private FakeHub hub;
    private MarketHubStream stream;

    @BeforeEach
    void setUp() throws Exception {
        level = root.getLevel();
        root.setLevel(Level.DEBUG);
        appender.start();
        root.addAppender(appender);
        hub = new FakeHub();
    }

    /** Runs after every scenario: nothing that was logged may hold the token. */
    @AfterEach
    void tearDown() throws Exception {
        if (stream != null) stream.close();
        hub.close();
        root.detachAppender(appender);
        root.setLevel(level);
        assertThat(logs).noneMatch(l -> l.contains("fake+jwt") || l.contains("fake%2Bjwt") || l.contains("fake2") || l.contains("fake3") || l.contains("access_token"));
    }

    private void start(MarketHubStream.Timing timing, Map<String, Callable<String>> contracts) {
        stream = new MarketHubStream(hub::url, () -> token, () -> { renewals.incrementAndGet(); return renewed == null ? token : (token = renewed); }, contracts,
                s -> trackers.computeIfAbsent(s, x -> new OrderFlowTracker(1000)), timing, Clock.fixed(START, ZoneOffset.UTC));
        stream.start();
    }

    private void start() { start(FAST, Map.of("MNQ", () -> MNQ)); }

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        for (long end = System.nanoTime() + 10_000_000_000L; !done.getAsBoolean(); Thread.sleep(5)) {
            if (System.nanoTime() > end) throw new AssertionError("timed out: " + what);
        }
    }

    private static String trade(int type, int volume) {
        return "{\"symbolId\":\"F.US.MNQ\",\"price\":25000.25,\"timestamp\":\"2026-09-28T14:11:30.5+00:00\",\"type\":" + type + ",\"volume\":" + volume + "}";
    }

    private static String event(String contract, String data) {
        return "{\"type\":1,\"target\":\"GatewayTrade\",\"arguments\":[\"" + contract + "\"," + data + "]}" + RS;
    }

    private long volume(String symbol) {
        OrderFlowTracker t = trackers.computeIfAbsent(symbol, x -> new OrderFlowTracker(1000));
        return t.read(NOW, Duration.ofSeconds(60), true, 1, 0).map(OrderFlowSnapshot::volume).orElse(-1L);
    }

    @Test
    void subscribesAndRoutesTradesByContract() throws Exception {
        start(FAST, Map.of("MNQ", () -> MNQ, "MES", () -> MES));
        var c = hub.next();
        assertThat(c.requestLine).isEqualTo("GET /hubs/market?access_token=fake%2Bjwt HTTP/1.1");
        assertThat(c.accept(2)).allMatch(s -> s.contains("\"target\":\"SubscribeContractTrades\""))
                .anyMatch(s -> s.contains("[\"" + MNQ + "\"]")).anyMatch(s -> s.contains("[\"" + MES + "\"]"));
        await("live", () -> stream.state() == LIVE);
        c.send(event(MNQ, "[" + trade(0, 5) + "," + trade(1, 2) + "," + trade(9, 1) + "]")
                + "{\"type\":6}" + RS + event(MES, trade(1, 4)) + event("CON.F.US.OTHER.Z26", trade(0, 99)));
        await("trades", () -> volume("MES") == 4);
        var mnq = trackers.get("MNQ").read(NOW, Duration.ofSeconds(60), true, 1, 0).orElseThrow();
        assertThat(mnq.volume()).isEqualTo(8);
        assertThat(mnq.delta()).isEqualTo(3);
    }

    @Test
    void reassemblesARecordSplitOverFramesAndMessages() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        String e = event(MNQ, "[" + trade(0, 7) + "]");
        c.frame(false, 1, e.substring(0, 10));
        c.frame(true, 0, e.substring(10, 40));       // same message, second fragment
        c.send(e.substring(40, 60));                 // the record goes on in a new message
        c.send(e.substring(60) + event(MNQ, trade(0, 1)).substring(0, 5));
        await("trade", () -> volume("MNQ") == 7);
    }

    @Test
    void pingsTheServer() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        assertThat(c.take()).isEqualTo("{\"type\":6}");
    }

    @Test
    void dropMakesDataStaleThenReconnectsWithAFreshTokenAndResubscribes() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        c.send(event(MNQ, trade(0, 5)));
        await("trade", () -> volume("MNQ") == 5);
        token = "fake2";
        c.drop();
        var again = hub.next();
        assertThat(volume("MNQ")).isEqualTo(-1);
        assertThat(again.requestLine).contains("=fake2 ");
        assertThat(again.accept(1)[0]).contains("SubscribeContractTrades");
        again.send(event(MNQ, trade(1, 3)));
        await("only new trades", () -> volume("MNQ") == 3);
    }

    @Test
    void silentConnectionIsGivenUp() throws Exception {
        start(new MarketHubStream.Timing(Duration.ofSeconds(5), Duration.ofMillis(300), Duration.ofMillis(100),
                Duration.ofMillis(20), Duration.ofMillis(100), Duration.ofMillis(600), Duration.ofMinutes(5)), Map.of("MNQ", () -> MNQ));
        hub.next().accept(1);
        hub.next();
        assertThat(logs).anyMatch(l -> l.contains("silent for"));
    }

    @Test
    void replacedSessionStopsAndDoesNotFightBack() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        await("live", () -> stream.state() == LIVE);
        c.send("{\"type\":1,\"target\":\"GatewayMarketDataReplaced\",\"arguments\":[]}" + RS);
        await("replaced", () -> stream.state() == REPLACED);
        assertThat(trackers.get("MNQ").isDown()).isTrue();
        assertThat(hub.quietFor(400)).isTrue();
        await("said again while it stays off", () -> logs.stream().filter(l -> l.contains("ORDER FLOW IS OFF")).count() >= 3);
        stream.start();
        c = hub.next();
        c.take();
        c.send("{}" + RS);
        c.take();
        c.send("{\"type\":3,\"invocationId\":\"0\",\"result\":4}" + RS);
        await("replaced again", () -> stream.state() == REPLACED);
    }

    @Test
    void revokedTokenIsNotUsedAgain() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        c.send("{\"type\":1,\"target\":\"GatewayLogout\",\"arguments\":[]}" + RS);
        assertThat(hub.quietFor(400)).isTrue();
        token = "fake3";
        assertThat(hub.next().requestLine).contains("=fake3 ");
    }

    @Test
    void expiredOrRevokedTokenIsRenewedByOneNewLogin() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        c.drop();
        c = hub.next();
        assertThat(renewals).as("a lost connection is no reason to log in again").hasValue(0);
        c.accept(1);
        renewed = "fake2";
        c.send("{\"type\":1,\"target\":\"GatewayLogout\",\"arguments\":[]}" + RS);
        assertThat((c = hub.next()).requestLine).contains("=fake2 ");
        renewed = "fake3";
        hub.refuseWith = "401 Unauthorized";
        c.drop();
        hub.next();
        hub.refuseWith = null;
        String line;
        do line = hub.next().requestLine; while (line.contains("=fake2 "));
        assertThat(line).contains("=fake3 ");
    }

    @Test
    void refusalsBackOffAndServerTextIsScrubbed() throws Exception {
        hub.refuseWith = "429 Too Many Requests";
        start();
        hub.next();
        assertThat(hub.quietFor(400)).as("429 waits longer than the normal backoff").isTrue();
        hub.refuseWith = null;
        var c = hub.next();
        c.take();
        c.send("{\"error\":\"bad token " + TOKEN + "\"}" + RS);
        await("logged", () -> logs.stream().anyMatch(l -> l.contains("bad token ***")));
        assertThat(logs).anyMatch(l -> l.contains("HTTP 429"));
    }

    @Test
    void unreadableTradeStartsTheDataOver() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        c.send(event(MNQ, trade(0, 5)));
        await("trade", () -> volume("MNQ") == 5);
        c.send(event(MNQ, "{\"price\":\"?\"}") + event(MNQ, trade(0, 2)));
        await("restarted", () -> volume("MNQ") == 2);
    }

    private void aggressorSample(FakeHub.Connection c, boolean buyersOnUpticks) throws Exception {
        for (int i = 0, sent = 0; sent <= MarketHubStream.AGGRESSOR_SAMPLE; i++) {
            StringBuilder batch = new StringBuilder("[");
            for (int k = 0; k < 200; k++, sent++) {
                boolean up = sent % 2 == 0;
                batch.append(k == 0 ? "" : ",").append("{\"price\":").append(up ? 25000.5 : 25000.25)
                        .append(",\"timestamp\":\"").append(START.plusMillis(sent + 1)).append("\",\"type\":")
                        .append(up == buyersOnUpticks ? 0 : 1).append(",\"volume\":1}");
            }
            c.send(event(MNQ, batch.append("]").toString()));
        }
    }

    @Test
    void reportsWhetherTypeBehavesLikeTheAggressor() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        aggressorSample(c, true);
        await("confirmed", () -> logs.stream().anyMatch(l -> l.contains("aggressor check MNQ: 'type' matched the tick rule on 100%")));
        c.drop();
        c = hub.next();
        c.accept(1);
        aggressorSample(c, false);
        await("inverted", () -> logs.stream().anyMatch(l -> l.contains("only 0%") && l.contains("INVERTED")));
    }

    @Test
    void closeEndsTheConnection() throws Exception {
        start();
        var c = hub.next();
        c.accept(1);
        stream.close();
        await("closed", () -> c.received.contains("<closed>"));
        assertThat(hub.quietFor(200)).isTrue();
        assertThat(stream.state()).isEqualTo(STOPPED);
    }

    @Test
    void theTokenIsNeverSentUnencryptedToAnotherMachine() {
        assertThat(MarketHubStream.target("https://rtc.topstepx.com/hubs/market", "a b").toString())
                .isEqualTo("wss://rtc.topstepx.com/hubs/market?access_token=a+b");
        assertThatThrownBy(() -> MarketHubStream.target("http://example.com/hubs/market", TOKEN))
                .hasMessage("market hub url must be https");
    }

    @Test
    void offModeOpensNothing() throws Exception {
        MarketHubStream.startIfEnabled("https://127.0.0.1:1/hubs/market", () -> { throw new AssertionError("asked for a token"); }, () -> null, Map.of("MNQ", () -> MNQ)).close();
    }
}
