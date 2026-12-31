package com.topstep.trading.connector;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.execution.OwnOrders;
import com.topstep.trading.fleet.AccountAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** The broker's books of one account against the local FakeTopstepX. The six trades are a real day made by hand. */
@DisplayName("TopstepConnector.fetchAccountBooks")
class AccountBooksTest {

    private static final Instant SINCE = Instant.parse("2026-12-30T23:00:00Z");
    @TempDir Path dir;
    private FakeTopstepX fake;
    private TopstepConnector connector;

    private static String account(double balance) {
        return "{\"accounts\":[{\"id\":28042793,\"name\":\"PRAC-TEST\",\"canTrade\":true,\"simulated\":true,\"balance\":" + balance + "}],\"success\":true}";
    }

    /** An opening and a closing leg that share the costs. */
    private static String trade(int id, double gross, double fees, double commissions) {
        String half = ",\"fees\":" + fees / 2 + ",\"commissions\":" + commissions / 2 + ",\"voided\":false,";
        return "{\"id\":" + id + ",\"creationTimestamp\":\"2026-12-31T20:41:15.12+00:00\",\"profitAndLoss\":null" + half + "\"orderId\":" + (id + 1000) + "},"
                + "{\"id\":" + (id + 100) + ",\"creationTimestamp\":\"2026-12-31T20:49:48+00:00\",\"profitAndLoss\":" + gross + half + "\"orderId\":" + (id + 2000) + "}";
    }

    private static final String SIX = "{\"trades\":[" + String.join(",", trade(1, 577.50, 10.80, 7.50), trade(2, 330, 7.20, 5), trade(3, 450, 10.80, 7.50),
            trade(4, 222.50, 3.60, 2.50), trade(5, -35, 25.20, 17.50), trade(6, 95, 7.20, 5),
            "{\"id\":99,\"creationTimestamp\":\"2026-12-31T20:50:00+00:00\",\"profitAndLoss\":9999,\"fees\":0,\"voided\":true,\"orderId\":7}")
            + "],\"success\":true}";

    @BeforeEach
    void start() throws Exception {
        System.clearProperty("topstep.allowedAccounts");
        EngineConfig.reset();
        AccountAccess.resetForTests();
        fake = new FakeTopstepX();
        fake.responses.put("/api/Auth/loginKey", "{\"token\":\"t\",\"success\":true,\"errorCode\":0}");
        fake.responses.put("/api/Account/search", account(51530.20));
        fake.responses.put("/api/Position/searchOpen", "{\"positions\":[],\"success\":true}");
        fake.responses.put("/api/Trade/search", SIX);
        connector = fake.connector();
        connector.connect();
    }

    @AfterEach
    void stop() {
        connector.disconnect();
        fake.close();
        EngineConfig.reset();
        AccountAccess.resetForTests();
    }

    @Test
    @DisplayName("six trades made by hand: $1,530.20 after fees, a voided one left out")
    void sixTrades() throws Exception {
        AccountBooks b = connector.fetchAccountBooks(SINCE);
        assertThat(b.settled()).isTrue();
        assertThat(b.balance()).isEqualTo(51530.20);
        assertThat(b.netSince(SINCE)).isCloseTo(1530.20, within(0.001));
        assertThat(b.days()).containsOnlyKeys(LocalDate.parse("2026-12-31"));
        AccountBooks.Day all = b.sum(SINCE, id -> true);
        assertThat(all.closes()).isEqualTo(6);
        assertThat(b.netSince(Instant.parse("2027-01-01T00:00:00Z"))).isZero();
        assertThat(fake.callsTo("/api/Trade/search").get(0).body()).contains("28042793", "2026-12-30T23:00:00Z");
    }

    @Test
    @DisplayName("the bot's own orders are told apart by their ids, also after a restart")
    void ownOrders() throws Exception {
        Path file = dir.resolve("bot-orders.txt");
        OwnOrders own = new OwnOrders(file);
        own.add("1001");
        own.add("2001");
        own.add("2001");
        OwnOrders again = new OwnOrders(file);
        AccountBooks.Day hand = connector.fetchAccountBooks(SINCE).sum(SINCE, id -> !again.contains(id));
        assertThat(hand.closes()).isEqualTo(5);
        assertThat(hand.net()).isCloseTo(1530.20 - 559.20, within(0.001));
    }

    @Test
    @DisplayName("an open position or a balance that moved during the read leaves the books unsettled")
    void unsettled() throws Exception {
        fake.handlers.put("/api/Position/searchOpen", b -> "{\"positions\":[{\"contractId\":\"CON.F.US.MNQ.H27\",\"type\":2,\"size\":35,\"averagePrice\":27485.75}],\"success\":true}");
        assertThat(connector.fetchAccountBooks(SINCE).settled()).isFalse();
        fake.handlers.remove("/api/Position/searchOpen");
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        fake.handlers.put("/api/Account/search", b -> account(50_000 + n.incrementAndGet()));
        assertThat(connector.fetchAccountBooks(SINCE).settled()).isFalse();
    }

    @Test
    @DisplayName("an unreadable answer is an error, never a zero")
    void unreadable() {
        fake.responses.put("/api/Trade/search", "{\"success\":true}");
        assertThatThrownBy(() -> connector.fetchAccountBooks(SINCE)).isInstanceOf(IOException.class).hasMessageContaining("no trade list");
        fake.responses.put("/api/Trade/search", "{\"trades\":[{\"id\":5,\"profitAndLoss\":10}],\"success\":true}");
        assertThatThrownBy(() -> connector.fetchAccountBooks(SINCE)).isInstanceOf(IOException.class).hasMessageContaining("no readable time");
    }

    @Test
    @DisplayName("only a Combine has a known starting balance")
    void combineStart() {
        assertThat(AccountBooks.combineStart("50KTC-V2-1-2")).hasValue(50_000);
        assertThat(AccountBooks.combineStart("150KTC-V2-1-2")).hasValue(150_000);
        assertThat(AccountBooks.combineStart("PRAC-V2-1-2")).isEmpty();
        assertThat(AccountBooks.combineStart("EXPRESS-V2-1-2")).isEmpty();
        assertThat(AccountBooks.combineStart(null)).isEmpty();
    }
}
