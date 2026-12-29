package com.topstep.trading.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.fleet.AccountAccess;
import com.topstep.trading.fleet.AccountClass;
import com.topstep.trading.fleet.FleetLedger;
import com.topstep.trading.fleet.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V8 spec 3.1 and invariant 6, against the local FakeTopstepX only: the read-only view of every account under the
 * login, and the guard running on every configured id.
 */
@DisplayName("TopstepConnector fleet queries + verifyAccounts (V8)")
class FleetQueriesTest {

    private static final String ACCOUNTS = "{\"accounts\":["
            + "{\"id\":28042793,\"name\":\"PRAC-TEST\",\"canTrade\":true,\"simulated\":true,\"balance\":50100.5},"
            + "{\"id\":28042794,\"name\":\"PRAC-TEST-2\",\"canTrade\":true,\"simulated\":true},"
            + "{\"id\":28042795,\"name\":\"50KTC-TEST\",\"canTrade\":true,\"simulated\":true},"
            + "{\"id\":28042796,\"name\":\"REAL-FUNDED\",\"canTrade\":true,\"simulated\":false}"
            + "],\"success\":true}";

    private FakeTopstepX fake;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void start() throws Exception {
        System.clearProperty("topstep.allowedAccounts");
        EngineConfig.reset();
        AccountAccess.resetForTests();
        fake = new FakeTopstepX();
        fake.responses.put("/api/Auth/loginKey", "{\"token\":\"t\",\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Account/search", ACCOUNTS);
        fake.handlers.put("/api/Position/searchOpen", body -> body.contains("28042794")
                ? "{\"positions\":[{\"contractId\":\"CON.F.US.MNQ.H27\",\"type\":2,\"size\":20,\"averagePrice\":20100.25}],\"success\":true}"
                : "{\"positions\":[],\"success\":true}");
        fake.handlers.put("/api/Order/searchOpen", body -> {
            if (body.contains("28042794")) {
                // SHORT 20: its BUY stop and BUY target are exits; a second SELL limit adds to the position = an entry
                return "{\"orders\":["
                        + "{\"id\":1,\"status\":1,\"contractId\":\"CON.F.US.MNQ.H27\",\"type\":4,\"side\":0,\"size\":20,\"stopPrice\":20150},"
                        + "{\"id\":2,\"status\":1,\"contractId\":\"CON.F.US.MNQ.H27\",\"type\":1,\"side\":0,\"size\":20,\"limitPrice\":20050},"
                        + "{\"id\":3,\"status\":1,\"contractId\":\"CON.F.US.MNQ.H27\",\"type\":1,\"side\":1,\"size\":5,\"limitPrice\":20120}"
                        + "],\"success\":true}";
            }
            if (body.contains("28042795")) {
                return "{\"orders\":[{\"id\":9,\"status\":1,\"contractId\":\"CON.F.US.MES.H27\",\"type\":1,\"side\":0,\"size\":1,\"limitPrice\":6000}],\"success\":true}";
            }
            return "{\"orders\":[],\"success\":true}";
        });
    }

    @AfterEach
    void stop() {
        fake.close();
        System.clearProperty("topstep.allowedAccounts");
        EngineConfig.reset();
        AccountAccess.resetForTests();
    }

    @Test
    @DisplayName("fetchFleetSnapshots lists EVERY account under the login with positions and working ENTRY orders")
    void fleetSnapshots() throws Exception {
        TopstepConnector c = fake.connector();
        c.connect();
        try {
            List<FleetLedger.AccountSnapshot> snaps = c.fetchFleetSnapshots();
            assertThat(snaps).extracting(FleetLedger.AccountSnapshot::accountId).containsExactly("28042793", "28042794", "28042795", "28042796");
            assertThat(snaps).extracting(FleetLedger.AccountSnapshot::displayName).containsExactly("PRAC-TEST", "PRAC-TEST-2", "50KTC-TEST", "REAL-FUNDED");
            FleetLedger.AccountSnapshot two = snaps.get(1);
            assertThat(two.positions()).hasSize(1);
            assertThat(two.positions().get(0).root()).isEqualTo("MNQ");
            assertThat(two.positions().get(0).side()).isEqualTo(Side.SHORT);
            assertThat(two.positions().get(0).qty()).isEqualTo(20);
            assertThat(two.positions().get(0).avgPrice()).isEqualTo(20100.25);
            assertThat(two.workingEntries()).as("the stop and the target are not entries").hasSize(1);
            assertThat(two.workingEntries().get(0).orderId()).isEqualTo("3");
            assertThat(two.workingEntries().get(0).side()).isEqualTo(Side.SHORT);
            FleetLedger.AccountSnapshot three = snaps.get(2);
            assertThat(three.positions()).isEmpty();
            assertThat(three.workingEntries()).hasSize(1);
            assertThat(three.workingEntries().get(0).root()).isEqualTo("MES");
            assertThat(three.workingEntries().get(0).side()).isEqualTo(Side.LONG);
            assertThat(snaps.get(3).isFlat()).isTrue();
            // one query per account and kind, nothing placed or cancelled
            assertThat(fake.count("/api/Position/searchOpen")).isEqualTo(4);
            assertThat(fake.count("/api/Order/searchOpen")).isEqualTo(4);
            assertThat(fake.count("/api/Order/place")).isZero();
            assertThat(fake.count("/api/Order/cancel")).isZero();

            Map<String, List<BracketBroker.BrokerPosition>> positions = c.searchOpenPositionsAllAccounts();
            assertThat(positions).containsOnlyKeys("28042793", "28042794", "28042795", "28042796");
            assertThat(positions.get("28042794")).hasSize(1);
            Map<String, List<BracketBroker.BrokerOrder>> orders = c.searchOpenOrdersAllAccounts();
            assertThat(orders.get("28042794")).hasSize(3);
            assertThat(c.searchAccounts().get(0).balance()).isEqualTo(50100.5);
        } finally {
            c.disconnect();
        }
    }

    @Test
    @DisplayName("invariant 6: every configured id goes through the guard; the first refused one stops the boot")
    void verifyEveryConfiguredId() throws Exception {
        JsonNode accounts = json.readTree(ACCOUNTS).get("accounts");
        Map<String, AccountClass> ok = new LinkedHashMap<>();
        ok.put("PRAC-TEST", AccountClass.PRACTICE);
        ok.put("28042794", AccountClass.PRACTICE);
        TopstepConnector.verifyAll(accounts, ok);   // by name and by numeric id

        Map<String, AccountClass> missing = new LinkedHashMap<>(ok);
        missing.put("PRAC-GONE", AccountClass.PRACTICE);
        assertThatThrownBy(() -> TopstepConnector.verifyAll(accounts, missing)).isInstanceOf(IOException.class)
                .hasMessageContaining("ACCOUNT REFUSED 'PRAC-GONE'").hasMessageContaining("not among the active accounts");

        Map<String, AccountClass> combine = new LinkedHashMap<>(ok);
        combine.put("50KTC-TEST", AccountClass.COMBINE);
        assertThatThrownBy(() -> TopstepConnector.verifyAll(accounts, combine)).as("PRACTICE policy refuses a Combine")
                .isInstanceOf(IOException.class).hasMessageContaining("ACCOUNT REFUSED '50KTC-TEST'").hasMessageContaining("not a practice account");

        Map<String, AccountClass> wrongClass = new LinkedHashMap<>();
        wrongClass.put("PRAC-TEST", AccountClass.COMBINE);
        assertThatThrownBy(() -> TopstepConnector.verifyAll(accounts, wrongClass)).as("declared class must match the API name")
                .isInstanceOf(IOException.class).hasMessageContaining("configured as COMBINE but its TopstepX name says PRACTICE");

        // SIMULATED lets the Combine through, never the real-money account
        System.setProperty("topstep.allowedAccounts", "SIMULATED");
        EngineConfig.reset();
        AccountAccess.resetForTests();
        TopstepConnector.verifyAll(accounts, combine);
        Map<String, AccountClass> real = new LinkedHashMap<>();
        real.put("REAL-FUNDED", AccountClass.XFA);
        assertThatThrownBy(() -> TopstepConnector.verifyAll(accounts, real)).isInstanceOf(IOException.class)
                .hasMessageContaining("NOT simulated (real money)");

        // the instance method logs in, searches once and runs the same checks
        TopstepConnector c = fake.connector();
        c.verifyAccounts(combine);
        assertThat(fake.count("/api/Auth/loginKey")).isEqualTo(1);
        assertThat(fake.count("/api/Account/search")).isEqualTo(1);
        assertThatThrownBy(() -> c.verifyAccounts(real)).isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("toSnapshot is pure: a BUY while LONG adds, a SELL while LONG exits, anything while flat is an entry")
    void toSnapshotClassifiesOrders() {
        TopstepConnector.AccountSummary a = new TopstepConnector.AccountSummary("1", "PRAC-X", true, true, 0);
        List<BracketBroker.BrokerPosition> ps = List.of(new BracketBroker.BrokerPosition("MNQ", "CON.F.US.MNQ.H27", true, 5, 20000));
        List<BracketBroker.BrokerOrder> os = List.of(
                new BracketBroker.BrokerOrder("1", "MNQ", "CON.F.US.MNQ.H27", 1, com.topstep.trading.domain.OrderSide.BUY, 5, Double.NaN, 19990),
                new BracketBroker.BrokerOrder("2", "MNQ", "CON.F.US.MNQ.H27", 4, com.topstep.trading.domain.OrderSide.SELL, 5, 19950, Double.NaN),
                new BracketBroker.BrokerOrder("3", "MES", "CON.F.US.MES.H27", 4, com.topstep.trading.domain.OrderSide.SELL, 1, 5990, Double.NaN));
        FleetLedger.AccountSnapshot s = TopstepConnector.toSnapshot(a, ps, os, java.time.Instant.EPOCH);
        assertThat(s.workingEntries()).extracting(FleetLedger.LedgerOrder::orderId).containsExactly("1", "3");
        assertThat(s.workingEntries().get(1).side()).isEqualTo(Side.SHORT);
        assertThat(s.position("MNQ").side()).isEqualTo(Side.LONG);
    }
}
