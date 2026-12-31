package com.topstep.trading.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.topstep.trading.domain.*;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Topstep connector implementation for LIVE trading via TopstepX API.
 *
 * This connector integrates with TopstepX's trading platform through their
 * REST API with polling for market data (SignalR not implemented).
 *
 * <p>Setup: docs/v7/TOPSTEP_SETUP.md. Every order path resolves the account
 * through {@link #resolveAccountNode()}, so nothing can be sent before
 * {@link TopstepAccountGuard} accepted the account (V7 rule H5). Topstep allows
 * orders only from the owner's own computer (no VPS / VPN / remote server).
 */
public class TopstepConnector implements BracketBroker {
    private static final Logger logger = LoggerFactory.getLogger(TopstepConnector.class);

    // Bar unit constants for TopstepX API
    private static final int BAR_UNIT_MINUTE = 2;
    private static final int BAR_UNIT_HOUR = 3;
    private static final int BAR_UNIT_DAY = 4;

    // TICK SIZE MAP - CRITICAL for proper price alignment
    // Prices MUST be aligned to tick size or orders will be rejected
    private static final Map<String, Double> TICK_SIZES = new ConcurrentHashMap<>();
    static {
        // Index futures - tick size 0.25
        TICK_SIZES.put("ES", 0.25);
        TICK_SIZES.put("NQ", 0.25);
        TICK_SIZES.put("YM", 1.0);
        TICK_SIZES.put("RTY", 0.10);

        // Micro index futures
        TICK_SIZES.put("MES", 0.25);
        TICK_SIZES.put("MNQ", 0.25);
        TICK_SIZES.put("MYM", 1.0);    // Micro Dow
        TICK_SIZES.put("M2K", 0.10);   // Micro Russell 2000

        // Metals - Gold tick size 0.10, Silver tick size 0.005
        TICK_SIZES.put("GC", 0.10);
        TICK_SIZES.put("SI", 0.005);
        TICK_SIZES.put("MGC", 0.10);   // Micro Gold (same tick size as GC)
        TICK_SIZES.put("SIL", 0.001);  // Micro Silver
    }

    // Configuration
    private final String apiUrl;
    private final String username;
    private final String apiKey;
    private final String accountId;
    private boolean useLiveData;  // true for LIVE trading, false for SIM data (auto-detected)

    // Discovered contracts cache (symbol name -> contract ID)
    private final Map<String, String> discoveredContracts = new ConcurrentHashMap<>();
    private volatile boolean contractsDiscovered = false;

    // HTTP client
    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;

    // State
    private volatile boolean connected = false;
    private volatile String authToken;  // Made volatile for thread safety

    // ── V8 (docs/v8/MULTI_ACCOUNT_SPEC.md 2.3): one login, N accounts ──
    /**
     * The connector that owns the login, the token refresh and the market-data polling when this one was made by
     * {@link #forAccount}; null when this connector owns its session. A child places and tracks its own orders on its
     * own account id and reads market data through the session's fan-out, so one login serves every account.
     */
    private final TopstepConnector session;
    /** Session owner only: every subscriber of a symbol (its own runner and the children), and the candles delivered so far. */
    private final Map<String, FanOut> fanouts = new ConcurrentHashMap<>();
    /** Session owner only: balance by account id and by name, from the last {@code /Account/search} (fleet read-outs). */
    private final Map<String, Double> lastBalances = new ConcurrentHashMap<>();
    /** Candles kept per symbol for a subscriber that arrives after the backfill (about 40 days of 1-minute bars). */
    static final int REPLAY_CAPACITY = 60_000;
    /** Session child only: the listeners it registered with the session, by symbol (removed again at disconnect). */
    private final Map<String, java.util.List<MarketDataListener>> childListeners = new ConcurrentHashMap<>();

    /**
     * Delivers every candle of one symbol to every subscriber, and replays what was delivered so far to a subscriber that
     * comes later, so a second account's engine warms up exactly like the first. One subscriber that throws does not
     * stop the others (its bar is counted as poison for it alone).
     */
    private final class FanOut implements MarketDataListener {
        private final String symbol;
        private final java.util.List<MarketDataListener> targets = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.ArrayDeque<Candle> delivered = new java.util.ArrayDeque<>();

        FanOut(String symbol) { this.symbol = symbol; }

        @Override public synchronized void onCandle(Candle c) {
            if (delivered.size() >= REPLAY_CAPACITY) delivered.pollFirst();
            delivered.addLast(c);
            for (MarketDataListener l : targets) {
                try {
                    l.onCandle(c);
                } catch (RuntimeException e) {
                    poisonBarsSkipped.incrementAndGet();
                    logger.error("[FanOut] {} listener threw on bar {}: {}", symbol, c.getTimestamp(), e.getMessage());
                }
            }
        }

        @Override public void onError(String s, Exception e) {
            for (MarketDataListener l : targets) l.onError(s, e);
        }

        /** Replays what was delivered so far, then the subscriber hears every new candle. */
        synchronized void addLate(MarketDataListener l) {
            if (targets.contains(l)) return;
            for (Candle c : delivered) l.onCandle(c);
            targets.add(l);
        }

        synchronized boolean remove(MarketDataListener l) {
            targets.remove(l);
            return targets.isEmpty();
        }
    }
    // Numeric account ID resolved via strict match against the configured
    // accountId. Cached after first resolution — it never changes for the
    // lifetime of the connector, and order paths must not re-run discovery.
    private volatile String cachedNumericAccountId;
    private volatile JsonNode tradedAccount;
    private final Map<String, MarketDataListener> marketDataListeners = new ConcurrentHashMap<>();
    private final Map<String, OrderListener> orderListeners = new ConcurrentHashMap<>();
    private final Map<String, String> symbolToContractId = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastBarTimestamp = new ConcurrentHashMap<>();

    // Track pending orders for fill status polling
    private final Map<String, PendingOrder> pendingOrders = new ConcurrentHashMap<>();

    // Schedulers - use sized thread pool for market data to handle multiple symbols
    private final ScheduledExecutorService marketDataPoller = Executors.newScheduledThreadPool(4);
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService orderStatusPoller = Executors.newSingleThreadScheduledExecutor();

    // Track subscription status per symbol
    private final Map<String, Boolean> subscriptionStatus = new ConcurrentHashMap<>();
    // Track scheduled futures for each symbol so they can be cancelled
    private final Map<String, java.util.concurrent.ScheduledFuture<?>> symbolPollers = new ConcurrentHashMap<>();

    /**
     * Symbols whose startup backfill already ran — a re-subscription must not
     * replay history a second time (the aggregators downstream are warm).
     */
    private final java.util.Set<String> backfilledSymbols = ConcurrentHashMap.newKeySet();

    /** Symbols whose TIER-2 HTF seed already ran (once per process). */
    private final java.util.Set<String> htfSeededSymbols = ConcurrentHashMap.newKeySet();

    /**
     * TIER-2 HTF backfill depth in days: -Dhtf.backfill.days=N
     * (default 30, clamped to [7, 90]). ~24 H1 bars/day — 30 days is a few
     * hundred bars, near-instant next to the 1m tier.
     */
    static final int HTF_BACKFILL_DAYS =
        Math.min(90, Math.max(7, com.topstep.trading.config.EngineConfig.current().getInt("htf.backfill.days", 30)));

    /**
     * Fetch HTF_BACKFILL_DAYS of H1 bars and hand them to the symbol's
     * authoritative BarAggregationManager via the SEEDING API only
     * (V3 Agent 04 — see Critical Rule 8 in TOPDOWN_OTE_MASTER_PROMPT_V3).
     */
    private void seedHigherTimeframes(String symbol, String contractId) {
        java.util.Optional<com.topstep.trading.strategy.BarAggregationManager> manager =
                com.topstep.trading.strategy.HtfSeriesRegistry.get(symbol);
        if (manager.isEmpty()) {
            logger.warn("[HTF-Backfill {}] no aggregation manager registered — skipping seed", symbol);
            return;
        }
        Instant end = Instant.now();
        Instant cursor = end.minus(java.time.Duration.ofDays(HTF_BACKFILL_DAYS));
        java.util.List<Candle> h1 = new java.util.ArrayList<>();
        // 10-day chunks: ~240 H1 bars each, far below the API's 1000 limit.
        while (cursor.isBefore(end)) {
            Instant chunkEnd = cursor.plus(java.time.Duration.ofDays(10));
            if (chunkEnd.isAfter(end)) chunkEnd = end;
            h1.addAll(fetchBarsRange(symbol, contractId, cursor, chunkEnd,
                    BAR_UNIT_HOUR, 1));
            cursor = chunkEnd;
        }
        com.topstep.trading.strategy.BarAggregationManager.SeedResult res =
                manager.get().seedHigherTimeframe(h1);
        logger.info("[HTF-Backfill {}] seeded {} H1 bars -> {} H4, {} D1 ({} days, {} refused)",
                symbol, res.h1Seeded(), res.h4Derived(), res.d1Derived(),
                HTF_BACKFILL_DAYS, res.refused());
    }

    /**
     * Backfill depth in days: -Dbackfill.days=N (default 3, clamped to [1,7]).
     * Read once at class load so every symbol uses the same depth.
     */
    private static final int BACKFILL_DAYS =
        Math.min(7, Math.max(1, com.topstep.trading.config.EngineConfig.current().getInt("backfill.days", 3)));

    // Polling interval in seconds (30 seconds for near real-time data)
    private static final int POLL_INTERVAL_SECONDS = 30;
    // Order status polling interval (faster - every 2 seconds to detect fills quickly)
    private static final int ORDER_POLL_INTERVAL_SECONDS = 2;

    /**
     * Tracks a pending order awaiting fill confirmation.
     */
    static class PendingOrder {
        /** AGENT-05: terminal-callback attempts that threw (fill-loss guard). */
        int callbackFailures = 0;
        /** V7: contracts / notional already reported to the listener (order poller thread only). */
        int reportedQty = 0;
        double reportedNotional = 0;
        final String orderId;
        final String symbol;
        final int quantity;
        final OrderSide side;
        final double limitPrice;
        final OrderListener listener;
        final Instant submittedAt;

        PendingOrder(String orderId, String symbol, int quantity, OrderSide side,
                    double limitPrice, OrderListener listener) {
            this.orderId = orderId;
            this.symbol = symbol;
            this.quantity = quantity;
            this.side = side;
            this.limitPrice = limitPrice;
            this.listener = listener;
            this.submittedAt = Instant.now();
        }
    }

    /**
     * Create a TopstepConnector with credentials.
     */
    public TopstepConnector(String apiUrl, String username, String apiKey, String accountId) {
        this(apiUrl, username, apiKey, accountId, true);  // Default to LIVE data
    }

    /**
     * Create a TopstepConnector with credentials and data mode.
     * @param useLiveData true for real market data (LIVE), false for simulated data
     */
    public TopstepConnector(String apiUrl, String username, String apiKey, String accountId, boolean useLiveData) {
        this.apiUrl = apiUrl.endsWith("/api") ? apiUrl : apiUrl + "/api";
        this.username = username;
        this.apiKey = apiKey;
        this.accountId = accountId;
        this.useLiveData = useLiveData;
        this.session = null;

        this.httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

        this.objectMapper = new ObjectMapper();

        logger.info("TopstepConnector initialized for account: {} (live data: {})", accountId, useLiveData);
    }

    /** V8: a connector for another account of the same login; see {@link #forAccount}. */
    private TopstepConnector(TopstepConnector session, String accountId) {
        this.apiUrl = session.apiUrl;
        this.username = session.username;
        this.apiKey = session.apiKey;
        this.accountId = accountId;
        this.useLiveData = session.useLiveData;
        this.session = session;
        this.httpClient = session.httpClient;
        this.objectMapper = session.objectMapper;
        logger.info("TopstepConnector for account {} shares the session of account {}", accountId, session.accountId);
    }

    /**
     * V8 (spec 2.3): a connector that places, tracks and cancels orders on {@code accountId} through THIS connector's
     * login: one token (refreshed here), one market-data poll per symbol (fanned out), one order-flow stream. The child
     * resolves and guards its own account at {@link #connect()} and polls its own fills. Nothing is sent by making it.
     */
    public TopstepConnector forAccount(String accountId) {
        return new TopstepConnector(root(), accountId);
    }

    /** True when this connector was made by {@link #forAccount}. */
    public boolean isSessionChild() { return session != null; }

    /** The connector that owns the login: this one, or the session of a child. */
    private TopstepConnector root() { return session == null ? this : session.root(); }

    /** The login token, wherever the session lives. */
    private String token() { return session == null ? authToken : session.token(); }

    /** The configured account name or id this connector trades. */
    public String accountId() { return accountId; }

    /**
     * Default constructor (requires environment variables).
     */
    public TopstepConnector() {
        this(TopstepCredentials.load());
    }

    private TopstepConnector(TopstepCredentials creds) {
        this(creds.apiUrl, creds.username, creds.apiKey, creds.accountId);
    }

    @Override
    public void connect() throws Exception {
        if (session != null) {
            // V8: the session logged in already (or does so now); this account only has to be resolved and guarded.
            logger.info("Connecting account {} on the shared session...", accountId);
            if (token() == null) session.authenticate();
            resolveAccountNode();
            connected = true;
            startOrderStatusPolling();
            logger.info("Account {} connected on the shared session", accountId);
            return;
        }
        logger.info("Connecting to Topstep...");

        // Step 1: Authenticate
        authenticate();

        // V7 H5: prove the account is allowed before any thread, market data
        // or order path starts. Throws -> LIVE does not start.
        resolveAccountNode();

        // Step 2: Start heartbeat to keep token fresh
        startHeartbeat();

        connected = true;

        // Step 3: Start order status polling to detect fills
        startOrderStatusPolling();

        logger.info("Connected to Topstep successfully");
    }

    /**
     * Start polling for order status updates.
     * This detects when orders are filled and triggers callbacks.
     */
    private void startOrderStatusPolling() {
        orderStatusPoller.scheduleAtFixedRate(() -> {
            try {
                pollOrderStatuses();
            } catch (Exception e) {
                // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
                logger.error("Error polling order statuses: {}", e.getMessage());
            }
        }, ORDER_POLL_INTERVAL_SECONDS, ORDER_POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        logger.info("Order status polling started (every {}s)", ORDER_POLL_INTERVAL_SECONDS);
    }

    /**
     * Poll for order status updates and notify listeners of fills.
     */
    private void pollOrderStatuses() {
        if (pendingOrders.isEmpty()) {
            return; // No orders to check
        }

        try {
            // Get numeric account ID
            String numericAccountId = getNumericAccountId();

            // Search for recent orders
            String searchUrl = apiUrl + "/Order/search";
            Map<String, Object> searchRequest = new HashMap<>();
            searchRequest.put("accountId", Integer.parseInt(numericAccountId));
            searchRequest.put("startTimestamp", Instant.now().minusSeconds(24 * 60 * 60).toString());
            searchRequest.put("endTimestamp", Instant.now().toString());

            String requestBody = objectMapper.writeValueAsString(searchRequest);

            Request request = new Request.Builder()
                .url(searchUrl)
                .header("Authorization", "Bearer " + token())
                .header("Content-Type", "application/json")
                .post(jsonBody(requestBody))
                .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    logger.warn("Order search failed: {}", response.code());
                    return;
                }

                String responseBody = response.body().string();
                JsonNode json = objectMapper.readTree(responseBody);

                // Parse orders array
                JsonNode ordersNode = json.has("orders") ? json.get("orders") : json;
                if (!ordersNode.isArray()) {
                    return;
                }

                // Check each order against pending orders
                for (JsonNode orderNode : ordersNode) {
                    String orderId = orderNode.has("orderId")
                        ? orderNode.get("orderId").asText()
                        : (orderNode.has("id") ? orderNode.get("id").asText() : null);

                    if (orderId == null) continue;

                    PendingOrder pending = pendingOrders.get(orderId);
                    if (pending == null) continue;

                    // Check order status (2 = Filled, 3 = Cancelled)
                    int status = orderNode.has("status") ? orderNode.get("status").asInt() : 0;

                    // V7 (H3): an order that fills in parts is reported part by part, so every part gets its
                    // stop now and not when the whole order is done (which may be never: 3 = cancelled).
                    if (status == 1 || status == 3) {
                        reportPartialFill(orderId, pending, orderNode);
                    }

                    if (status == 2) { // Filled
                        double fillPrice = orderNode.has("filledPrice")
                            ? orderNode.get("filledPrice").asDouble()
                            : (orderNode.has("fillPrice")
                                ? orderNode.get("fillPrice").asDouble()
                                : (orderNode.has("avgFillPrice")
                                    ? orderNode.get("avgFillPrice").asDouble()
                                    : pending.limitPrice));

                        int fillQty = orderNode.has("fillVolume")
                            ? orderNode.get("fillVolume").asInt()
                            : (orderNode.has("filledSize")
                                ? orderNode.get("filledSize").asInt()
                                : pending.quantity);

                        // Validate fill data before processing
                        if (fillPrice <= 0) {
                            logger.error("Invalid fill price from API: {} for order {}", fillPrice, orderId);
                            continue;
                        }
                        if (fillQty <= 0 || fillQty > pending.quantity) {
                            logger.error("Invalid fill quantity: {} (expected <= {}) for order {}",
                                fillQty, pending.quantity, orderId);
                            continue;
                        }

                        logger.info("Order {} FILLED: {} {} @ {}",
                            orderId, pending.symbol, fillQty, fillPrice);

                        // AGENT-05 (V5 RC-17): a throwing fill listener no
                        // longer LOSES the fill. The order stays pending and
                        // the callback is retried on the next poll(s); only
                        // after FILL_CALLBACK_ATTEMPTS failures is it dropped,
                        // at ERROR with a counter.
                        // V7: only what earlier partial reports did not cover.
                        int newQty = Math.max(0, fillQty - pending.reportedQty);
                        double newPrice = newQty == 0 ? fillPrice
                            : incrementPrice(pending, fillPrice, fillQty, newQty);
                        if (deliverTerminalUpdate(orderId, pending, OrderStatus.FILLED, newPrice, newQty)) {
                            pendingOrders.remove(orderId);
                            orderListeners.remove(orderId);
                        }

                    } else if (status == 3) { // Cancelled
                        logger.info("Order {} CANCELLED", orderId);

                        try {
                            if (pending.listener != null) {
                                pending.listener.onOrderUpdate(orderId, OrderStatus.CANCELED, null, null);
                            }
                        } catch (Exception e) {
                            // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
                            logger.error("Exception in cancel listener for order {}: {}", orderId, e.getMessage());
                        } finally {
                            pendingOrders.remove(orderId);
                            orderListeners.remove(orderId);
                        }

                    } else if (status == 5) { // Rejected
                        logger.info("Order {} REJECTED", orderId);

                        try {
                            if (pending.listener != null) {
                                pending.listener.onOrderUpdate(orderId, OrderStatus.REJECTED, null, null);
                            }
                        } catch (Exception e) {
                            // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
                            logger.error("Exception in reject listener for order {}: {}", orderId, e.getMessage());
                        } finally {
                            pendingOrders.remove(orderId);
                            orderListeners.remove(orderId);
                        }
                    }
                }
            }
        } catch (Exception e) {
            // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
            logger.error("Error in pollOrderStatuses: {}", e.getMessage());
        }
    }

    /**
     * V7: tell the listener about contracts filled since the last report as PARTIALLY_FILLED (quantity =
     * the increase). A listener that throws gets the same increase again on the next poll.
     */
    void reportPartialFill(String orderId, PendingOrder pending, JsonNode orderNode) {
        int filled = Math.min(pending.quantity, orderNode.path("fillVolume").asInt(orderNode.path("filledSize").asInt(0)));
        int increase = filled - pending.reportedQty;
        if (increase <= 0 || pending.listener == null) return;
        double average = orderNode.path("filledPrice").asDouble(orderNode.path("fillPrice")
                .asDouble(orderNode.path("avgFillPrice").asDouble(pending.limitPrice)));
        if (!(average > 0)) average = pending.limitPrice;
        double price = incrementPrice(pending, average, filled, increase);
        logger.info("Order {} PARTIALLY FILLED: +{} ({}/{}) @ {}", orderId, increase, filled, pending.quantity, price);
        try {
            pending.listener.onOrderUpdate(orderId, OrderStatus.PARTIALLY_FILLED, price, increase);
        } catch (RuntimeException e) {
            fillListenerFailures.incrementAndGet();
            com.topstep.trading.event.EngineTelemetry.error("TopstepConnector.partialFillListener", e);
            return;
        }
        pending.reportedNotional += price * increase;
        pending.reportedQty = filled;
    }

    /** The broker gives the average over the whole order; this is the average of the new part only. */
    private static double incrementPrice(PendingOrder p, double average, int filled, int increase) {
        return p.reportedQty == 0 ? average : (average * filled - p.reportedNotional) / increase;
    }

    /**
     * Deliver a terminal order update to the pending order's listener.
     *
     * @return true when the order may be removed from tracking (delivered,
     *         or abandoned after {@link #FILL_CALLBACK_ATTEMPTS} failures)
     */
    boolean deliverTerminalUpdate(String orderId, PendingOrder pending, OrderStatus status,
                                  Double price, Integer qty) {
        if (pending.listener == null) {
            return true;
        }
        try {
            pending.listener.onOrderUpdate(orderId, status, price, qty);
            return true;
        } catch (Exception e) {
            pending.callbackFailures++;
            fillListenerFailures.incrementAndGet();
            com.topstep.trading.event.EngineTelemetry.error("TopstepConnector.fillListener", e);
            if (pending.callbackFailures < FILL_CALLBACK_ATTEMPTS) {
                logger.error("ERROR in {} listener for order {} (attempt {}/{}): {} — keeping order pending, will retry",
                    status, orderId, pending.callbackFailures, FILL_CALLBACK_ATTEMPTS, e.toString(), e);
                return false;
            }
            logger.error("CRITICAL {} callback for order {} FAILED {} times — giving up; broker state "
                    + "({} x {} @ {}) must be reconciled manually: {}",
                status, orderId, pending.callbackFailures, pending.symbol, qty, price, e.toString(), e);
            return true;
        }
    }

    /** Argument order that compiles on okhttp 3 and 4 alike. */
    @SuppressWarnings("deprecation")
    private static RequestBody jsonBody(String json) {
        return RequestBody.create(MediaType.parse("application/json"), json);
    }

    /**
     * Authenticate with TopstepX API using API key.
     */
    private void authenticate() throws Exception {
        if (session != null) {   // V8: the session owns the login
            session.authenticate();
            return;
        }
        logger.info("Authenticating with TopstepX...");

        String authUrl = apiUrl + "/Auth/loginKey";
        String authBody = objectMapper.writeValueAsString(Map.of(
            "userName", username,
            "apiKey", apiKey
        ));

        logger.info("Auth URL: {}", authUrl);

        Request request = new Request.Builder()
            .url(authUrl)
            .post(jsonBody(authBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Authentication failed: " + response.code() + " - " + body);
            }

            String responseBody = response.body().string();
            JsonNode json = objectMapper.readTree(responseBody);

            // TopstepX returns HTTP 200 even on bad credentials, with
            // success=false and token=null. Trusting has("token") alone
            // turns a failed login into "Bearer null" 401s downstream.
            if (json.has("success") && !json.get("success").asBoolean()) {
                int errorCode = json.has("errorCode") ? json.get("errorCode").asInt() : -1;
                String errorMessage = json.has("errorMessage") && !json.get("errorMessage").isNull()
                    ? json.get("errorMessage").asText() : "invalid username or API key";
                throw new IOException("Authentication rejected by TopstepX (errorCode="
                    + errorCode + "): " + errorMessage);
            }

            String token = null;
            if (json.hasNonNull("token")) {
                token = json.get("token").asText();
            } else if (json.hasNonNull("accessToken")) {
                token = json.get("accessToken").asText();
            } else if (json.hasNonNull("Token")) {
                token = json.get("Token").asText();
            }

            if (token == null || token.isEmpty() || "null".equals(token)) {
                throw new IOException("No auth token in the login response");
            }

            authToken = token;
            logger.info("Authentication successful");
        }
    }

    /**
     * V7: the trade stream for the order-flow advisor; a no-op while {@code advisor.orderflow.mode} is OFF. Receives
     * only. It reads the contract ids bound for market data and never binds one itself, so it cannot influence orders.
     */
    public AutoCloseable startOrderFlow(java.util.Collection<String> symbols) {
        if (session != null) return () -> { };   // V8: one stream per login, and the session has it
        Map<String, java.util.concurrent.Callable<String>> contracts = new HashMap<>();
        for (String s : symbols) contracts.put(s, () -> symbolToContractId.get(s));
        return com.topstep.trading.orderflow.MarketHubStream.startIfEnabled(marketHubUrl(apiUrl), () -> authToken, () -> {
            authenticate();
            return authToken;
        }, contracts);
    }

    /** https://api.topstepx.com/api to https://rtc.topstepx.com/hubs/market; any other host serves both itself.
     *  Source: https://gateway.docs.projectx.com/docs/getting-started/connection-urls */
    static String marketHubUrl(String apiUrl) {
        java.net.URI u = java.net.URI.create(apiUrl);
        return u.getScheme() + "://" + u.getRawAuthority().replaceFirst("^api\\.", "rtc.") + "/hubs/market";
    }

    /** V7 boot summary: the matched account with most of its name hidden, and what the API says about it. */
    public String describeAccount() {
        JsonNode a = tradedAccount;
        if (a == null) return "not resolved";
        String name = a.path("name").asText("");
        String masked = name.length() <= 8 ? name.substring(0, Math.min(4, name.length())) + "****"
            : name.substring(0, 4) + "****" + name.substring(name.length() - 3);
        return masked + ", practice account: " + (TopstepAccountGuard.isPractice(a) ? "YES" : "NO")
            + ", simulated=" + a.path("simulated").asText("unknown");
    }

    /**
     * Search for a contract by symbol and get its contract ID.
     * Uses auto-detection to determine SIM vs LIVE mode.
     */
    String searchContract(String symbol) throws Exception {
        logger.info("Searching for contract: {}", symbol);
        String upperSymbol = symbol.toUpperCase();

        // First, discover all available contracts and auto-detect SIM/LIVE mode
        if (!contractsDiscovered) {
            discoverAndCacheContracts();
        }

        // AGENT-05.12 (LIVE 2026-09-29): ask the broker for THIS symbol before
        // anything else. The bulk discovery above searches with an empty
        // searchText, which the gateway answers with a truncated page (~20
        // contracts ordered by root, BP6 ... M6E), so MNQ / MES / MGC were
        // never in it and every symbol fell through to the calendar guesser —
        // which put MGC on October (V26) while the active contract was
        // December (Z26).
        ContractBinding binding = resolveContractBySearch(upperSymbol);

        // Then the bulk cache, EXACT root only (never a name prefix).
        if (binding == null) {
            String cachedContractId = findCachedContractForSymbol(upperSymbol);
            if (cachedContractId != null) {
                binding = new ContractBinding(upperSymbol, cachedContractId,
                        BindingSource.DISCOVERY_CACHE, false);
            }
        }

        // Last resort: the calendar guesser. Only ever right by coincidence.
        if (binding == null) {
            String fallbackContractId = getFallbackContractId(symbol);
            if (fallbackContractId != null) {
                logger.warn("Contract search returned no exact-root match for {} — using a GUESSED "
                    + "calendar contract id {}. This id is a GUESS: verify the expiry month before "
                    + "trusting market data; new entries on {} will be refused until the broker "
                    + "confirms a contract.", symbol, fallbackContractId, symbol);
                binding = new ContractBinding(upperSymbol, fallbackContractId,
                        BindingSource.CALENDAR_GUESS, false);
            }
        }

        if (binding == null) {
            throw new IOException("No contracts found for symbol: " + symbol);
        }
        recordBinding(binding);
        return binding.contractId;
    }

    // ── AGENT-05.12: contract binding provenance ──────────────────────────

    /** Where a symbol's contract id came from. */
    public enum BindingSource {
        /** Targeted {@code /Contract/search} for the symbol's own root. */
        BROKER_SEARCH,
        /** Exact-root hit in the (truncated) empty-searchText discovery page. */
        DISCOVERY_CACHE,
        /** Calendar guess — never confirmed by the broker. */
        CALENDAR_GUESS
    }

    /** One symbol -> contract binding and its source. */
    public static final class ContractBinding {
        public final String symbol;
        public final String contractId;
        public final BindingSource source;
        public final boolean activeContract;

        ContractBinding(String symbol, String contractId, BindingSource source, boolean activeContract) {
            this.symbol = symbol;
            this.contractId = contractId;
            this.source = source;
            this.activeContract = activeContract;
        }

        public boolean isGuess() {
            return source == BindingSource.CALENDAR_GUESS;
        }

        /** The boot line the verifier greps for: {@code CONTRACT BINDING <SYM> -> <id> (source=...)}. */
        String logLine() {
            return "CONTRACT BINDING " + symbol + " -> " + contractId + " (source=" + source
                + (source == BindingSource.BROKER_SEARCH ? " activeContract=" + activeContract : "")
                + ")";
        }
    }

    /** Symbol (upper case) -> current binding, including guessed ones. */
    private final Map<String, ContractBinding> contractBindings = new ConcurrentHashMap<>();

    private void recordBinding(ContractBinding binding) {
        contractBindings.put(binding.symbol, binding);
        if (binding.isGuess()) {
            logger.warn("{}", binding.logLine());
        } else {
            logger.info("{}", binding.logLine());
        }
    }

    /** The current binding for {@code symbol}, or null when none was made yet. */
    public ContractBinding getContractBinding(String symbol) {
        return symbol == null ? null : contractBindings.get(symbol.toUpperCase());
    }

    /** True when {@code symbol} is bound to a calendar-guessed contract id. */
    public boolean isContractGuessed(String symbol) {
        ContractBinding b = getContractBinding(symbol);
        return b != null && b.isGuess();
    }

    /**
     * The ProjectX root for an engine symbol (ES -> EP, GC -> GCE, ...). Same
     * mapping as {@link #symbolFromContractId(String)}, inverted.
     */
    static String projectXRoot(String symbol) {
        String s = symbol == null ? "" : symbol.toUpperCase();
        switch (s) {
            case "ES": return "EP";
            case "NQ": return "ENQ";
            case "GC": return "GCE";
            case "SI": return "SIE";
            case "NG": return "NGE";
            case "HO": return "HOE";
            default: return s;
        }
    }

    /**
     * Extract the ProjectX root from a contract id of the form
     * {@code CON.F.US.<root>.<monthYear>}. Returns an empty string when the id
     * does not have that shape.
     */
    static String rootOf(String contractId) {
        if (contractId == null) {
            return "";
        }
        String[] parts = contractId.split("\\.");
        return parts.length >= 5 ? parts[3].toUpperCase() : "";
    }

    /**
     * Pick the binding for {@code symbol} out of one {@code /Contract/search}
     * response. Matching is on the ProjectX root parsed out of the contract
     * id and must be EXACT (MGC never binds to GCE, MES never to M6E). Among
     * exact-root matches {@code activeContract=true} wins; without one, the
     * first exact match is used (logged at WARN). Pure; unit-tested.
     *
     * @return the binding, or null when the response has no exact-root match
     */
    static ContractBinding pickContract(String symbol, JsonNode response) {
        if (response == null) return null;
        JsonNode contracts = response.has("contracts") ? response.get("contracts") : response;
        if (contracts == null || !contracts.isArray()) return null;
        String upperSymbol = symbol.toUpperCase();
        String wantedRoot = projectXRoot(upperSymbol);
        String firstExactMatch = null;
        for (JsonNode contract : contracts) {
            String id = contract.path("id").asText("");
            if (!wantedRoot.equals(rootOf(id))) {
                continue;
            }
            if (contract.path("activeContract").asBoolean(false)) {
                return new ContractBinding(upperSymbol, id, BindingSource.BROKER_SEARCH, true);
            }
            if (firstExactMatch == null) {
                firstExactMatch = id;
            }
        }
        if (firstExactMatch != null) {
            logger.warn("No {} contract in the search response is flagged activeContract; using {}",
                upperSymbol, firstExactMatch);
            return new ContractBinding(upperSymbol, firstExactMatch, BindingSource.BROKER_SEARCH, false);
        }
        return null;
    }

    /**
     * Resolve one symbol with a targeted {@code /Contract/search}
     * (searchText = the symbol's ProjectX root, then the symbol itself when
     * they differ), current data mode first and then the opposite one.
     *
     * @return the broker's binding, or null when the broker offers no exact-root match
     */
    ContractBinding resolveContractBySearch(String symbol) {
        String upperSymbol = symbol.toUpperCase();
        java.util.LinkedHashSet<String> searchTexts = new java.util.LinkedHashSet<>();
        searchTexts.add(projectXRoot(upperSymbol));
        searchTexts.add(upperSymbol);
        for (boolean liveFlag : new boolean[] { useLiveData, !useLiveData }) {
            for (String searchText : searchTexts) {
                try {
                    String searchBody = objectMapper.writeValueAsString(Map.of(
                        "searchText", searchText,
                        "live", liveFlag
                    ));
                    Request request = new Request.Builder()
                        .url(apiUrl + "/Contract/search")
                        .header("Authorization", "Bearer " + token())
                        .post(jsonBody(searchBody))
                        .build();
                    try (Response response = httpClient.newCall(request).execute()) {
                        if (!response.isSuccessful()) {
                            logger.warn("Targeted contract search for {} (searchText={}, live={}) failed: HTTP {}",
                                upperSymbol, searchText, liveFlag, response.code());
                            continue;
                        }
                        String body = response.body() != null ? response.body().string() : "";
                        ContractBinding b = pickContract(upperSymbol, objectMapper.readTree(body));
                        if (b != null) {
                            logger.info("Resolved contract for {} by targeted search (searchText={}, live={}): {}",
                                upperSymbol, searchText, liveFlag, b.contractId);
                            return b;
                        }
                    }
                } catch (Exception e) {
                    logger.warn("Targeted contract search failed for {} (searchText={}, live={}): {}",
                        upperSymbol, searchText, liveFlag, e.getMessage());
                }
            }
        }
        return null;
    }

    /**
     * Find a contract in the bulk discovery cache whose ProjectX root EXACTLY
     * equals the symbol's root. (The old name-prefix match could bind a
     * symbol to any contract whose name merely started with it.)
     */
    private String findCachedContractForSymbol(String symbol) {
        String wantedRoot = projectXRoot(symbol);
        for (String contractId : discoveredContracts.values()) {
            if (wantedRoot.equals(rootOf(contractId))) {
                return contractId;
            }
        }
        return null;
    }

    // ── AGENT-05.12: entry guard on a guessed contract binding ──────────────

    /**
     * Submit a NEW ENTRY order. Identical to {@link #submitOrder} except that
     * an entry is never sent on a calendar-guessed contract id: the targeted
     * broker search is re-attempted once first, and when it still fails the
     * entry is refused with the same failure submitOrder uses for a rejected
     * order (an IOException, nothing sent). Protective and closing orders
     * (stops, stop replacement, take-profits, cancels, flatten / close
     * orders) do NOT come through here and are never refused.
     */
    @Override
    public String submitEntryOrder(Order order, OrderListener listener) throws Exception {
        ensureEntryContractConfirmed(order.getSymbol());
        return submitOrder(order, listener);
    }

    /**
     * Throws (IOException, ERROR log) when {@code symbol}'s binding is a
     * calendar guess that the broker still cannot confirm, or when the broker
     * now names a different contract than the one market data (and so the
     * signal) came from.
     */
    void ensureEntryContractConfirmed(String symbol) throws IOException {
        String contractId = symbolToContractId.get(symbol);
        if (contractId == null && getContractBinding(symbol) != null) {
            contractId = getContractBinding(symbol).contractId;
            symbolToContractId.put(symbol, contractId);
        }
        if (contractId == null) {
            try {
                contractId = searchContract(symbol);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
            symbolToContractId.put(symbol, contractId);
        }
        ContractBinding binding = getContractBinding(symbol);
        if (binding == null || !binding.isGuess()) {
            return;
        }

        logger.warn("Entry for {} requested on a GUESSED contract id {} — re-attempting broker resolution",
            symbol, contractId);
        ContractBinding confirmed = resolveContractBySearch(symbol);
        if (confirmed == null) {
            String msg = "ORDER REFUSED " + symbol.toUpperCase() + ": contract id " + contractId
                + " is a calendar guess, broker resolution failed";
            logger.error(msg);
            throw new IOException(msg);
        }

        if (confirmed.contractId.equals(contractId)) {
            recordBinding(confirmed);
            logger.info("Broker confirmed the guessed contract for {}: {} — entry allowed", symbol, contractId);
            return;
        }

        // The broker's contract differs from the one the market data — and so
        // this signal's prices — came from. Rebind (only when nothing of ours
        // is working on the old contract), but refuse THIS entry: its entry /
        // stop / target were computed on the wrong contract's prices.
        boolean workingOrders = pendingOrders.values().stream()
            .anyMatch(p -> symbol.equalsIgnoreCase(p.symbol));
        if (!workingOrders) {
            symbolToContractId.put(symbol, confirmed.contractId);
            recordBinding(confirmed);
        }
        String msg = "ORDER REFUSED " + symbol.toUpperCase() + ": contract id " + contractId
            + " is a calendar guess; the broker's contract is " + confirmed.contractId
            + " and this signal was computed on the guessed contract's prices"
            + (workingOrders ? " (orders still working on " + contractId + ", binding NOT changed)"
                             : " (market data rebound to " + confirmed.contractId + ")");
        logger.error(msg);
        throw new IOException(msg);
    }

    /**
     * Discover all available contracts and cache them.
     * Auto-detects SIM vs LIVE mode based on which returns contracts.
     */
    private void discoverAndCacheContracts() {
        logger.info("=== DISCOVERING AVAILABLE CONTRACTS (AUTO-DETECT MODE) ===");

        // First try with current useLiveData setting
        int liveContracts = tryDiscoverContracts(useLiveData);

        if (liveContracts == 0) {
            // No contracts found with current setting, try the opposite
            boolean oppositeMode = !useLiveData;
            logger.info("No contracts found with live={}. Trying live={}...", useLiveData, oppositeMode);

            int simContracts = tryDiscoverContracts(oppositeMode);

            if (simContracts > 0) {
                // Found contracts with opposite mode - switch to it!
                logger.warn("*** AUTO-SWITCHING TO {} MODE ***", oppositeMode ? "LIVE" : "SIM");
                logger.warn("Your account appears to be a {} account. Using live={} for all requests.",
                    oppositeMode ? "LIVE" : "SIM/Combine", oppositeMode);
                useLiveData = oppositeMode;
            } else {
                logger.error("No contracts found with either live=true or live=false!");
                logger.error("Please verify your TopstepX API credentials and account status.");
            }
        }

        contractsDiscovered = true;
        logger.info("=== CONTRACT DISCOVERY COMPLETE (live={}, {} contracts cached) ===",
            useLiveData, discoveredContracts.size());
    }

    /**
     * Try to discover contracts with the given live flag.
     * Returns the number of contracts found and caches them.
     */
    private int tryDiscoverContracts(boolean liveFlag) {
        try {
            String searchUrl = apiUrl + "/Contract/search";
            String searchBody = objectMapper.writeValueAsString(Map.of(
                "searchText", "",
                "live", liveFlag
            ));

            Request request = new Request.Builder()
                .url(searchUrl)
                .header("Authorization", "Bearer " + token())
                .post(jsonBody(searchBody))
                .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful()) {
                    String responseBody = response.body().string();
                    JsonNode json = objectMapper.readTree(responseBody);
                    JsonNode contracts = json.has("contracts") ? json.get("contracts") : json;

                    if (contracts.isArray() && contracts.size() > 0) {
                        logger.info("FOUND {} contracts with live={}:", contracts.size(), liveFlag);

                        // Cache all contracts
                        discoveredContracts.clear();
                        for (JsonNode contract : contracts) {
                            String id = contract.has("id") ? contract.get("id").asText() : "";
                            String name = contract.has("name") ? contract.get("name").asText() : "";
                            if (!id.isEmpty() && !name.isEmpty()) {
                                discoveredContracts.put(name, id);
                                logger.info("  Cached: {} -> {}", name, id);
                            }
                        }

                        return contracts.size();
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("Error discovering contracts with live={}: {}", liveFlag, e.getMessage());
        }

        return 0;
    }

    /**
     * Get a fallback contract ID based on ProjectX contract patterns.
     * Uses CORRECT ProjectX root codes discovered from the API.
     * Contract IDs follow pattern: CON.F.US.{root}.{month}{year}
     * Month codes: F=Jan, G=Feb, H=Mar, J=Apr, K=May, M=Jun, N=Jul, Q=Aug, U=Sep, V=Oct, X=Nov, Z=Dec
     */
    private String getFallbackContractId(String symbol) {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        int month = now.getMonthValue();
        int year = now.getYear() % 100; // 2-digit year

        // Different products have different expiration patterns:
        // - Index futures (ES, NQ): Quarterly (H, M, U, Z)
        // - Energy (NG): Monthly
        // - Metals (GC, SI): Specific months (Feb, Apr, Jun, Aug, Oct, Dec for GC)
        // - Currencies: Quarterly (H, M, U, Z)

        String monthCode;
        String root;

        switch (symbol.toUpperCase()) {
            // INDEX FUTURES - Quarterly expiration
            case "ES":
                root = "EP";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "NQ":
                root = "ENQ";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "YM":
                root = "YM";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "RTY":
                root = "RTY";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;

            // MICRO INDEX - Quarterly
            case "MES":
                root = "MES";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "MNQ":
                root = "MNQ";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "MYM":  // Micro Dow
                root = "MYM";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "M2K":  // Micro Russell 2000
                root = "M2K";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;

            // ENERGY - Monthly expiration (use next month's contract)
            case "NG":
                root = "NGE";  // ProjectX uses NGE, not NG
                monthCode = getNextMonthCode(month);
                if (month == 12) year++;
                break;
            case "HO":  // Heating Oil
                root = "HOE";
                monthCode = getNextMonthCode(month);
                if (month == 12) year++;
                break;
            case "MNG":  // Micro Natural Gas
                root = "MNG";
                monthCode = getNextMonthCode(month);
                if (month == 12) year++;
                break;

            // METALS - Specific expiration months
            case "GC":
                root = "GCE";  // ProjectX uses GCE, not GC
                monthCode = getGoldMonthCode(month);
                // Gold trades Feb, Apr, Jun, Aug, Oct, Dec
                break;
            case "SI":
                root = "SIE";  // ProjectX uses SIE, not SI
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;
            case "MGC":  // Micro Gold
                root = "MGC";
                monthCode = getGoldMonthCode(month);
                break;
            case "SIL":  // Micro Silver (1000 oz)
                root = "SIL";
                monthCode = getQuarterlyMonthCode(month, now.getDayOfMonth());
                if (month == 12 && now.getDayOfMonth() > 15) year++;
                break;

            default:
                logger.warn("No fallback contract ID mapping for symbol: {}", symbol);
                return null;
        }

        String contractId = String.format("CON.F.US.%s.%s%02d", root, monthCode, year);
        logger.warn("Generated GUESSED fallback contract ID for {}: {} (using ProjectX root: {}) — calendar guess, not broker-confirmed",
            symbol, contractId, root);
        return contractId;
    }

    /**
     * Get quarterly month code (H=Mar, M=Jun, U=Sep, Z=Dec).
     */
    private String getQuarterlyMonthCode(int currentMonth, int dayOfMonth) {
        if (currentMonth <= 3) {
            return (currentMonth == 3 && dayOfMonth > 15) ? "M" : "H";
        } else if (currentMonth <= 6) {
            return (currentMonth == 6 && dayOfMonth > 15) ? "U" : "M";
        } else if (currentMonth <= 9) {
            return (currentMonth == 9 && dayOfMonth > 15) ? "Z" : "U";
        } else {
            return (currentMonth == 12 && dayOfMonth > 15) ? "H" : "Z";
        }
    }

    /**
     * Get next month's code for monthly contracts.
     */
    private String getNextMonthCode(int currentMonth) {
        int nextMonth = (currentMonth % 12) + 1;
        return switch (nextMonth) {
            case 1 -> "F";
            case 2 -> "G";
            case 3 -> "H";
            case 4 -> "J";
            case 5 -> "K";
            case 6 -> "M";
            case 7 -> "N";
            case 8 -> "Q";
            case 9 -> "U";
            case 10 -> "V";
            case 11 -> "X";
            case 12 -> "Z";
            default -> "H";
        };
    }

    /**
     * Get Gold (GC) contract month code.
     * Gold trades Feb (G), Apr (J), Jun (M), Aug (Q), Oct (V), Dec (Z).
     */
    private String getGoldMonthCode(int currentMonth) {
        // Find next gold contract month
        if (currentMonth <= 2) return "G";  // February
        if (currentMonth <= 4) return "J";  // April
        if (currentMonth <= 6) return "M";  // June
        if (currentMonth <= 8) return "Q";  // August
        if (currentMonth <= 10) return "V"; // October
        return "Z";  // December
    }

    /**
     * Fetch historical bars from TopstepX API — live-poll wrapper: last 60
     * minutes up to now, delivered to the symbol's listener in chronological
     * order with de-dup against lastBarTimestamp. The HTTP call and JSON
     * parsing live in {@link #fetchBarsRange} (one path, two callers: this
     * poller and the startup backfill).
     */
    private void fetchBars(String symbol, String contractId) {
        try {
            Instant endTime = Instant.now();
            Instant startTime = endTime.minusSeconds(60 * 60);  // 60 minutes for robustness

            // AGENT-05.12: single attempt. The next poll's overlapping 60-min
            // window covers a throttled one, and retries must not stall the poller.
            java.util.List<Candle> parsedCandles = fetchBarsWithRetry(symbol, contractId, startTime, endTime,
                BAR_UNIT_MINUTE, 1, 1).candles;
            if (parsedCandles.isEmpty()) {
                return;
            }

            MarketDataListener listener = marketDataListeners.get(symbol);
            if (listener == null) {
                logger.warn("No listener registered for symbol: {}", symbol);
                return;
            }

            Instant lastTimestamp = lastBarTimestamp.get(symbol);
            int totalBarsReceived = parsedCandles.size();

            logger.info("Received {} bars for {} (last processed: {})",
                totalBarsReceived, symbol, lastTimestamp != null ? lastTimestamp : "none");

            // Sort candles by timestamp ASCENDING (oldest first) for correct indicator processing
            parsedCandles.sort((c1, c2) -> c1.getTimestamp().compareTo(c2.getTimestamp()));

            // Deliver candles in chronological order. AGENT-05 (V5 RC-17):
            // a bar whose listener throws is SKIPPED (logged at ERROR,
            // counted) and lastBarTimestamp still advances past it — the old
            // code aborted the loop before the watermark update, so one bad
            // bar was re-delivered on every poll forever (poison pill).
            DeliveryResult dr = deliverNewBars(symbol, parsedCandles, lastTimestamp, listener::onCandle);
            int newBarsCount = dr.delivered;
            Instant maxTimestamp = dr.watermark;
            if (dr.failed > 0) {
                poisonBarsSkipped.addAndGet(dr.failed);
            }

            // Update lastBarTimestamp to the max delivered timestamp
            if (maxTimestamp != null && (lastTimestamp == null || maxTimestamp.isAfter(lastTimestamp))) {
                lastBarTimestamp.put(symbol, maxTimestamp);
            }

            int skippedBarsCount = totalBarsReceived - newBarsCount;
            if (newBarsCount > 0) {
                logger.info("Delivered {} new candles for {} in chronological order (skipped {} already processed)",
                    newBarsCount, symbol, skippedBarsCount);
            } else if (skippedBarsCount > 0) {
                logger.info("All {} bars for {} already processed (no new data)",
                    skippedBarsCount, symbol);
            }
        } catch (Exception e) {
            logger.error("Error fetching bars for {}: {}", symbol, e.getMessage());
        }
    }

    /** Outcome of one delivery pass (AGENT-05 poison-pill guard). */
    static final class DeliveryResult {
        final int delivered;
        final int failed;
        final Instant watermark;
        DeliveryResult(int delivered, int failed, Instant watermark) {
            this.delivered = delivered;
            this.failed = failed;
            this.watermark = watermark;
        }
    }

    /** Bars skipped because the listener threw on them (telemetry). */
    private final java.util.concurrent.atomic.AtomicLong poisonBarsSkipped = new java.util.concurrent.atomic.AtomicLong();
    /** Fill callbacks that threw and were retried / finally given up on. */
    private final java.util.concurrent.atomic.AtomicLong fillListenerFailures = new java.util.concurrent.atomic.AtomicLong();
    /** Attempts before a terminal-order callback is abandoned (then ERROR + counted). */
    static final int FILL_CALLBACK_ATTEMPTS = 3;

    public long getPoisonBarsSkipped() { return poisonBarsSkipped.get(); }
    public long getFillListenerFailures() { return fillListenerFailures.get(); }

    /**
     * Deliver ascending candles newer than {@code lastTimestamp}. A candle
     * whose delivery throws is skipped (ERROR) and the watermark still
     * advances past it. Pure apart from the consumer; unit-tested.
     */
    static DeliveryResult deliverNewBars(String symbol, java.util.List<Candle> ascending,
                                         Instant lastTimestamp,
                                         java.util.function.Consumer<Candle> consumer) {
        int delivered = 0;
        int failed = 0;
        Instant watermark = lastTimestamp;
        for (Candle candle : ascending) {
            if (lastTimestamp != null && !candle.getTimestamp().isAfter(lastTimestamp)) {
                continue;
            }
            try {
                consumer.accept(candle);
                delivered++;
                logger.info("CANDLE {} | {} | O:{} H:{} L:{} C:{} V:{}",
                    symbol, candle.getTimestamp(), candle.getOpen(), candle.getHigh(),
                    candle.getLow(), candle.getClose(), candle.getVolume());
            } catch (RuntimeException e) {
                failed++;
                logger.error("POISON BAR skipped for {} at {}: {} — watermark advances past it",
                    symbol, candle.getTimestamp(), e.toString(), e);
            }
            if (watermark == null || candle.getTimestamp().isAfter(watermark)) {
                watermark = candle.getTimestamp();
            }
        }
        return new DeliveryResult(delivered, failed, watermark);
    }

    /**
     * Fetch 1m bars for an ARBITRARY [start, end) window and RETURN them.
     * One HTTP + parsing path shared by the live poller ({@link #fetchBars})
     * and the startup backfill. Never touches lastBarTimestamp and never
     * delivers to a listener; returns an empty list (never null) on no-bars
     * responses (market closed) and on HTTP/API error paths.
     */
    private java.util.List<Candle> fetchBarsRange(String symbol, String contractId,
            java.time.Instant start, java.time.Instant end) {
        // Historical default: 1-minute bars. Every pre-V3 caller goes
        // through this overload untouched (Q1 regression guard).
        return fetchBarsRange(symbol, contractId, start, end, BAR_UNIT_MINUTE, 1);
    }

    /**
     * Unit-aware overload (V3 Agent 04): same HTTP + parsing path, with the
     * bar unit/unitNumber as parameters so the TIER-2 HTF backfill can
     * fetch HOUR bars directly instead of replaying tens of thousands of
     * minutes. Never touches lastBarTimestamp, never delivers to a
     * listener.
     */
    private java.util.List<Candle> fetchBarsRange(String symbol, String contractId,
            java.time.Instant start, java.time.Instant end, int unit, int unitNumber) {
        return fetchBarsWithRetry(symbol, contractId, start, end, unit, unitNumber, BARS_MAX_ATTEMPTS).candles;
    }

    /** 10 days hold at most 460 half hours: below the API's 1000 bars per request. */
    private static final java.time.Duration THIRTY_MINUTE_CHUNK = java.time.Duration.ofDays(10);

    /**
     * No 10-day range is without trading, so an empty chunk is a failed request, not a closed market:
     * a history with a silent hole would give wrong averages.
     */
    @Override
    public java.util.List<Candle> fetchThirtyMinuteBars(String symbol, int days) throws Exception {
        String contractId = symbolToContractId.get(symbol);
        if (contractId == null) contractId = searchContract(symbol);
        Instant end = Instant.now();
        java.util.TreeMap<Instant, Candle> bars = new java.util.TreeMap<>();
        for (Instant from = end.minus(java.time.Duration.ofDays(days)); from.isBefore(end); from = from.plus(THIRTY_MINUTE_CHUNK)) {
            Instant to = from.plus(THIRTY_MINUTE_CHUNK).isBefore(end) ? from.plus(THIRTY_MINUTE_CHUNK) : end;
            BarsFetch chunk = fetchBarsWithRetry(symbol, contractId, from, to, BAR_UNIT_MINUTE, 30, BARS_MAX_ATTEMPTS);
            if (chunk.throttled || chunk.candles.isEmpty()) {
                throw new IOException("no 30-minute bars for " + symbol + " from " + from + " to " + to
                        + (chunk.throttled ? " (rate limited)" : ""));
            }
            for (Candle c : chunk.candles) bars.put(c.getTimestamp(), c);
        }
        Instant lastComplete = end.minus(java.time.Duration.ofMinutes(30));
        return java.util.List.copyOf(bars.headMap(lastComplete, true).values());
    }

    // ── AGENT-05.12: HTTP 429 backoff for bar fetches ──────────────────────
    //
    // LIVE 2026-09-29: the 7-day boot backfill got HTTP 429 on 29 MES and 14
    // MGC chunk requests, and a throttled chunk came back as the same empty
    // list as a market-closed chunk, so the backfill silently came up short.

    /** Total attempts for one bar-range fetch, including the first (4 retries). */
    static final int BARS_MAX_ATTEMPTS = 5;

    /** Base backoff for a rate-limited bar fetch (500, 1000, 2000, 4000 ms). */
    static final long BARS_BACKOFF_BASE_MS = 500L;

    /** Ceiling on a single backoff, whatever Retry-After asks for. */
    static final long BARS_BACKOFF_MAX_MS = 8_000L;

    /**
     * Ceiling on the TOTAL backoff sleep across every bar fetch this connector
     * makes, so a throttled boot cannot stall: at most 120 s of added delay in
     * all, across all symbols. Once spent, a 429 is reported THROTTLED at once.
     */
    static final long BARS_BACKOFF_BUDGET_MS = 120_000L;

    /** Sleep hook (tests replace it so no real time passes). */
    interface Sleeper { void sleep(long millis) throws InterruptedException; }

    Sleeper sleeper = Thread::sleep;

    private final java.util.concurrent.atomic.AtomicLong barsBackoffBudgetMs =
        new java.util.concurrent.atomic.AtomicLong(BARS_BACKOFF_BUDGET_MS);

    /** Bar-range fetches that were still throttled after every retry. */
    private final java.util.concurrent.atomic.AtomicLong throttledBarFetches =
        new java.util.concurrent.atomic.AtomicLong();

    public long getThrottledBarFetches() { return throttledBarFetches.get(); }

    /** Remaining backoff budget in ms (telemetry / tests). */
    long getBarsBackoffBudgetRemainingMs() { return barsBackoffBudgetMs.get(); }

    /** Result of one bar-range fetch: the candles, and whether it ended THROTTLED. */
    static final class BarsFetch {
        final java.util.List<Candle> candles;
        final boolean throttled;
        BarsFetch(java.util.List<Candle> candles, boolean throttled) {
            this.candles = candles;
            this.throttled = throttled;
        }
    }

    /**
     * Backoff for a 429: honour {@code Retry-After} (delta-seconds) when the
     * gateway sends one, otherwise exponential on the attempt number. Always
     * clamped to {@link #BARS_BACKOFF_MAX_MS}.
     */
    static long retryAfterMillis(Response response, int attempt) {
        return retryAfterMillis(response != null ? response.header("Retry-After") : null, attempt);
    }

    static long retryAfterMillis(String header, int attempt) {
        if (header != null) {
            try {
                long seconds = Long.parseLong(header.trim());
                if (seconds >= 0) {
                    return Math.min(seconds * 1000L, BARS_BACKOFF_MAX_MS);
                }
            } catch (NumberFormatException ignored) {
                // HTTP-date form, or junk: fall through to exponential backoff.
            }
        }
        long backoff = BARS_BACKOFF_BASE_MS * (1L << Math.min(20, Math.max(0, attempt - 1)));
        return Math.min(backoff, BARS_BACKOFF_MAX_MS);
    }

    /**
     * Fetch a bar range, retrying HTTP 429 up to {@code maxAttempts} total
     * attempts with {@link #retryAfterMillis} backoff drawn from the shared
     * {@link #BARS_BACKOFF_BUDGET_MS}. A range still throttled at the end is
     * logged at ERROR as THROTTLED and flagged in the result — never reported
     * as a successful empty range.
     */
    BarsFetch fetchBarsWithRetry(String symbol, String contractId,
            java.time.Instant start, java.time.Instant end, int unit, int unitNumber, int maxAttempts) {
        for (int attempt = 1; ; attempt++) {
            String[] retryAfter = new String[1];
            java.util.List<Candle> candles = fetchBarsOnce(symbol, contractId, start, end, unit, unitNumber, retryAfter);
            if (candles != null) {
                return new BarsFetch(candles, false);
            }
            // null == HTTP 429
            long wanted = retryAfterMillis(retryAfter[0], attempt);
            long granted = attempt < maxAttempts ? takeBackoffBudget(wanted) : 0L;
            if (granted <= 0) {
                throttledBarFetches.incrementAndGet();
                logger.error("THROTTLED bars for {} ({} -> {}): HTTP 429 after {} attempt(s){} — this range has NO data, "
                        + "it is NOT an empty market", symbol, start, end, attempt,
                    attempt < maxAttempts ? " (backoff budget exhausted)" : "");
                return new BarsFetch(new java.util.ArrayList<>(), true);
            }
            logger.warn("Rate limited (429) fetching bars for {} — attempt {}/{}, retrying in {} ms{}",
                symbol, attempt, maxAttempts, granted,
                retryAfter[0] != null ? " (Retry-After: " + retryAfter[0] + ")" : "");
            try {
                sleeper.sleep(granted);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throttledBarFetches.incrementAndGet();
                logger.error("THROTTLED bars for {} ({} -> {}): interrupted during 429 backoff", symbol, start, end);
                return new BarsFetch(new java.util.ArrayList<>(), true);
            }
        }
    }

    /** Take up to {@code wanted} ms from the shared backoff budget; returns what was granted. */
    private long takeBackoffBudget(long wanted) {
        while (true) {
            long left = barsBackoffBudgetMs.get();
            if (left <= 0) return 0L;
            long grant = Math.min(left, Math.max(1L, wanted));
            if (barsBackoffBudgetMs.compareAndSet(left, left - grant)) return grant;
        }
    }

    /**
     * One HTTP attempt. Returns the parsed candles (possibly empty), or
     * {@code null} when the gateway answered HTTP 429, in which case
     * {@code retryAfterOut[0]} holds its Retry-After header, if any.
     */
    private java.util.List<Candle> fetchBarsOnce(String symbol, String contractId,
            java.time.Instant start, java.time.Instant end, int unit, int unitNumber, String[] retryAfterOut) {
        java.util.List<Candle> parsedCandles = new java.util.ArrayList<>();
        try {
            logger.debug("Fetching bars for {} using contract ID: {} (live={})", symbol, contractId, useLiveData);
            String barsUrl = apiUrl + "/History/retrieveBars";

            Map<String, Object> requestMap = new HashMap<>();
            requestMap.put("contractId", contractId);
            requestMap.put("live", useLiveData);  // Use auto-detected live flag
            requestMap.put("startTime", start.toString());
            requestMap.put("endTime", end.toString());
            requestMap.put("unit", unit);
            requestMap.put("unitNumber", unitNumber);
            requestMap.put("limit", 1000);
            requestMap.put("includePartialBar", false);  // Exclude partial bars for cleaner data

            String requestBody = objectMapper.writeValueAsString(requestMap);

            Request request = new Request.Builder()
                .url(barsUrl)
                .header("Authorization", "Bearer " + token())
                .post(jsonBody(requestBody))
                .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.code() == 429) {
                    retryAfterOut[0] = response.header("Retry-After");
                    return null;
                }
                if (!response.isSuccessful()) {
                    String body = response.body() != null ? response.body().string() : "No body";
                    logger.error("HTTP error fetching bars for {}: {} - {}", symbol, response.code(), body);
                    return parsedCandles;
                }

                String responseBody = response.body().string();
                JsonNode json = objectMapper.readTree(responseBody);

                // CRITICAL: Check success and errorCode FIRST before parsing bars
                boolean success = json.path("success").asBoolean(true);  // Default true if not present
                int errorCode = json.path("errorCode").asInt(0);
                String errorMessage = json.path("errorMessage").asText(null);

                if (!success || errorCode != 0) {
                    logger.error("API ERROR fetching bars for {}: errorCode={}, errorMessage='{}', contractId={}, live={}",
                        symbol, errorCode, errorMessage, contractId, useLiveData);

                    // Provide actionable error messages based on error code
                    if (errorCode == 1) {
                        logger.error("ErrorCode 1 typically means: Invalid contract ID or account not authorized for this contract.");
                        logger.error("Try: 1) Verify contract ID exists 2) Check if account is SIM vs LIVE 3) Verify API permissions");
                    }
                    return parsedCandles;
                }

                // Extract bars array
                JsonNode bars = json.has("bars") ? json.get("bars") : json;
                if (bars == null || bars.isNull() || !bars.isArray() || bars.isEmpty()) {
                    // This is normal during market closed hours - log at debug level
                    logger.debug("No bars returned for {} (market may be closed)", symbol);
                    return parsedCandles;
                }

                for (JsonNode bar : bars) {
                    try {
                        // Parse timestamp - try different field names
                        Instant timestamp;
                        if (bar.has("t")) {
                            timestamp = Instant.parse(bar.get("t").asText());
                        } else if (bar.has("timestamp")) {
                            timestamp = Instant.parse(bar.get("timestamp").asText());
                        } else if (bar.has("time")) {
                            timestamp = Instant.ofEpochMilli(bar.get("time").asLong());
                        } else {
                            logger.warn("No timestamp in bar for {}: {}", symbol, bar);
                            continue;
                        }

                        // Parse OHLCV - try different field names
                        double open = getDoubleField(bar, "o", "open");
                        double high = getDoubleField(bar, "h", "high");
                        double low = getDoubleField(bar, "l", "low");
                        double close = getDoubleField(bar, "c", "close");
                        long volume = getLongField(bar, "v", "volume");

                        // Create candle and add to list
                        Candle candle = new Candle(symbol, timestamp, open, high, low, close, volume);
                        parsedCandles.add(candle);

                    } catch (Exception e) {
                        // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
                        logger.error("Error parsing bar for {}: {}", symbol, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            // AGENT-05: swallowed on the signal->order path (DIAGNOSIS_V5 §5) — log ERROR + EngineTelemetry.error(site, e) counter
            logger.error("Error fetching bars for {}: {}", symbol, e.getMessage());
        }
        return parsedCandles;
    }

    private double getDoubleField(JsonNode node, String... fieldNames) {
        for (String name : fieldNames) {
            if (node.has(name)) {
                return node.get(name).asDouble();
            }
        }
        return 0.0;
    }

    private long getLongField(JsonNode node, String... fieldNames) {
        for (String name : fieldNames) {
            if (node.has(name)) {
                return node.get(name).asLong();
            }
        }
        return 0L;
    }

    /**
     * Round a price to the nearest valid tick size for the given symbol.
     * CRITICAL: Prices not aligned to tick size will be REJECTED by the exchange.
     *
     * @param symbol The trading symbol (e.g., "GC", "ES", "NQ")
     * @param price The raw price to round
     * @return The price rounded to the nearest tick
     */
    private double roundToTickSize(String symbol, double price) {
        Double tickSize = TICK_SIZES.get(symbol.toUpperCase());

        if (tickSize == null) {
            // Unknown symbol - log warning and return as-is (may fail at exchange)
            logger.warn("Unknown tick size for symbol: {} - price {} not rounded", symbol, price);
            return price;
        }

        // Round to nearest tick
        // Formula: round(price / tickSize) * tickSize
        double ticks = Math.round(price / tickSize);
        double roundedPrice = ticks * tickSize;

        // Handle floating point precision by rounding to appropriate decimal places
        int decimalPlaces = getDecimalPlaces(tickSize);
        double multiplier = Math.pow(10, decimalPlaces);
        roundedPrice = Math.round(roundedPrice * multiplier) / multiplier;

        if (Math.abs(roundedPrice - price) > 0.0000001) {
            logger.info("Price aligned to tick size: {} {} -> {} (tick={})",
                symbol, price, roundedPrice, tickSize);
        }

        return roundedPrice;
    }

    /**
     * Get the number of decimal places for a tick size.
     */
    private int getDecimalPlaces(double tickSize) {
        String tickStr = String.valueOf(tickSize);
        int decimalIndex = tickStr.indexOf('.');
        if (decimalIndex < 0) {
            return 0;
        }
        // Count digits after decimal, excluding trailing zeros in scientific notation
        String afterDecimal = tickStr.substring(decimalIndex + 1);
        // Handle scientific notation (e.g., 5.0E-5)
        if (afterDecimal.contains("E") || afterDecimal.contains("e")) {
            // Parse the exponent
            int eIndex = afterDecimal.toUpperCase().indexOf('E');
            int exp = Integer.parseInt(afterDecimal.substring(eIndex + 1));
            return Math.abs(exp) + eIndex;
        }
        return afterDecimal.length();
    }

    /**
     * Start heartbeat to periodically refresh token if needed.
     */
    private void startHeartbeat() {
        heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (connected) {
                // Re-authenticate periodically to keep token fresh (every 30 minutes)
                try {
                    authenticate();
                    logger.debug("Token refreshed successfully");
                } catch (Exception e) {
                    logger.error("Failed to refresh token: {}", e.getMessage());
                }
            }
        }, 30, 30, TimeUnit.MINUTES);
    }

    /**
     * Start polling for market data.
     */
    private void startMarketDataPolling(String symbol, String contractId) {
        logger.info("Starting market data polling for {} (contract: {}), interval: {}s",
            symbol, contractId, POLL_INTERVAL_SECONDS);

        // ── STARTUP BACKFILL ─────────────────────────────────────────
        // Warm the entire pipeline (HTF bias, PDH/PDL, raid levels,
        // ChartEngine) with BACKFILL_DAYS of 1m history, replayed through
        // the SAME listener path as live data. lastBarTimestamp is set to
        // the last replayed bar so the live poller resumes with zero
        // duplicates. Runs at most once per symbol per process.
        if (backfilledSymbols.add(symbol)) {
            MarketDataListener backfillListener = marketDataListeners.get(symbol);
            if (backfillListener != null) {
                logger.info("Starting historical backfill for {} ({} days, -Dbackfill.days)",
                    symbol, BACKFILL_DAYS);
                java.util.concurrent.atomic.AtomicInteger throttledChunks = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.atomic.AtomicInteger chunks = new java.util.concurrent.atomic.AtomicInteger();
                com.topstep.trading.chart.HistoricalBackfill.run(
                        symbol,
                        BACKFILL_DAYS,
                        (start, end) -> {
                            chunks.incrementAndGet();
                            BarsFetch f = fetchBarsWithRetry(symbol, contractId, start, end,
                                    BAR_UNIT_MINUTE, 1, BARS_MAX_ATTEMPTS);
                            if (f.throttled) throttledChunks.incrementAndGet();
                            return f.candles;
                        },
                        backfillListener::onCandle,
                        ts -> lastBarTimestamp.put(symbol, ts));
                if (throttledChunks.get() > 0) {
                    logger.error("[Backfill] {}: {} of {} chunk(s) THROTTLED (HTTP 429) after retries — "
                            + "backfill is INCOMPLETE, those ranges have no data", symbol,
                            throttledChunks.get(), chunks.get());
                }
            } else {
                logger.warn("No listener registered for {} — skipping historical backfill", symbol);
            }
        }

        // ── TIER 2: HTF SEED (V3 Agent 04) ───────────────────────────
        // Weeks of H1 bars fetched DIRECTLY (hour unit) and delivered ONLY
        // to the aggregation layer's seeding API — never through
        // listener.onCandle, never into ChartEngine or lastBarTimestamp
        // (Critical Rule 8). Failure is NON-FATAL: the engine ran without
        // D1 yesterday; a failed seed degrades to ABSTAINs, never a crash.
        if (htfSeededSymbols.add(symbol)) {
            try {
                seedHigherTimeframes(symbol, contractId);
            } catch (Exception e) {
                logger.warn("[HTF-Backfill {}] non-fatal failure: {} — continuing without HTF depth",
                        symbol, e.getMessage());
            }
        }

        // Initial fetch immediately
        logger.info("Performing initial fetch for {}", symbol);
        fetchBars(symbol, contractId);

        // Schedule periodic polling and store the future for cancellation
        java.util.concurrent.ScheduledFuture<?> future = marketDataPoller.scheduleAtFixedRate(
            () -> {
                logger.debug("Polling market data for {} (scheduled)", symbol);
                // AGENT-05.12: follow a rebinding made by the entry guard when
                // the broker replaces a calendar-guessed contract id.
                fetchBars(symbol, symbolToContractId.getOrDefault(symbol, contractId));
            },
            POLL_INTERVAL_SECONDS,
            POLL_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );
        symbolPollers.put(symbol, future);
    }

    @Override
    public void disconnect() {
        if (session != null) {   // V8: this account leaves; the session, its login and its polls stay for the others
            logger.info("Disconnecting account {} from the shared session...", accountId);
            connected = false;
            for (String symbol : new java.util.ArrayList<>(childListeners.keySet())) unsubscribeMarketData(symbol);
            marketDataPoller.shutdown();
            heartbeatScheduler.shutdown();
            orderStatusPoller.shutdown();
            try {
                orderStatusPoller.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            orderListeners.clear();
            symbolToContractId.clear();
            pendingOrders.clear();
            logger.info("Account {} disconnected from the shared session", accountId);
            return;
        }
        logger.info("Disconnecting from Topstep...");

        connected = false;
        fanouts.clear();

        // Shutdown schedulers
        marketDataPoller.shutdown();
        heartbeatScheduler.shutdown();
        orderStatusPoller.shutdown();

        try {
            marketDataPoller.awaitTermination(5, TimeUnit.SECONDS);
            heartbeatScheduler.awaitTermination(5, TimeUnit.SECONDS);
            orderStatusPoller.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Clear state
        marketDataListeners.clear();
        orderListeners.clear();
        symbolToContractId.clear();
        lastBarTimestamp.clear();
        pendingOrders.clear();

        logger.info("Disconnected from Topstep");
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public void subscribeMarketData(String symbol, MarketDataListener listener) {
        if (session != null) {   // V8: one poll per symbol per login; the session fans it out
            childListeners.computeIfAbsent(symbol, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(listener);
            session.subscribeMarketData(symbol, listener);
            subscriptionStatus.put(symbol, session.isSubscriptionActive(symbol));
            String contractId = session.symbolToContractId.get(symbol);
            if (contractId != null) symbolToContractId.put(symbol, contractId);
            return;
        }
        logger.info("Subscribing to market data for: {}", symbol);

        // V8: the first subscriber of a symbol starts the poll (after the synchronous backfill, as before); a later one
        // (another account's engine) gets everything delivered so far replayed, then hears the live candles.
        FanOut existing = fanouts.get(symbol);
        if (existing != null && marketDataListeners.get(symbol) == existing) {
            existing.addLate(listener);
            logger.info("Subscribed a second listener to {} (shared poll, {} candles replayed)", symbol, existing.delivered.size());
            return;
        }
        FanOut fan = new FanOut(symbol);
        fan.targets.add(listener);
        fanouts.put(symbol, fan);
        marketDataListeners.put(symbol, fan);

        // Search for contract ID and start polling
        try {
            String contractId = searchContract(symbol);
            symbolToContractId.put(symbol, contractId);
            subscriptionStatus.put(symbol, true);
            startMarketDataPolling(symbol, contractId);
            logger.info("Successfully subscribed to market data for {} (contract: {})", symbol, contractId);
        } catch (Exception e) {
            logger.error("Failed to subscribe to market data for {}: {}", symbol, e.getMessage());
            subscriptionStatus.put(symbol, false);
            fanouts.remove(symbol);
            marketDataListeners.remove(symbol);
            listener.onError(symbol, e);
            // CRITICAL: Throw exception so caller knows subscription failed
            throw new RuntimeException("Subscription failed for " + symbol + ": " + e.getMessage(), e);
        }
    }

    /** V8: a child's listener leaves the session's fan-out; the poll stops when nobody listens any more. */
    private void unsubscribeShared(String symbol, MarketDataListener listener) {
        FanOut fan = fanouts.get(symbol);
        if (fan == null) return;
        if (fan.remove(listener)) unsubscribeMarketData(symbol);
    }

    /**
     * Check if a symbol subscription is active.
     */
    public boolean isSubscriptionActive(String symbol) {
        return subscriptionStatus.getOrDefault(symbol, false);
    }

    @Override
    public void unsubscribeMarketData(String symbol) {
        if (session != null) {   // V8: only this account's listeners leave; the session keeps polling for the others
            for (MarketDataListener l : new java.util.ArrayList<>(childListeners.getOrDefault(symbol, java.util.List.of()))) {
                session.unsubscribeShared(symbol, l);
            }
            childListeners.remove(symbol);
            symbolToContractId.remove(symbol);
            subscriptionStatus.remove(symbol);
            return;
        }
        logger.info("Unsubscribing from market data for: {}", symbol);
        fanouts.remove(symbol);

        // Cancel the scheduled poller task for this symbol
        java.util.concurrent.ScheduledFuture<?> future = symbolPollers.remove(symbol);
        if (future != null) {
            future.cancel(false);  // Don't interrupt if running
            logger.info("Cancelled market data polling task for: {}", symbol);
        }

        marketDataListeners.remove(symbol);
        symbolToContractId.remove(symbol);
        lastBarTimestamp.remove(symbol);
        subscriptionStatus.remove(symbol);
    }

    @Override
    public String submitOrder(Order order, OrderListener listener) throws Exception {
        logger.info("Submitting order: {} {} {} @ {}",
            order.getSide(), order.getQuantity(), order.getSymbol(), order.getPrice());

        // Get contract ID for symbol
        String contractId = symbolToContractId.get(order.getSymbol());
        if (contractId == null) {
            contractId = searchContract(order.getSymbol());
            symbolToContractId.put(order.getSymbol(), contractId);
        }

        // Get account ID (numeric)
        String numericAccountId = getNumericAccountId();

        // Generate order ID
        String clientOrderId = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        order.setOrderId(clientOrderId);

        // Register listener
        orderListeners.put(clientOrderId, listener);

        // Build order request for TopstepX
        String orderUrl = apiUrl + "/Order/place";

        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put("accountId", Integer.parseInt(numericAccountId));
        orderMap.put("contractId", contractId);
        // ProjectX Gateway: type 1=Limit, 2=Market (per official docs)
        orderMap.put("type", order.getType() == OrderType.MARKET ? 2 : 1);
        // ProjectX Gateway: side 0=Buy/Bid, 1=Sell/Ask (per official docs)
        orderMap.put("side", order.getSide() == OrderSide.BUY ? 0 : 1);
        orderMap.put("size", order.getQuantity());

        // CRITICAL: Validate and include limit price for LIMIT orders
        if (order.getType() == OrderType.LIMIT) {
            if (order.getLimitPrice() == null || order.getLimitPrice() <= 0) {
                orderListeners.remove(clientOrderId);
                throw new IllegalArgumentException("LIMIT order requires a valid limit price, got: " + order.getLimitPrice());
            }
            // CRITICAL: Round limit price to tick size to prevent rejection
            double alignedLimitPrice = roundToTickSize(order.getSymbol(), order.getLimitPrice());
            orderMap.put("limitPrice", alignedLimitPrice);
        }

        String orderBody = objectMapper.writeValueAsString(orderMap);
        logger.info("Order request body: {}", orderBody);

        Request request = new Request.Builder()
            .url(orderUrl)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(orderBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                orderListeners.remove(clientOrderId);
                throw new IOException("Order submission failed: " + response.code() + " - " + body);
            }

            String responseBody = response.body().string();
            logger.info("Order response: {}", responseBody);
            JsonNode json = objectMapper.readTree(responseBody);

            // Check if order was successful - CRITICAL: Default to false for safety
            boolean success;
            if (json.has("success")) {
                success = json.get("success").asBoolean();
            } else {
                // If no explicit success field, check for orderId presence as implicit success
                success = json.has("orderId") || json.has("id");
                if (!success) {
                    logger.warn("API response missing 'success' field and no order ID found: {}", responseBody);
                }
            }
            if (!success) {
                String errorMsg = json.has("errorMessage") ? json.get("errorMessage").asText() : "Unknown error";
                int errorCode = json.has("errorCode") ? json.get("errorCode").asInt() : -1;
                orderListeners.remove(clientOrderId);
                throw new IOException("Order rejected by TopstepX: " + errorMsg + " (code: " + errorCode + ")");
            }

            // Get server order ID
            String serverId = clientOrderId;
            boolean hasServerAssignedId = false;
            if (json.has("orderId") && !json.get("orderId").isNull()) {
                serverId = json.get("orderId").asText();
                hasServerAssignedId = true;
                if (!serverId.equals(clientOrderId)) {
                    orderListeners.remove(clientOrderId);
                    orderListeners.put(serverId, listener);
                    order.setOrderId(serverId);
                }
            } else if (json.has("id") && !json.get("id").isNull()) {
                serverId = json.get("id").asText();
                hasServerAssignedId = true;
                orderListeners.remove(clientOrderId);
                orderListeners.put(serverId, listener);
                order.setOrderId(serverId);
            }

            if (!hasServerAssignedId) {
                logger.warn("API response did not include server-assigned order ID. Order {} may not be cancellable. Response: {}",
                    clientOrderId, responseBody);
            }

            orderPlaced(serverId);
            logger.info("Order submitted successfully: {} (server-assigned={})", serverId, hasServerAssignedId);

            // CRITICAL: Track order in pendingOrders for fill status polling
            // This enables the polling mechanism to detect fills and trigger callbacks
            PendingOrder pending = new PendingOrder(
                serverId,
                order.getSymbol(),
                order.getQuantity(),
                order.getSide(),
                order.getLimitPrice() != null ? order.getLimitPrice() : 0.0,
                listener
            );
            pendingOrders.put(serverId, pending);
            logger.info("Order {} added to pending orders for fill tracking", serverId);

            // Notify listener of submission
            listener.onOrderSubmitted(order);

            return serverId;
        }
    }

    /**
     * Submit a stop loss order (Stop Market) for position protection.
     * ProjectX Gateway: type 4 = Stop Market
     *
     * @param symbol The trading symbol
     * @param side The order side (opposite of position - SELL for long positions, BUY for short)
     * @param quantity Number of contracts
     * @param stopPrice The stop trigger price
     * @param listener Callback for order updates
     * @return The order ID
     */
    @Override
    public String submitStopOrder(String symbol, OrderSide side, int quantity, double stopPrice,
                                  OrderListener listener) throws Exception {
        // CRITICAL: Round stop price to tick size to prevent rejection
        double alignedStopPrice = roundToTickSize(symbol, stopPrice);

        logger.info("Submitting STOP order: {} {} {} @ stop {} (aligned from {})",
            side, quantity, symbol, alignedStopPrice, stopPrice);

        // Get contract ID for symbol
        String contractId = symbolToContractId.get(symbol);
        if (contractId == null) {
            contractId = searchContract(symbol);
            symbolToContractId.put(symbol, contractId);
        }

        // Get numeric account ID
        String numericAccountId = getNumericAccountId();

        // Build stop order request
        // ProjectX Gateway: type 4 = Stop Market
        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put("accountId", Integer.parseInt(numericAccountId));
        orderMap.put("contractId", contractId);
        orderMap.put("type", 4);  // Stop Market
        orderMap.put("side", side == OrderSide.BUY ? 0 : 1);
        orderMap.put("size", quantity);
        orderMap.put("stopPrice", alignedStopPrice);

        String orderBody = objectMapper.writeValueAsString(orderMap);
        logger.info("Stop order request body: {}", orderBody);

        String orderUrl = apiUrl + "/Order/place";
        Request request = new Request.Builder()
            .url(orderUrl)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(orderBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Stop order submission failed: " + response.code() + " - " + body);
            }

            String responseBody = response.body().string();
            logger.info("Stop order response: {}", responseBody);
            JsonNode json = objectMapper.readTree(responseBody);

            boolean success = json.has("success") ? json.get("success").asBoolean() : json.has("orderId");
            if (!success) {
                String errorMsg = json.has("errorMessage") ? json.get("errorMessage").asText() : "Unknown error";
                throw new IOException("Stop order rejected: " + errorMsg);
            }

            String orderId = json.has("orderId") ? json.get("orderId").asText() :
                             (json.has("id") ? json.get("id").asText() : "unknown");
            orderPlaced(orderId);
            logger.info("Stop order submitted successfully: {}", orderId);

            // CRITICAL: Track stop order in pendingOrders for fill status polling
            if (listener != null) {
                orderListeners.put(orderId, listener);
                PendingOrder pending = new PendingOrder(
                    orderId,
                    symbol,
                    quantity,
                    side,
                    stopPrice,
                    listener
                );
                pendingOrders.put(orderId, pending);
                logger.info("Stop order {} added to pending orders for fill tracking", orderId);
            }

            return orderId;
        }
    }

    /**
     * Submit a take profit order (Limit) for position exit.
     *
     * @param symbol The trading symbol
     * @param side The order side (opposite of position - SELL for long positions, BUY for short)
     * @param quantity Number of contracts
     * @param limitPrice The limit price for take profit
     * @param listener Callback for order updates
     * @return The order ID
     */
    @Override
    public String submitTakeProfitOrder(String symbol, OrderSide side, int quantity, double limitPrice,
                                        OrderListener listener) throws Exception {
        // CRITICAL: Round limit price to tick size to prevent rejection
        double alignedLimitPrice = roundToTickSize(symbol, limitPrice);

        logger.info("Submitting TAKE PROFIT order: {} {} {} @ limit {} (aligned from {})",
            side, quantity, symbol, alignedLimitPrice, limitPrice);

        // Get contract ID for symbol
        String contractId = symbolToContractId.get(symbol);
        if (contractId == null) {
            contractId = searchContract(symbol);
            symbolToContractId.put(symbol, contractId);
        }

        // Get numeric account ID
        String numericAccountId = getNumericAccountId();

        // Build limit order request
        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put("accountId", Integer.parseInt(numericAccountId));
        orderMap.put("contractId", contractId);
        orderMap.put("type", 1);  // Limit
        orderMap.put("side", side == OrderSide.BUY ? 0 : 1);
        orderMap.put("size", quantity);
        orderMap.put("limitPrice", alignedLimitPrice);

        String orderBody = objectMapper.writeValueAsString(orderMap);
        logger.info("Take profit order request body: {}", orderBody);

        String orderUrl = apiUrl + "/Order/place";
        Request request = new Request.Builder()
            .url(orderUrl)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(orderBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Take profit order submission failed: " + response.code() + " - " + body);
            }

            String responseBody = response.body().string();
            logger.info("Take profit order response: {}", responseBody);
            JsonNode json = objectMapper.readTree(responseBody);

            boolean success = json.has("success") ? json.get("success").asBoolean() : json.has("orderId");
            if (!success) {
                String errorMsg = json.has("errorMessage") ? json.get("errorMessage").asText() : "Unknown error";
                throw new IOException("Take profit order rejected: " + errorMsg);
            }

            String orderId = json.has("orderId") ? json.get("orderId").asText() :
                             (json.has("id") ? json.get("id").asText() : "unknown");
            orderPlaced(orderId);
            logger.info("Take profit order submitted successfully: {}", orderId);

            // CRITICAL: Track take profit order in pendingOrders for fill status polling
            if (listener != null) {
                orderListeners.put(orderId, listener);
                PendingOrder pending = new PendingOrder(
                    orderId,
                    symbol,
                    quantity,
                    side,
                    limitPrice,
                    listener
                );
                pendingOrders.put(orderId, pending);
                logger.info("Take profit order {} added to pending orders for fill tracking", orderId);
            }

            return orderId;
        }
    }

    /**
     * Get the numeric account ID for the configured account.
     * Resolved strictly (exact match) and cached — see resolveAccountNode().
     */
    private String getNumericAccountId() throws Exception {
        String cached = cachedNumericAccountId;
        if (cached != null) {
            return cached;
        }
        JsonNode account = resolveAccountNode();
        return account.get("id").asText();
    }

    /**
     * Fetch active accounts and return the one whose name or numeric id
     * EXACTLY matches the configured accountId.
     *
     * Fuzzy matching (contains / single-account fallback) is deliberately
     * not supported: a Topstep login routinely has several active accounts
     * (practice + combines) and a loose match can route live orders to the
     * wrong one. If the configured account is not found, or
     * {@link TopstepAccountGuard} refuses it, this throws and no order can be sent.
     */
    private JsonNode resolveAccountNode() throws Exception {
        String accountUrl = apiUrl + "/Account/search";
        String requestBody = objectMapper.writeValueAsString(Map.of(
            "onlyActiveAccounts", true
        ));

        Request request = new Request.Builder()
            .url(accountUrl)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(requestBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Account search failed: " + response.code() + " - " + body);
            }

            String responseBody = response.body().string();
            JsonNode json = objectMapper.readTree(responseBody);
            JsonNode accounts = json.has("accounts") ? json.get("accounts") : json;

            if (!accounts.isArray() || accounts.size() == 0) {
                throw new IOException("No active accounts returned by TopstepX");
            }

            java.util.List<String> available = new java.util.ArrayList<>();
            for (JsonNode account : accounts) {
                String accId = account.has("id") ? account.get("id").asText() : "";
                String accName = account.has("name") ? account.get("name").asText() : "";
                available.add(accName + " (id=" + accId + ")");

                if (!accName.equals(accountId) && !accId.equals(accountId)) {
                    continue;
                }
                if (accId.isEmpty()) {
                    throw new IOException("Account " + accName + " matched but has no numeric id");
                }

                TopstepAccountGuard.require(account);

                cachedNumericAccountId = accId;
                tradedAccount = account;
                logger.info("Resolved trading account: {} (id={}, {})", accName, accId,
                    TopstepAccountGuard.describePolicy());
                return account;
            }

            throw new IOException("Configured account '" + accountId
                + "' not found among active accounts: " + available);
        }
    }

    @Override
    public void cancelOrder(String orderId) throws Exception {
        logger.info("Cancelling order: {}", orderId);

        // Skip cancellation for orders without a valid server-assigned ID
        // This can happen when API response didn't include orderId/id fields
        if (orderId == null || orderId.isEmpty()) {
            logger.error("ERROR cannot cancel order with null or empty ID - order may not have been submitted to server");
            throw new IllegalArgumentException("cancelOrder: null/empty order id");
        }

        // Parse order ID - must be numeric (server-assigned ID)
        long numericOrderId;
        try {
            numericOrderId = Long.parseLong(orderId);
        } catch (NumberFormatException e) {
            // Order has a client-generated ID (ORD-xxx or UUID), not a server-assigned numeric ID
            // This means the server never acknowledged the order or didn't return an ID
            logger.error("ERROR cannot cancel order with non-numeric ID '{}' - order may not have server acknowledgment. " +
                "Removing from local tracking only.", orderId);
            // Remove from listeners since we can't cancel it on the server
            orderListeners.remove(orderId);
            pendingOrders.remove(orderId);
            return;
        }

        // Get numeric account ID (required by ProjectX Gateway)
        String numericAccountId = getNumericAccountId();

        String cancelUrl = apiUrl + "/Order/cancel";
        // ProjectX Gateway requires both accountId and orderId for cancellation
        Map<String, Object> cancelMap = new HashMap<>();
        cancelMap.put("accountId", Integer.parseInt(numericAccountId));
        cancelMap.put("orderId", numericOrderId);
        String cancelBody = objectMapper.writeValueAsString(cancelMap);

        Request request = new Request.Builder()
            .url(cancelUrl)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(cancelBody))
            .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Order cancellation failed: " + response.code() + " - " + body);
            }
            // AGENT-05 (V5 RC-17): HTTP 200 with success=false is a FAILED
            // cancel — fail loudly instead of reporting success.
            String cancelResponse = response.body() != null ? response.body().string() : "";
            if (!cancelResponse.isBlank()) {
                JsonNode cj = objectMapper.readTree(cancelResponse);
                boolean ok = !cj.has("success") || cj.get("success").asBoolean();
                int code = cj.path("errorCode").asInt(0);
                if (!ok || code != 0) {
                    String msg = cj.has("errorMessage") ? cj.get("errorMessage").asText() : "Unknown error";
                    if (code == CANCEL_CODE_ORDER_NOT_FOUND || code == CANCEL_CODE_NOT_WORKING) {
                        // AGENT-05.11: the order is not open at the broker any
                        // more (already cancelled / filled). This is NOT "still
                        // working" — callers treat it as already gone and
                        // confirm with searchOpenOrders().
                        throw new OrderNotWorkingException(orderId, code, msg);
                    }
                    throw new IOException("Order cancellation rejected by TopstepX: " + msg + " (code: " + code + ")");
                }
            }

            logger.info("Order cancelled successfully: {}", orderId);

            // Notify listener. AGENT-05.11 (LIVE 2026-09-29 11:44:17): this
            // used to build a placeholder Order with quantity(0), which the
            // Order builder rejects ("Order quantity must be positive, got:
            // 0"). The exception escaped cancelOrder AFTER the broker had
            // cancelled the stop, so BracketOrderManager believed the cancel
            // failed, placed no replacement and logged "old stop kept
            // working" while the position had no stop. A listener
            // notification can never turn a broker-confirmed cancel into a
            // failure again.
            OrderListener listener = orderListeners.remove(orderId);
            if (listener != null) {
                try {
                    PendingOrder p = pendingOrders.get(orderId);
                    Order placeholder = Order.builder()
                        .orderId(orderId)
                        .symbol(p != null ? p.symbol : "UNKNOWN")
                        .side(p != null && p.side != null ? p.side : OrderSide.BUY)
                        .type(OrderType.MARKET)
                        .quantity(p != null && p.quantity > 0 ? p.quantity : 1)
                        .build();
                    listener.onOrderCanceled(placeholder);
                } catch (RuntimeException e) {
                    logger.error("ERROR in cancel listener for order {} (the broker DID cancel it): {}",
                        orderId, e.toString(), e);
                }
            }
        }
    }

    // ── AGENT-05.11: broker-side view (Order/searchOpen, Position/searchOpen) ──

    /** ProjectX cancel error code: order not found. */
    public static final int CANCEL_CODE_ORDER_NOT_FOUND = 2;
    /**
     * Cancel error code 5 — observed LIVE (2026-09-29 11:44:17) when
     * cancelling an order the broker had already cancelled. Treated as "the
     * order is not working"; callers confirm with {@link #searchOpenOrders()}.
     */
    public static final int CANCEL_CODE_NOT_WORKING = 5;

    /**
     * Positions and working orders for the configured account, straight from
     * the broker (POST /Position/searchOpen + POST /Order/searchOpen).
     * Throws when either call fails — callers must never infer broker state
     * from a failed query.
     */
    @Override
    public BrokerSnapshot fetchBrokerSnapshot() throws Exception {
        return new BrokerSnapshot(searchOpenPositions(), searchOpenOrders());
    }

    /** Working orders for the account (POST /Order/searchOpen). */
    public java.util.List<BrokerOrder> searchOpenOrders() throws Exception {
        return parseOpenOrders(postAccountQuery("/Order/searchOpen"));
    }

    /** Open positions for the account (POST /Position/searchOpen). */
    public java.util.List<BrokerPosition> searchOpenPositions() throws Exception {
        return parseOpenPositions(postAccountQuery("/Position/searchOpen"));
    }

    java.util.List<BrokerOrder> parseOpenOrders(JsonNode json) {
        JsonNode arr = json.has("orders") ? json.get("orders") : json;
        java.util.List<BrokerOrder> out = new java.util.ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode o : arr) {
            String id = o.hasNonNull("id") ? o.get("id").asText()
                : (o.hasNonNull("orderId") ? o.get("orderId").asText() : null);
            if (id == null) continue;
            int status = o.path("status").asInt(1);
            if (status != 1 && status != 6) continue; // 1=Open, 6=Pending; the rest are terminal
            String contractId = o.path("contractId").asText("");
            out.add(new BrokerOrder(id, symbolForContract(contractId), contractId,
                o.path("type").asInt(0),
                o.path("side").asInt(0) == 0 ? OrderSide.BUY : OrderSide.SELL,
                o.path("size").asInt(0),
                o.hasNonNull("stopPrice") ? o.get("stopPrice").asDouble() : Double.NaN,
                o.hasNonNull("limitPrice") ? o.get("limitPrice").asDouble() : Double.NaN));
        }
        return out;
    }

    java.util.List<BrokerPosition> parseOpenPositions(JsonNode json) {
        JsonNode arr = json.has("positions") ? json.get("positions") : json;
        java.util.List<BrokerPosition> out = new java.util.ArrayList<>();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode p : arr) {
            int size = Math.abs(p.path("size").asInt(0));
            if (size <= 0) continue;
            String contractId = p.path("contractId").asText("");
            // ProjectX PositionType: 1=Long, 2=Short
            boolean isLong = p.path("type").asInt(1) == 1;
            out.add(new BrokerPosition(symbolForContract(contractId), contractId, isLong, size,
                p.path("averagePrice").asDouble(0.0)));
        }
        return out;
    }

    private JsonNode postAccountQuery(String path) throws Exception {
        return postAccountQuery(path, getNumericAccountId());
    }

    // ── V8 (docs/v8/MULTI_ACCOUNT_SPEC.md 3.1): read-only view of EVERY account under the login ──

    /** One account as {@code /Account/search} lists it. */
    public record AccountSummary(String id, String name, boolean canTrade, boolean simulated, double balance) {}

    /**
     * Every active account under the login (read only; nothing is resolved or guarded here). The fleet reconcile uses
     * it so that an account the engine does not trade still counts for the hedge interlock.
     */
    public java.util.List<AccountSummary> searchAccounts() throws Exception {
        JsonNode accounts = fetchActiveAccounts();
        java.util.List<AccountSummary> out = new java.util.ArrayList<>();
        for (JsonNode a : accounts) {
            if (!a.hasNonNull("id")) continue;
            AccountSummary s = new AccountSummary(a.get("id").asText(), a.path("name").asText(""), a.path("canTrade").asBoolean(false),
                a.path("simulated").asBoolean(false), a.path("balance").asDouble(Double.NaN));
            out.add(s);
            if (!Double.isNaN(s.balance())) {   // V8: the fleet read-outs of an account no engine runs (NONE)
                root().lastBalances.put(s.id(), s.balance());
                if (!s.name().isEmpty()) root().lastBalances.put(s.name(), s.balance());
            }
        }
        return out;
    }

    /** V8: the balance of any account under the login as of the last {@link #searchAccounts()}, NaN when unknown. */
    public double lastKnownBalance(String accountIdOrName) {
        Double b = accountIdOrName == null ? null : root().lastBalances.get(accountIdOrName);
        return b == null ? Double.NaN : b;
    }

    /** Open positions of every account under the login, by numeric account id (POST /Position/searchOpen per account). */
    public Map<String, java.util.List<BrokerPosition>> searchOpenPositionsAllAccounts() throws Exception {
        Map<String, java.util.List<BrokerPosition>> out = new java.util.LinkedHashMap<>();
        for (AccountSummary a : searchAccounts()) {
            out.put(a.id(), parseOpenPositions(postAccountQuery("/Position/searchOpen", a.id())));
        }
        return out;
    }

    /** Working orders of every account under the login, by numeric account id (POST /Order/searchOpen per account). */
    public Map<String, java.util.List<BrokerOrder>> searchOpenOrdersAllAccounts() throws Exception {
        Map<String, java.util.List<BrokerOrder>> out = new java.util.LinkedHashMap<>();
        for (AccountSummary a : searchAccounts()) {
            out.put(a.id(), parseOpenOrders(postAccountQuery("/Order/searchOpen", a.id())));
        }
        return out;
    }

    /**
     * What the fleet ledger reconciles with: positions and working ENTRY orders of every account under the login, one
     * {@code /Account/search} and two queries per account. Throws when any call fails: the ledger then goes stale and
     * blocks entries by itself (fail closed). Account ids are the numeric ids; names are carried for display.
     */
    public java.util.List<com.topstep.trading.fleet.FleetLedger.AccountSnapshot> fetchFleetSnapshots() throws Exception {
        java.util.List<com.topstep.trading.fleet.FleetLedger.AccountSnapshot> out = new java.util.ArrayList<>();
        Instant now = Instant.now();
        for (AccountSummary a : searchAccounts()) {
            java.util.List<BrokerPosition> positions = parseOpenPositions(postAccountQuery("/Position/searchOpen", a.id()));
            java.util.List<BrokerOrder> orders = parseOpenOrders(postAccountQuery("/Order/searchOpen", a.id()));
            out.add(toSnapshot(a, positions, orders, now));
        }
        return out;
    }

    /**
     * Pure: a broker view becomes a ledger row. An order is an ENTRY when there is no position in its root, or when it
     * would add to the position's side; a working order against an open position is its stop or target.
     */
    public static com.topstep.trading.fleet.FleetLedger.AccountSnapshot toSnapshot(AccountSummary a, java.util.List<BrokerPosition> positions,
                                                                             java.util.List<BrokerOrder> orders, Instant now) {
        java.util.List<com.topstep.trading.fleet.FleetLedger.LedgerPosition> ps = new java.util.ArrayList<>();
        Map<String, Boolean> longByRoot = new java.util.HashMap<>();
        for (BrokerPosition p : positions) {
            String root = com.topstep.trading.fleet.FleetLedger.normalizeRoot(p.contractId.isEmpty() ? p.symbol : p.contractId);
            longByRoot.put(root, p.isLong);
            ps.add(new com.topstep.trading.fleet.FleetLedger.LedgerPosition(root, com.topstep.trading.fleet.Side.ofLong(p.isLong), p.size,
                p.averagePrice, now));
        }
        java.util.List<com.topstep.trading.fleet.FleetLedger.LedgerOrder> os = new java.util.ArrayList<>();
        for (BrokerOrder o : orders) {
            String root = com.topstep.trading.fleet.FleetLedger.normalizeRoot(o.contractId.isEmpty() ? o.symbol : o.contractId);
            Boolean isLong = longByRoot.get(root);
            boolean buys = o.side == OrderSide.BUY;
            if (isLong != null && isLong != buys) continue;   // reduces the position: a stop or a target, not an entry
            os.add(new com.topstep.trading.fleet.FleetLedger.LedgerOrder(o.orderId, root, com.topstep.trading.fleet.Side.of(o.side), o.size, now));
        }
        return new com.topstep.trading.fleet.FleetLedger.AccountSnapshot(a.id(), a.name(), false, ps, os, now,
            com.topstep.trading.fleet.FleetLedger.Source.API);
    }

    // ── V8 (spec 2.1, 2.5; invariant 6): every configured id through the guard ──

    /**
     * Runs {@link TopstepAccountGuard#require} and the declared-class check on EVERY configured account id, after one
     * {@code /Account/search}. The first id that is missing, refused, or whose API name contradicts its declared class
     * throws, and the start stops. Resolves nothing and sends nothing.
     */
    public void verifyAccounts(Map<String, com.topstep.trading.fleet.AccountClass> idToClass) throws Exception {
        if (token() == null) authenticate();
        verifyAll(fetchActiveAccounts(), idToClass);
    }

    /** Pure part of {@link #verifyAccounts}. */
    static void verifyAll(JsonNode accounts, Map<String, com.topstep.trading.fleet.AccountClass> idToClass) throws IOException {
        for (Map.Entry<String, com.topstep.trading.fleet.AccountClass> e : idToClass.entrySet()) {
            String wanted = e.getKey();
            JsonNode found = null;
            for (JsonNode account : accounts) {
                String accId = account.path("id").asText("");
                String accName = account.path("name").asText("");
                if (accName.equals(wanted) || accId.equals(wanted)) {
                    found = account;
                    break;
                }
            }
            if (found == null) {
                throw new IOException("ACCOUNT REFUSED '" + wanted + "': not among the active accounts of this login");
            }
            TopstepAccountGuard.require(found);
            com.topstep.trading.fleet.AccountClass declared = e.getValue();
            com.topstep.trading.fleet.AccountClass byName = com.topstep.trading.fleet.AccountClass.ofApiName(found.path("name").asText(""));
            if (declared != null && declared != byName) {
                throw new IOException("ACCOUNT REFUSED '" + found.path("name").asText("") + "': configured as " + declared
                    + " but its TopstepX name says " + byName + ". Fix accounts.<key>.class (or the id) and start again.");
            }
            logger.info("Account {} verified: {} ({})", found.path("name").asText(""), declared, TopstepAccountGuard.describePolicy());
        }
    }

    /** The {@code accounts} array of {@code POST /Account/search} (active accounts only). */
    private JsonNode fetchActiveAccounts() throws Exception {
        Request request = new Request.Builder()
            .url(apiUrl + "/Account/search")
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(objectMapper.writeValueAsString(Map.of("onlyActiveAccounts", true))))
            .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "No body";
                throw new IOException("Account search failed: " + response.code() + " - " + body);
            }
            JsonNode json = objectMapper.readTree(response.body().string());
            JsonNode accounts = json.has("accounts") ? json.get("accounts") : json;
            if (!accounts.isArray()) throw new IOException("Account search returned no account list");
            return accounts;
        }
    }

    private volatile java.util.function.Consumer<String> orderPlacedListener = id -> { };

    @Override
    public void setOrderPlacedListener(java.util.function.Consumer<String> listener) { this.orderPlacedListener = listener; }

    /** The order is at the broker already: nothing in here may look like a failed order. */
    private void orderPlaced(String orderId) {
        try {
            orderPlacedListener.accept(orderId);
        } catch (RuntimeException e) {
            logger.error("order-placed listener failed for {}", orderId, e);
        }
    }

    /**
     * Balance and executions of this account. The balance is read before and after the executions and no position may be
     * open at either end; otherwise a fill may be in one of them and not in the other, and the result is unsettled.
     * Reads only, so it also works while TopstepX has the account locked.
     */
    @Override
    public AccountBooks fetchAccountBooks(Instant since) throws Exception {
        AccountSummary before = ownSummary();
        if (!parseOpenPositions(postAccountQuery("/Position/searchOpen", before.id())).isEmpty()) return AccountBooks.unsettled(before.name());
        java.util.List<AccountBooks.Execution> executions = parseExecutions(postJson("/Trade/search",
            Map.of("accountId", Integer.parseInt(before.id()), "startTimestamp", since.toString())));
        AccountSummary after = ownSummary();
        boolean settled = Double.compare(before.balance(), after.balance()) == 0
            && parseOpenPositions(postAccountQuery("/Position/searchOpen", before.id())).isEmpty();
        return settled ? new AccountBooks(after.name(), after.balance(), executions, true) : AccountBooks.unsettled(after.name());
    }

    private AccountSummary ownSummary() throws Exception {
        for (AccountSummary a : searchAccounts()) {
            if (a.id().equals(accountId) || a.name().equals(accountId)) return a;
        }
        throw new IOException("Configured account not found among the active accounts");
    }

    /** Voided legs are dropped. A leg without a readable time, or an answer without a list, is an error and not a zero. */
    static java.util.List<AccountBooks.Execution> parseExecutions(JsonNode json) throws IOException {
        JsonNode arr = json.path("trades");
        if (!arr.isArray()) throw new IOException("/Trade/search returned no trade list");
        java.util.List<AccountBooks.Execution> out = new java.util.ArrayList<>();
        for (JsonNode t : arr) {
            if (t.path("voided").asBoolean(false)) continue;
            Instant at;
            try {
                at = java.time.OffsetDateTime.parse(t.path("creationTimestamp").asText("")).toInstant();
            } catch (java.time.format.DateTimeParseException e) {
                throw new IOException("/Trade/search: trade " + t.path("id").asText("?") + " has no readable time", e);
            }
            out.add(new AccountBooks.Execution(t.path("id").asText(""), t.path("orderId").asText(""), at,
                t.hasNonNull("profitAndLoss") ? t.get("profitAndLoss").asDouble() : null,
                Math.abs(t.path("fees").asDouble(0)) + Math.abs(t.path("commissions").asDouble(0))));
        }
        return out;
    }

    private JsonNode postAccountQuery(String path, String numericAccountId) throws Exception {
        return postJson(path, Map.of("accountId", Integer.parseInt(numericAccountId)));
    }

    private JsonNode postJson(String path, Map<String, Object> payload) throws Exception {
        String body = objectMapper.writeValueAsString(payload);
        Request request = new Request.Builder()
            .url(apiUrl + path)
            .header("Authorization", "Bearer " + token())
            .post(jsonBody(body))
            .build();
        try (Response response = httpClient.newCall(request).execute()) {
            String rb = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IOException(path + " failed: HTTP " + response.code() + " - " + rb);
            }
            JsonNode json = objectMapper.readTree(rb);
            if (json.has("success") && !json.get("success").asBoolean()) {
                throw new IOException(path + " rejected: " + json.path("errorMessage").asText("?")
                    + " (code: " + json.path("errorCode").asInt(-1) + ")");
            }
            return json;
        }
    }

    /**
     * Map a TopstepX contract id (e.g. CON.F.US.MNQ.Z26) back to the engine
     * symbol: the subscribed mapping first, then the ProjectX root.
     */
    String symbolForContract(String contractId) {
        if (contractId == null) return "";
        for (Map.Entry<String, String> e : symbolToContractId.entrySet()) {
            if (contractId.equals(e.getValue())) return e.getKey();
        }
        return symbolFromContractId(contractId);
    }

    /** Pure: ProjectX root of a contract id, mapped back to the engine symbol. */
    static String symbolFromContractId(String contractId) {
        String[] parts = contractId.split("\\.");
        String root = parts.length >= 4 ? parts[3] : contractId;
        switch (root) {
            case "EP": return "ES";
            case "ENQ": return "NQ";
            case "GCE": return "GC";
            case "SIE": return "SI";
            case "NGE": return "NG";
            case "HOE": return "HO";
            default: return root;
        }
    }

    /**
     * Start fill tracking for an order the engine did not place in this
     * process (adopted at startup / by reconciliation), so its fill reaches
     * {@code listener} through the normal order-status poll.
     */
    @Override
    public void trackExistingOrder(String orderId, String symbol, int quantity, OrderSide side,
                                   double price, OrderListener listener) {
        if (orderId == null || listener == null) return;
        orderListeners.put(orderId, listener);
        pendingOrders.put(orderId, new PendingOrder(orderId, symbol, Math.max(1, quantity), side, price, listener));
        logger.info("Order {} ({} {} {} @ {}) adopted for fill tracking", orderId, side, quantity, symbol, price);
    }

    @Override
    public double getAccountBalance() throws Exception {
        logger.info("Fetching account balance...");

        // Strict resolution: exact account match, canTrade/simulated checks.
        JsonNode account = resolveAccountNode();
        String accName = account.has("name") ? account.get("name").asText() : accountId;

        Double balance = null;
        if (account.hasNonNull("balance")) {
            balance = account.get("balance").asDouble();
        } else if (account.hasNonNull("accountBalance")) {
            balance = account.get("accountBalance").asDouble();
        } else if (account.hasNonNull("equity")) {
            balance = account.get("equity").asDouble();
        }

        // EXPRESS accounts start at $0 and the balance field is accumulated
        // P&L, so 0 / negative values are legitimate there.
        boolean isExpressAccount = accountId != null && accountId.toUpperCase().contains("EXPRESS");

        if (balance == null) {
            if (isExpressAccount) {
                logger.warn("No balance field for EXPRESS account {}, using $0 (starting balance)", accName);
                balance = 0.0;
            } else {
                throw new IOException("Account " + accName
                    + " has no balance/accountBalance/equity field: " + account);
            }
        }

        logger.info("Account balance for {}: ${}", accName, String.format("%.2f", balance));
        return balance;
    }

    @Override
    public String getName() {
        return "TopstepConnector";
    }
}
