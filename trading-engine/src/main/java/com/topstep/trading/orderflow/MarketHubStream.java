package com.topstep.trading.orderflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SignalAdvisor;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.orderflow.TradePrint.Aggressor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Trades from the TopstepX market hub into {@link OrderFlowTracker}s: a minimal SignalR
 * JSON-protocol client over the JDK WebSocket. Read-only market data; it cannot send orders.
 * Protocol facts and their sources are in docs/v7/ORDER_FLOW.md.
 *
 * <p>Any doubt about completeness (drop, silence, unreadable trade, replaced session) marks
 * the trackers down, so the advisor passes until the data is whole again.
 *
 * <p>The access token travels in the URL query, so neither the URL nor an exception (which
 * may quote it) is ever logged; only exception class names and scrubbed server text are.
 */
public final class MarketHubStream implements AutoCloseable {

    public enum State { STOPPED, CONNECTING, LIVE, RETRYING, REPLACED }

    /** {@code serverTimeout} and {@code ping} are the SignalR defaults; {@code tooMany} follows HTTP 429. */
    record Timing(Duration connect, Duration serverTimeout, Duration ping, Duration backoffMin, Duration backoffMax, Duration tooMany,
                  Duration replacedReminder) {
        static final Timing DEFAULT = new Timing(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(15),
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofMinutes(5));
    }

    private static final Logger log = LoggerFactory.getLogger(MarketHubStream.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final char RECORD_SEPARATOR = 0x1e;
    private static final int MAX_BUFFER = 8 * 1024 * 1024;
    private static final int MARKET_DATA_SESSION_REPLACED = 4;
    private static final String REPLACED_MESSAGE = "ORDER FLOW IS OFF: another TopstepX API session (a second engine, script or tool "
            + "logged in with this account) took over the market data. Close the other program, then restart this engine. "
            + "Until then every setup passes the order-flow advisor unchanged";
    /** Price-changing trades compared with the tick rule before the aggressor check is reported. */
    static final int AGGRESSOR_SAMPLE = 2000;

    private final Callable<String> url;
    private final Callable<String> token;
    private final Callable<String> renew;
    private final Map<String, Callable<String>> contracts;
    private final Function<String, OrderFlowTracker> trackers;
    private final Timing timing;
    private final Clock clock;
    private final HttpClient http;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "orderflow-stream");
        t.setDaemon(true);
        return t;
    });

    // guarded by this
    private Session current;
    private State state = State.STOPPED;
    private boolean closed;
    private int failures;
    private String revokedToken;
    private long replacedSaid;

    /**
     * @param url       market hub address
     * @param token     current session token, asked for at every (re)connect
     * @param renew     logs in again; asked only when the server refused or revoked the current token
     * @param contracts engine symbol to contract id (CON.F.US...), asked for at every (re)connect
     */
    MarketHubStream(Callable<String> url, Callable<String> token, Callable<String> renew, Map<String, Callable<String>> contracts,
                    Function<String, OrderFlowTracker> trackers, Timing timing, Clock clock) {
        if (contracts.isEmpty()) throw new IllegalArgumentException("no contracts");
        this.url = url;
        this.token = token;
        this.renew = renew;
        this.contracts = Map.copyOf(contracts);
        this.trackers = trackers;
        this.timing = timing;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(timing.connect()).build();
        long tick = Math.max(1, timing.ping().toMillis() / 5);
        worker.scheduleWithFixedDelay(this::watch, tick, tick, TimeUnit.MILLISECONDS);
    }

    /** The runner hook: a started stream, or a no-op when {@code advisor.orderflow.mode} is OFF (no connection at all). */
    public static AutoCloseable startIfEnabled(String url, Callable<String> token, Callable<String> renew,
                                               Map<String, Callable<String>> contracts) {
        if (AdvisorChain.configuredMode("orderflow") == SignalAdvisor.Mode.OFF || contracts.isEmpty()) return () -> {};
        MarketHubStream stream = new MarketHubStream(() -> url, token, renew, contracts, OrderFlowTrackers::forSymbol,
                Timing.DEFAULT, Clock.systemUTC());
        stream.start();
        return stream;
    }

    /** Connect in the background. Also the way back after {@link State#REPLACED}. */
    public synchronized void start() {
        if (closed || (state != State.STOPPED && state != State.REPLACED)) return;
        failures = 0;
        connectAfter(Duration.ZERO);
    }

    public synchronized State state() { return state; }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        drop(State.STOPPED);
        worker.shutdownNow();
        http.shutdownNow();
    }

    private synchronized void connectAfter(Duration delay) {
        if (closed) return;
        state = failures == 0 ? State.CONNECTING : State.RETRYING;
        worker.schedule(this::connect, delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void connect() {
        Session session = null;
        try {
            // suppliers may do network I/O: worker thread only, never under the lock
            String t = token.call();
            boolean revoked = isRevoked(t);
            if (revoked) {
                t = renew.call();
                revoked = isRevoked(t);
            }
            if (t == null || t.isBlank() || revoked) {
                fail(null, revoked ? "waiting for a new session token" : "no session token yet", Duration.ZERO);
                return;
            }
            Map<String, String> byContract = new HashMap<>();
            for (var e : contracts.entrySet()) {
                String id = e.getValue().call();
                if (id == null || id.isBlank()) throw new IllegalStateException();
                byContract.put(id, e.getKey());
            }
            URI target = target(url.call(), t);
            session = new Session(t, byContract);
            synchronized (this) {
                if (closed || current != null) return;
                current = session;
            }
            Session opening = session;
            http.newWebSocketBuilder().connectTimeout(timing.connect()).buildAsync(target, session)
                    .whenComplete((ws, error) -> {
                        if (error != null) refused(opening, error);
                    });
        } catch (Exception e) {
            fail(session, "cannot connect (" + e.getClass().getSimpleName() + ")", Duration.ZERO);
        }
    }

    private synchronized boolean isRevoked(String t) { return t != null && t.equals(revokedToken); }

    /** The token is only ever sent encrypted; plain ws is for a test server on this machine. */
    static URI target(String base, String token) {
        URI u = URI.create(base);
        String scheme = switch (String.valueOf(u.getScheme())) {
            case "https", "wss" -> "wss";
            case "http", "ws" -> "ws";
            default -> "";
        };
        boolean local = "localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost());
        if (u.getHost() == null || !(scheme.equals("wss") || (scheme.equals("ws") && local))) {
            throw new IllegalArgumentException("market hub url must be https");
        }
        return URI.create(scheme + "://" + u.getRawAuthority() + u.getRawPath()
                + "?access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
    }

    private void refused(Session s, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof WebSocketHandshakeException h && h.getResponse() != null) {
            int status = h.getResponse().statusCode();
            if (status == 401) {   // expired: log in again before the next try
                synchronized (this) {
                    if (s == current) revokedToken = s.token;
                }
            }
            fail(s, "refused with HTTP " + status, status == 429 ? timing.tooMany() : Duration.ZERO);
        } else {
            fail(s, "connection failed (" + cause.getClass().getSimpleName() + ")", Duration.ZERO);
        }
    }

    /** End this connection (if it is still the current one) and try again later. */
    private synchronized void fail(Session s, String why, Duration atLeast) {
        if (closed || s != current) return;
        // a connection that lasted was healthy: start the backoff over
        if (s != null && s.liveFor(timing.backoffMax())) failures = 0;
        drop(State.RETRYING);
        long base = Math.min(timing.backoffMax().toMillis(), timing.backoffMin().toMillis() << Math.min(failures, 16));
        long wait = Math.max(atLeast.toMillis(), base) + ThreadLocalRandom.current().nextLong(base / 4 + 1);
        failures++;
        log.warn("[orderflow] market hub: {}; retry in {} ms, order flow passes until then", why, wait);
        connectAfter(Duration.ofMillis(wait));
    }

    /** Another program took the market data. Reconnecting would take it back and start a tug of war, so stop. */
    private synchronized void replaced(Session s) {
        if (closed || s != current) return;
        drop(State.REPLACED);
        replacedSaid = System.nanoTime();
        EngineTelemetry.error("MarketHubStream.replaced", REPLACED_MESSAGE);
    }

    private synchronized void drop(State to) {
        Session old = current;
        current = null;
        state = to;
        contracts.keySet().forEach(symbol -> trackers.apply(symbol).gap());
        if (old != null) old.abort();
    }

    private void watch() {
        try {
            Session s;
            synchronized (this) {
                s = current;
                // nothing brings the stream back by itself, so keep saying it
                if (state == State.REPLACED && System.nanoTime() - replacedSaid >= timing.replacedReminder().toNanos()) {
                    replacedSaid = System.nanoTime();
                    EngineTelemetry.error("MarketHubStream.replaced", REPLACED_MESSAGE);
                }
            }
            if (s != null) s.watch();
        } catch (RuntimeException e) {
            EngineTelemetry.error("MarketHubStream.watch", e.getClass().getSimpleName());
        }
    }

    /** One WebSocket connection. Listener callbacks arrive one at a time. */
    private final class Session implements WebSocket.Listener {
        private final String token;
        private final Map<String, String> symbolByContract;
        private final List<String> subscriptions;
        private final StringBuilder buffer = new StringBuilder();
        private final long created = System.nanoTime();
        private volatile long lastReceived = created;
        private volatile long lastPing = created;
        private volatile long liveSince;
        private volatile boolean live;
        private volatile WebSocket socket;
        private boolean shaken;
        private int answered;
        private int accepted;
        private boolean badTradeLogged;
        private final Map<String, TickCheck> tickChecks = new HashMap<>();
        private CompletableFuture<?> sends = CompletableFuture.completedFuture(null);

        Session(String token, Map<String, String> symbolByContract) {
            this.token = token;
            this.symbolByContract = symbolByContract;
            this.subscriptions = new ArrayList<>(symbolByContract.keySet());
        }

        boolean liveFor(Duration d) { return live && System.nanoTime() - liveSince >= d.toNanos(); }

        private boolean isCurrent() {
            synchronized (MarketHubStream.this) {
                return current == this;
            }
        }

        void abort() {
            WebSocket ws = socket;
            if (ws != null) ws.abort();
        }

        void watch() {
            long now = System.nanoTime();
            if (now - lastReceived > timing.serverTimeout().toNanos()) {
                fail(this, "silent for " + timing.serverTimeout().toMillis() + " ms", Duration.ZERO);
            } else if (!live && now - created > timing.connect().toNanos() + timing.serverTimeout().toNanos()) {
                fail(this, "subscription not confirmed", Duration.ZERO);
            } else if (live && now - lastPing > timing.ping().toNanos()) {
                lastPing = now;
                send("{\"type\":6}");
            }
        }

        /** The JDK allows one outstanding send, so they are chained. */
        private synchronized void send(String json) {
            WebSocket ws = socket;
            sends = sends.thenCompose(x -> ws.sendText(json + RECORD_SEPARATOR, true));
            sends.whenComplete((x, e) -> {
                if (e != null) fail(this, "send failed", Duration.ZERO);
            });
        }

        @Override
        public void onOpen(WebSocket ws) {
            socket = ws;
            if (!isCurrent()) {   // closed while connecting
                ws.abort();
                return;
            }
            lastReceived = System.nanoTime();
            send("{\"protocol\":\"json\",\"version\":1}");
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            lastReceived = System.nanoTime();
            buffer.append(data);
            try {
                int from = 0;
                for (int i; isCurrent() && (i = buffer.indexOf(String.valueOf(RECORD_SEPARATOR), from)) >= 0; from = i + 1) {
                    record(JSON.readTree(buffer.substring(from, i)));
                }
                buffer.delete(0, from);
                if (buffer.length() > MAX_BUFFER) fail(this, "oversized message", Duration.ZERO);
            } catch (Exception e) {
                fail(this, "unreadable message (" + e.getClass().getSimpleName() + ")", Duration.ZERO);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket ws, java.nio.ByteBuffer message) {
            lastReceived = System.nanoTime();
            ws.request(1);
            return null;   // the JDK answers with a pong itself
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            fail(this, "closed by the server, code " + code, Duration.ZERO);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            fail(this, "connection lost (" + error.getClass().getSimpleName() + ")", Duration.ZERO);
        }

        private void record(JsonNode m) {
            if (!shaken) {
                if (m.hasNonNull("error")) {
                    fail(this, "handshake rejected: " + scrub(m.get("error").asText()), Duration.ZERO);
                    return;
                }
                shaken = true;
                for (int i = 0; i < subscriptions.size(); i++) {
                    send(JSON.createObjectNode().put("type", 1).put("invocationId", String.valueOf(i))
                            .put("target", "SubscribeContractTrades")
                            .set("arguments", JSON.createArrayNode().add(subscriptions.get(i))).toString());
                }
                return;
            }
            switch (m.path("type").asInt()) {
                case 1 -> invocation(m.path("target").asText(), m.path("arguments"));
                case 3 -> subscribed(m);
                case 7 -> fail(this, "server closed the hub: " + scrub(m.path("error").asText("")),
                        m.path("allowReconnect").asBoolean(false) ? Duration.ZERO : timing.backoffMax());
                default -> { }   // 6 = ping; the rest is not used here
            }
        }

        private void subscribed(JsonNode m) {
            int i = m.path("invocationId").asInt(-1);
            if (i < 0 || i >= subscriptions.size()) return;
            String symbol = symbolByContract.get(subscriptions.get(i));
            JsonNode r = m.path("result");
            int code = r.isInt() ? r.asInt() : r.path("errorCode").asInt(0);
            if (code == MARKET_DATA_SESSION_REPLACED) {
                replaced(this);
                return;
            }
            answered++;
            if (m.hasNonNull("error") || code != 0 || !r.path("success").asBoolean(true)) {
                EngineTelemetry.error("MarketHubStream.subscribe", symbol + " trades refused, code " + code + " "
                        + scrub(m.path("error").asText(r.path("errorMessage").asText(""))));
            } else {
                accepted++;
                resume(symbol);
            }
            if (answered < subscriptions.size()) return;
            if (accepted == 0) {
                fail(this, "no subscription accepted", timing.backoffMax());
                return;
            }
            synchronized (MarketHubStream.this) {
                if (current != this) return;
                liveSince = System.nanoTime();
                live = true;
                state = State.LIVE;
            }
            log.info("[orderflow] market hub live, {} of {} contracts", accepted, subscriptions.size());
        }

        /** Under the lock, so a connection that was just dropped cannot reopen a tracker. */
        private void resume(String symbol) {
            synchronized (MarketHubStream.this) {
                if (current == this) trackers.apply(symbol).resume(clock.instant());
            }
        }

        private void invocation(String target, JsonNode args) {
            switch (target) {
                case "GatewayTrade" -> trades(args);
                case "GatewayMarketDataReplaced" -> replaced(this);
                case "GatewayLogout" -> {
                    synchronized (MarketHubStream.this) {
                        if (current == this) revokedToken = token;
                    }
                    fail(this, "session token revoked", Duration.ZERO);
                }
                default -> { }
            }
        }

        /** Arguments: contract id, then one trade or an array of trades. */
        private void trades(JsonNode args) {
            String symbol = symbolByContract.get(args.path(0).asText());
            if (symbol == null) return;
            JsonNode data = args.path(1);
            try {
                List<TradePrint> prints = new ArrayList<>();
                if (data.isArray()) data.forEach(t -> prints.add(print(t))); else prints.add(print(data));
                OrderFlowTracker tracker = trackers.apply(symbol);
                synchronized (MarketHubStream.this) {
                    if (current == this) prints.forEach(tracker::add);
                }
                TickCheck check = tickChecks.computeIfAbsent(symbol, x -> new TickCheck());
                for (TradePrint p : prints) {
                    if (check.add(p)) aggressorChecked(symbol, check.agreed);
                }
            } catch (RuntimeException e) {
                if (!badTradeLogged) {
                    EngineTelemetry.error("MarketHubStream.trade", symbol + ": unreadable GatewayTrade (" + e.getClass().getSimpleName() + ")");
                }
                badTradeLogged = true;
                if (!trackers.apply(symbol).isDown()) resume(symbol);   // a trade is missing: start over
            }
        }

        /** Once per connection and symbol: does {@code type} behave like the aggressor side? See docs/v7/ORDER_FLOW.md. */
        private void aggressorChecked(String symbol, int agreed) {
            int pct = agreed * 100 / AGGRESSOR_SAMPLE;
            if (pct < 50) {
                EngineTelemetry.error("MarketHubStream.aggressor", symbol + ": 'type' matched the tick rule on only " + pct
                        + "% of " + AGGRESSOR_SAMPLE + " price-changing trades; it looks INVERTED. Keep advisor.orderflow.mode=SHADOW");
            } else {
                log.info("[orderflow] aggressor check {}: 'type' matched the tick rule on {}% of {} price-changing trades "
                        + "(60 or more = type is the aggressor, as assumed)", symbol, pct, AGGRESSOR_SAMPLE);
            }
        }

        private String scrub(String serverText) {
            String s = serverText.replace(token, "***").replaceAll("[\\r\\n]", " ");
            return s.length() > 200 ? s.substring(0, 200) : s;
        }
    }

    /**
     * The tick rule: a trade above the previous price was most likely started by a buyer. Compared with
     * {@code type} only where the trade is strictly later than the reference, so the order inside a batch does not matter.
     */
    static final class TickCheck {
        private Instant refTime;
        private double refPrice;
        private int counted;
        int agreed;

        /** True once: when the sample is complete. */
        boolean add(TradePrint p) {
            boolean complete = false;
            if (counted < AGGRESSOR_SAMPLE && refTime != null && p.time().isAfter(refTime)
                    && p.price() != refPrice && p.aggressor() != Aggressor.UNKNOWN) {
                if ((p.price() > refPrice) == (p.aggressor() == Aggressor.BUY)) agreed++;
                complete = ++counted == AGGRESSOR_SAMPLE;
            }
            if (refTime == null || !p.time().isBefore(refTime)) {
                refTime = p.time();
                refPrice = p.price();
            }
            return complete;
        }
    }

    private static TradePrint print(JsonNode t) {
        if (!t.path("price").isNumber() || !t.path("volume").isNumber()) throw new IllegalArgumentException("fields");
        Instant time = OffsetDateTime.parse(t.path("timestamp").asText()).toInstant();
        Aggressor side = switch (t.path("type").asInt(-1)) {   // TradeLogType
            case 0 -> Aggressor.BUY;
            case 1 -> Aggressor.SELL;
            default -> Aggressor.UNKNOWN;
        };
        return new TradePrint(time, t.get("price").asDouble(), t.get("volume").asLong(), side);
    }
}
