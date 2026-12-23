package com.topstep.trading.connector;

import com.topstep.trading.EngineFacade;
import com.topstep.trading.LiveEngineRunner;
import com.topstep.trading.LiveTradingDisabledException;
import com.topstep.trading.domain.Order;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.OrderType;
import com.topstep.trading.domain.RiskLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V7 H5: live.enabled gate + account guard, against the local FakeTopstepX only. */
@DisplayName("V7 LIVE gate and Topstep account guard")
class LiveGateTest {

    private static final String[] KEYS = {"live.enabled", "topstep.allowedAccounts", "topstep.allowNonSimulated",
        "topstep.apiUrl", "topstep.username", "topstep.apiKey", "topstep.accountId"};
    private static final OrderListener NOOP = (id, status, price, qty) -> { };

    private FakeTopstepX fake;

    @BeforeEach
    void start() throws Exception {
        clear();
        fake = new FakeTopstepX();
        fake.responses.put("/api/Auth/loginKey", "{\"token\":\"t\",\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Order/place", "{\"orderId\":1,\"success\":true,\"errorCode\":0}");
        fake.contractSearch.put("MNQ", "{\"contracts\":[{\"id\":\"CON.F.US.MNQ.H27\",\"activeContract\":true}]}");
    }

    @AfterEach
    void stop() {
        fake.close();
        clear();
    }

    private static void clear() {
        for (String k : KEYS) System.clearProperty(k);
    }

    private void account(String json) {
        fake.responses.put("/api/Account/search", "{\"accounts\":[" + json + "],\"success\":true}");
    }

    private void liveCredentials(String accountId) {
        System.setProperty("live.enabled", "true");
        System.setProperty("topstep.apiUrl", fake.url());
        System.setProperty("topstep.username", "u");
        System.setProperty("topstep.apiKey", "k");
        System.setProperty("topstep.accountId", accountId);
    }

    @Test
    @DisplayName("default: runner and facade refuse LIVE and say how to enable it; nothing is contacted")
    void offByDefault() {
        assertThatThrownBy(LiveEngineRunner::new).isInstanceOf(LiveTradingDisabledException.class);
        assertThatThrownBy(() -> EngineFacade.getInstance().startLive())
            .isInstanceOf(LiveTradingDisabledException.class)
            .hasMessageContaining("live.enabled=true")
            .hasMessageContaining("docs/v7/TOPSTEP_SETUP.md");
        assertThat(fake.calls).isEmpty();
    }

    @ParameterizedTest(name = "{0} simulated={1} policy={2} allowNonSimulated={3} -> allowed={4}")
    @CsvSource({
        "PRAC-V2-1-2,   true,  PRACTICE,  false, true",
        "PRACTICE,      true,  PRACTICE,  false, true",
        "50KTC-V2-1-2,  true,  PRACTICE,  false, false",
        "EXPRESS-V2-1,  true,  PRACTICE,  false, false",
        "SPRACK-1,      true,  PRACTICE,  false, false",
        "PRAC-V2-1-2,   false, PRACTICE,  true,  false",
        "PRAC-V2-1-2,   null,  PRACTICE,  true,  false",
        "50KTC-V2-1-2,  true,  SIMULATED, false, true",
        "EXPRESS-V2-1,  true,  SIMULATED, false, true",
        "LIVE-1,        false, SIMULATED, false, false",
        "LIVE-1,        null,  SIMULATED, true,  false",
        "LIVE-1,        false, SIMULATED, true,  false",
        "PRAC-V2-1-2,   true,  ANY,       true,  false",
    })
    void guardMatrix(String name, String simulated, String policy, String nonSim, boolean allowed) throws Exception {
        System.setProperty("topstep.allowedAccounts", policy);
        System.setProperty("topstep.allowNonSimulated", nonSim);
        account("{\"id\":7,\"name\":\"" + name + "\",\"canTrade\":true,\"simulated\":" + simulated + "}");
        TopstepConnector c = new TopstepConnector(fake.url(), "u", "k", "7", false);
        try {
            Order order = new Order("MNQ", OrderSide.BUY, OrderType.MARKET, 1, 0.0);
            if (allowed) {
                c.connect();
                c.submitEntryOrder(order, NOOP);
                assertThat(fake.count("/api/Order/place")).isEqualTo(1);
            } else {
                assertThatThrownBy(c::connect).isInstanceOf(IOException.class).hasMessageStartingWith("ACCOUNT REFUSED");
                assertThat(c.isConnected()).isFalse();
                // Even without connect(), no order path gets past the guard.
                assertThatThrownBy(() -> c.submitEntryOrder(order, NOOP)).isInstanceOf(IOException.class);
                assertThatThrownBy(() -> c.submitStopOrder("MNQ", OrderSide.SELL, 1, 1.0, NOOP))
                    .isInstanceOf(IOException.class);
                assertThatThrownBy(() -> c.submitTakeProfitOrder("MNQ", OrderSide.SELL, 1, 1.0, NOOP))
                    .isInstanceOf(IOException.class);
                assertThat(fake.count("/api/Order/place")).isZero();
            }
        } finally {
            c.disconnect();
        }
    }

    @Test
    @DisplayName("the trade stream uses the realtime host that belongs to the API host")
    void marketHubUrl() {
        assertThat(TopstepConnector.marketHubUrl("https://api.topstepx.com/api")).isEqualTo("https://rtc.topstepx.com/hubs/market");
        assertThat(TopstepConnector.marketHubUrl("http://127.0.0.1:8080/api")).isEqualTo("http://127.0.0.1:8080/hubs/market");
    }

    @Test
    @DisplayName("canTrade missing or false is refused; a real-money refusal names the Topstep rule")
    void canTradeAndRealMoneyMessage() {
        account("{\"id\":7,\"name\":\"PRAC-1\",\"simulated\":true}");
        TopstepConnector c = new TopstepConnector(fake.url(), "u", "k", "7", false);
        assertThatThrownBy(c::connect).hasMessageContaining("canTrade");
        System.setProperty("topstep.allowedAccounts", "SIMULATED");
        account("{\"id\":7,\"name\":\"LIVE-1\",\"canTrade\":true,\"simulated\":false}");
        assertThatThrownBy(c::connect).hasMessageContaining("Live Funded");
    }

    @Test
    @DisplayName("facade: a refused account is reported, LIVE is not left half-started, no order is sent")
    void facadeReportsRefusal() {
        account("{\"id\":7,\"name\":\"50KTC-V2-1\",\"canTrade\":true,\"simulated\":true}");
        liveCredentials("50KTC-V2-1");
        EngineFacade facade = EngineFacade.getInstance();
        assertThatThrownBy(facade::startLive)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("LIVE did not start: ACCOUNT REFUSED");
        assertThat(facade.getMode()).isEqualTo(EngineFacade.Mode.STOPPED);
        assertThat(facade.isStarting()).isFalse();
        assertThat(fake.count("/api/Order/place")).isZero();
        assertThat(fake.count("/api/Order/cancel")).isZero();
    }

    @Test
    @DisplayName("LIVE uses the Topstep 50K limits, not the Lucid defaults")
    void topstepLimits() {
        liveCredentials("PRAC-TEST");
        RiskLimits l = new LiveEngineRunner().getRiskLimits();
        assertThat(l.getMaxDailyLoss()).isEqualTo(1_000.0);
        assertThat(l.getMaxLossLimit()).isEqualTo(2_000.0);
        assertThat(l.getProfitTarget()).isEqualTo(3_000.0);
        assertThat(l.getFlattenByTime()).isEqualTo(LocalTime.of(15, 10));
        assertThat(fake.calls).isEmpty();
    }

    @Test
    @DisplayName("facade: a practice account runs LIVE; a second start is refused; the loss line follows the real balance")
    void practiceAccountRuns() throws Exception {
        account("{\"id\":7,\"name\":\"PRAC-TEST\",\"canTrade\":true,\"simulated\":true,\"balance\":150000.0}");
        fake.responses.put("/api/Order/searchOpen", "{\"orders\":[],\"success\":true}");
        fake.responses.put("/api/Position/searchOpen", "{\"positions\":[],\"success\":true}");
        liveCredentials("PRAC-TEST");
        EngineFacade facade = EngineFacade.getInstance();
        try {
            facade.startLive();
            assertThat(facade.getMode()).isEqualTo(EngineFacade.Mode.LIVE);
            assertThatThrownBy(facade::startLive).hasMessageContaining("already running");
            assertThatThrownBy(facade::startSim).hasMessageContaining("LIVE is running");
            long end = System.currentTimeMillis() + 30_000;
            while (!facade.isRunning() && System.currentTimeMillis() < end) Thread.sleep(50);
            assertThat(facade.isRunning()).isTrue();
            assertThat(facade.getAccountState().getHighestEndOfDayBalance()).isEqualTo(150_000.0);
        } finally {
            facade.stop();
        }
        assertThat(facade.getMode()).isEqualTo(EngineFacade.Mode.STOPPED);
        assertThat(fake.count("/api/Order/place")).isZero();
    }
}
