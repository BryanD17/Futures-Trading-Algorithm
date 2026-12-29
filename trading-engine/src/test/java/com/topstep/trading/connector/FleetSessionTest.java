package com.topstep.trading.connector;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.fleet.AccountAccess;
import com.topstep.trading.fleet.AccountClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V8 spec 2.3, one login for N accounts: {@link TopstepConnector#forAccount} gives a connector that logs in through the
 * session (one {@code /Auth/loginKey}), resolves and guards its own account, places its orders on its own account id,
 * and reads market data from the session's one poll per symbol, with everything delivered so far replayed first.
 */
class FleetSessionTest {

    private static final String ACCOUNTS = "{\"accounts\":["
            + "{\"id\":28042793,\"name\":\"PRAC-TEST\",\"canTrade\":true,\"simulated\":true,\"balance\":50100.5},"
            + "{\"id\":28042794,\"name\":\"PRAC-TEST-2\",\"canTrade\":true,\"simulated\":true,\"balance\":49900.0},"
            + "{\"id\":28042796,\"name\":\"REAL-FUNDED\",\"canTrade\":true,\"simulated\":false}"
            + "],\"success\":true}";
    private static final String BARS = "{\"bars\":["
            + "{\"t\":\"2026-09-29T14:00:00Z\",\"o\":4000.1,\"h\":4001.0,\"l\":3999.5,\"c\":4000.5,\"v\":120},"
            + "{\"t\":\"2026-09-29T14:01:00Z\",\"o\":4000.5,\"h\":4002.0,\"l\":4000.0,\"c\":4001.7,\"v\":95}"
            + "],\"success\":true,\"errorCode\":0}";

    private FakeTopstepX fake;
    private TopstepConnector session;
    private TopstepConnector child;

    @BeforeEach
    void start() throws Exception {
        System.clearProperty("topstep.allowedAccounts");
        EngineConfig.reset();
        AccountAccess.resetForTests();
        fake = new FakeTopstepX();
        fake.responses.put("/api/Auth/loginKey", "{\"token\":\"t\",\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Account/search", ACCOUNTS);
        fake.contractSearch.put("MNQ", "{\"contracts\":[{\"id\":\"CON.F.US.MNQ.Z26\",\"activeContract\":true}]}");
        fake.defaultBars = new FakeTopstepX.Scripted(200, null, BARS);
        fake.responses.put("/api/Order/place", "{\"orderId\":3600000001,\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Position/searchOpen", "{\"positions\":[],\"success\":true}");
        fake.responses.put("/api/Order/searchOpen", "{\"orders\":[],\"success\":true}");
        session = fake.connector();
        child = session.forAccount("PRAC-TEST-2");
    }

    @AfterEach
    void stop() {
        if (child != null) child.disconnect();
        if (session != null) session.disconnect();
        fake.close();
        System.clearProperty("topstep.allowedAccounts");
        EngineConfig.reset();
        AccountAccess.resetForTests();
    }

    @Test
    @DisplayName("one login: the child connects on the session's token, resolves its own account and verifies every id")
    void oneLogin() throws Exception {
        session.connect();
        child.connect();
        assertThat(fake.count("/api/Auth/loginKey")).as("one login for two accounts").isEqualTo(1);
        assertThat(child.isConnected()).isTrue();
        assertThat(child.isSessionChild()).isTrue();
        assertThat(session.isSessionChild()).isFalse();
        assertThat(child.describeAccount()).contains("PRAC");
        assertThat(child.accountId()).isEqualTo("PRAC-TEST-2");

        child.verifyAccounts(Map.of("PRAC-TEST", AccountClass.PRACTICE, "PRAC-TEST-2", AccountClass.PRACTICE));
        assertThatThrownBy(() -> child.verifyAccounts(Map.of("REAL-FUNDED", AccountClass.XFA)))
                .as("real money is refused whatever the policy").hasMessageContaining("REFUSED");
        assertThat(child.lastKnownBalance("PRAC-TEST-2")).isNaN();
        child.searchAccounts();
        assertThat(child.lastKnownBalance("PRAC-TEST-2")).isEqualTo(49_900.0);
        assertThat(session.lastKnownBalance("28042793")).isEqualTo(50_100.5);
    }

    @Test
    @DisplayName("the child's orders carry the child's numeric account id, never the session's")
    void ordersOnTheChildsAccount() throws Exception {
        session.connect();
        child.connect();
        child.submitOrder(new Order("MNQ", OrderSide.BUY, OrderType.MARKET, 1, 0.0), (id, status, price, qty) -> { });
        List<FakeTopstepX.Call> placed = fake.callsTo("/api/Order/place");
        assertThat(placed).hasSize(1);
        assertThat(placed.get(0).body()).contains("\"accountId\":28042794").doesNotContain("28042793");
    }

    @Test
    @DisplayName("one poll per symbol: the child's listener gets what the session delivered so far, then the live candles")
    void sharedMarketData() throws Exception {
        session.connect();
        child.connect();
        List<Candle> first = new CopyOnWriteArrayList<>();
        List<Candle> second = new CopyOnWriteArrayList<>();
        session.subscribeMarketData("MNQ", first::add);
        long polls = fake.count("/api/History/retrieveBars");
        assertThat(first).as("the backfill and the initial fetch reached the first subscriber").isNotEmpty();

        child.subscribeMarketData("MNQ", second::add);
        assertThat(second).as("replayed to the late subscriber").containsExactlyElementsOf(first);
        assertThat(fake.count("/api/History/retrieveBars")).as("no second backfill, no second poll").isEqualTo(polls);
        assertThat(child.isSubscriptionActive("MNQ")).isTrue();

        child.unsubscribeMarketData("MNQ");
        assertThat(session.isSubscriptionActive("MNQ")).as("the session keeps polling for its own subscriber").isTrue();
        session.unsubscribeMarketData("MNQ");
        assertThat(session.isSubscriptionActive("MNQ")).isFalse();
    }

    @Test
    @DisplayName("disconnecting the child leaves the session logged in and polling")
    void childDisconnectLeavesTheSession() throws Exception {
        session.connect();
        child.connect();
        List<Candle> first = new CopyOnWriteArrayList<>();
        session.subscribeMarketData("MNQ", first::add);
        child.subscribeMarketData("MNQ", c -> { });
        child.disconnect();
        assertThat(child.isConnected()).isFalse();
        assertThat(session.isConnected()).isTrue();
        assertThat(session.isSubscriptionActive("MNQ")).isTrue();
        assertThat(session.fetchFleetSnapshots()).hasSize(3);
        child = null;
    }
}
