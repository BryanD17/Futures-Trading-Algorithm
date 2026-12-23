package com.topstep.trading.follower;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.config.EngineConfigLoader;
import com.topstep.trading.event.EngineTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against a relay on 127.0.0.1; never a real one. Prices and accounts are made up. */
class LucidFollowerTest {

    /** 11:00 ET on a weekday. */
    private static final Instant T = Instant.parse("2026-12-22T16:00:00Z");
    private static final String ACCOUNT = "FAKE-ACCOUNT-1";
    private static final String KEY = "fake-key-abc";
    private static final AccountMirror.Timing FAST = new AccountMirror.Timing(Duration.ofMillis(400),
            Duration.ofMillis(20), Duration.ofMillis(400), Duration.ofMillis(900), Duration.ofMillis(60));

    @TempDir
    Path dir;
    private FakeRelay relay;
    private LucidFollower follower;
    private Instant now = T;
    private final Map<String, String> settings = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        EngineTelemetry.resetForTests();
        relay = new FakeRelay();
        settings.putAll(Map.of("engine.props", "NONE", "follower.enabled", "true", "follower.dryRun", "false",
                "follower.url", relay.url(), "follower.key", KEY, "follower.accounts", ACCOUNT));
    }

    @AfterEach
    void tearDown() {
        if (follower != null) follower.shutdown();
        relay.close();
        EngineConfig.reset();
        EngineTelemetry.resetForTests();
    }

    private FollowerConfig config() { return FollowerConfig.from(EngineConfigLoader.load(Map.of(), settings::get)); }

    private void start(Map<String, Integer> leader) {
        follower = LucidFollower.start(config(), dir, Clock.fixed(now, ZoneOffset.UTC), FAST);
        follower.onLeaderSynced(leader);
    }

    private void start() { start(Map.of()); }

    private void buy(int qty, int leaderNet) { follower.onFill("MNQ", true, qty, leaderNet, 20000, 19980, 20040, now); }

    private void sell(int qty, int leaderNet) { follower.onFill("MNQ", false, qty, leaderNet, 20000, 20020, 19960, now); }

    private int net() { return relay.net("MNQZ6"); }

    private static void eventually(BooleanSupplier c) {
        long end = System.nanoTime() + 8_000_000_000L;
        while (!c.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out; errors " + EngineTelemetry.errorCounts()).isLessThan(end);
            pause(5);
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long errors(String site) { return EngineTelemetry.errorCounts().getOrDefault("Follower." + site, 0L); }

    /** The exit is confirmed: the follower remembers no position. */
    private void confirmedFlat() {
        eventually(() -> {
            try (var files = Files.list(dir)) {
                return net() == 0 && "[]".equals(Files.readString(files.findFirst().orElseThrow()));
            } catch (java.io.IOException e) {
                return false;   // being replaced right now
            }
        });
        pause(50);
    }

    private void nothingSent() {
        pause(250);
        assertThat(relay.entries).isEmpty();
    }

    @Test
    void eachPartialFillIsCopiedWithItsOwnStopAndTarget() {
        start();
        buy(3, 3);
        buy(2, 5);
        buy(1, 6);
        eventually(() -> net() == 6);

        assertThat(relay.entries).extracting(e -> e.path("qty").asInt()).containsExactly(3, 2, 1);
        assertThat(relay.entries.get(0).toString()).startsWith("{\"instrument\":\"MNQ1!\",\"action\":\"buy\",\"qty\":3,"
                + "\"orderType\":\"market\",\"tif\":\"day\",\"takeProfit\":20040.0,\"stopLoss\":19980.0,\"orderId\":\"v7-");
        assertThat(relay.workingStops()).containsExactly(19980.0, 19980.0, 19980.0);
        assertThat(relay.auth).containsOnly("Bearer " + KEY);
        follower.onClosed("MNQ", "stop");
        eventually(() -> net() == 0 && relay.workingStops().isEmpty());
        assertThat(EngineTelemetry.errorCounts()).isEmpty();
    }

    @Test
    void sizeIsCappedByTheSettingAndByTheLucidPlan() {
        settings.put("follower.maxContracts", "4");
        start();
        buy(3, 3);
        buy(3, 6);
        eventually(() -> net() == 4);
        settings.put("follower.maxContracts", "500");
        assertThat(config().maxContracts()).isEqualTo(20);   // LucidFlex 50K funded, first scaling band
    }

    @Test
    void theSameFillReportedTwiceIsCopiedOnce() {
        start();
        buy(3, 3);
        buy(3, 3);
        eventually(() -> net() == 3);
        pause(250);
        assertThat(relay.entries).hasSize(1);
    }

    @Test
    void leaderClosesWhileTheEntryIsPending() {
        relay.entryDelayMs = 200;
        start();
        buy(3, 3);
        buy(3, 6);
        eventually(() -> !relay.entries.isEmpty());
        follower.onClosed("MNQ", "stop");
        eventually(() -> relay.count("/positions/close") > 0 && net() == 0 && relay.workingStops().isEmpty());
        pause(300);
        assertThat(relay.entries).as("the second fill was void").hasSize(1);
        assertThat(net()).isZero();
    }

    @Test
    void timeoutAfterAcceptanceIsNeverRepeatedAndEndsFlat() {
        relay.acceptEntryThenHang = true;
        start();
        buy(3, 3);
        eventually(() -> relay.count("/positions/close") > 0 && net() == 0 && relay.workingStops().isEmpty());
        assertThat(relay.entries).hasSize(1);
        assertThat(errors("flatten")).isPositive();
    }

    @Test
    void anUnclearEntryThatFillsAfterTheFlattenIsClosedToo() {
        relay.acceptEntryThenHang = true;
        relay.lateFillMs = 700;   // after the 400 ms client limit and the first flatten
        start();
        buy(3, 3);
        eventually(() -> relay.count("/positions/close") >= 2 && net() == 0 && relay.workingStops().isEmpty());
        assertThat(relay.entries).hasSize(1);
    }

    @Test
    void relayDownDuringTheLeadersExitIsRetriedUntilFlat() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3 && relay.count("/orders") > 0);
        relay.down = true;
        follower.onClosed("MNQ", "stop");
        eventually(() -> errors("flatten") >= 3);
        sell(3, 3);   // must not be copied: the account is not confirmed flat
        relay.down = false;
        eventually(() -> net() == 0);
        assertThat(relay.entries).hasSize(1);
    }

    @Test
    void restartKeepsAPositionTheLeaderStillHolds() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3 && relay.count("/orders") > 0);
        follower.shutdown();
        long closes = relay.count("/positions/close");
        start(Map.of("MNQ", 3));
        pause(250);
        assertThat(net()).isEqualTo(3);
        assertThat(relay.count("/positions/close")).isEqualTo(closes);
        follower.onClosed("MNQ", "target");
        eventually(() -> net() == 0);
    }

    @Test
    void restartClosesAPositionTheLeaderNoLongerHolds() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3 && relay.count("/orders") > 0);
        follower.shutdown();
        start();
        eventually(() -> net() == 0 && relay.workingStops().isEmpty());
    }

    @Test
    void nothingIsCopiedBeforeTheLeaderSynced() {
        follower = LucidFollower.start(config(), dir, Clock.fixed(now, ZoneOffset.UTC), FAST);
        buy(3, 3);
        nothingSent();
    }

    @Test
    void anUnreadablePositionFileBlocksCopying() throws Exception {
        start();
        buy(1, 1);
        eventually(() -> net() == 1);
        follower.shutdown();
        try (var files = Files.list(dir)) {
            Path file = files.findFirst().orElseThrow();
            assertThat(file.getFileName().toString()).doesNotContain(ACCOUNT);
            Files.writeString(file, "{broken");
        }
        relay.entries.clear();
        start();
        buy(1, 1);
        nothingSent();
        assertThat(errors("memory")).isPositive();
    }

    @Test
    void aPositionTheFollowerDidNotOpenIsNeitherJoinedNorTouched() {
        start();
        for (int foreign : new int[] {-2, 2}) {
            relay.setNet("MNQZ6", foreign);
            buy(3, 3);
            nothingSent();
            follower.onClosed("MNQ", "stop");
            pause(100);
            assertThat(net()).isEqualTo(foreign);
        }
        relay.setNet("MNQZ6", 0);
        relay.setNet("MESZ6", -1);   // correlated and opposite
        buy(3, 3);
        nothingSent();
        assertThat(relay.count("/positions/close")).isZero();
    }

    @Test
    void leaderTurningRoundWithoutACloseLeavesTheFollowerFlatNotReversed() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3);
        sell(3, 3);
        eventually(() -> net() == 0);
        pause(250);
        assertThat(relay.entries).hasSize(1);
    }

    @Test
    void noAccountGoesShortWhileAnotherIsStillLong() {
        settings.put("follower.accounts", ACCOUNT + ",FAKE-ACCOUNT-2");
        start();
        buy(3, 3);
        eventually(() -> net() == 3 && relay.net("FAKE-ACCOUNT-2", "MNQZ6") == 3 && relay.count("/orders") >= 2);
        pause(100);                    // both copies are confirmed
        relay.downAccount = ACCOUNT;   // its exit cannot go through
        follower.onClosed("MNQ", "stop");
        eventually(() -> relay.net("FAKE-ACCOUNT-2", "MNQZ6") == 0 && errors("flatten") >= 2);
        pause(300);                    // account 2 is confirmed flat and could trade again
        sell(3, 3);
        pause(300);
        assertThat(relay.entries).as("account 2 must not go short while account 1 is long").hasSize(2);
        relay.downAccount = null;
        eventually(() -> net() == 0);
    }

    @Test
    void aKeyThatCannotBeSentIsRefusedWithoutBeingShown() {
        settings.put("follower.key", "fake key\u00e9");
        assertThatThrownBy(this::config).isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("follower.key").hasMessageNotContaining("fake");
    }

    @Test
    void ordersTheFollowerCannotNameAreReportedAfterAnUnclearEntry() {
        relay.acceptEntryThenHang = true;
        relay.lateFillMs = 700;
        relay.leaveOrdersAfterClose = true;   // the late bracket survives the close, and its ids never arrived
        start();
        buy(3, 3);
        eventually(() -> errors("orders") == 1);
        assertThat(net()).isZero();
    }

    @Test
    void anUnknownPositionAnswerMeansNoEntry() {
        relay.oddPositions = true;
        start();
        buy(3, 3);
        nothingSent();
    }

    @Test
    void lateFillsAndRunawayPricesAreSkipped() {
        start();
        follower.onFill("MNQ", true, 3, 3, 20000, 19980, 20040, now.minusSeconds(4));
        follower.onPrice("MNQ", 20003.25, now);   // 13 ticks
        buy(3, 3);
        nothingSent();
        follower.onPrice("MNQ", 20003.00, now);
        buy(3, 3);
        eventually(() -> net() == 3);
    }

    @Test
    void noEntryLateAndFlatBeforeLucidsCutoff() {
        now = Instant.parse("2026-12-22T21:30:00Z");   // 16:30 ET
        start();
        buy(3, 3);
        nothingSent();
        follower.shutdown();

        now = Instant.parse("2026-12-22T21:29:00Z");
        start();
        buy(3, 3);
        eventually(() -> net() == 3 && relay.count("/orders") > 0);
        follower.shutdown();
        now = Instant.parse("2026-12-22T21:40:00Z");   // 16:40 ET, the leader still open
        start(Map.of("MNQ", 3));
        eventually(() -> net() == 0);
    }

    @Test
    void stopOnlyMovesCloserAndTargetFollows() {
        start();
        buy(3, 3);
        follower.onStopChanged("MNQ", 20000);
        follower.onTargetChanged("MNQ", 20030);
        eventually(() -> relay.workingStops().equals(List.of(20000.0)) && relay.workingTargets().equals(List.of(20030.0)));
        follower.onStopChanged("MNQ", 19970);
        pause(200);
        assertThat(relay.workingStops()).containsExactly(20000.0);
    }

    @Test
    void leaderPartialMeansFullExitAndNoReentryInThatTrade() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3);
        follower.onReduced("MNQ", 2);
        confirmedFlat();
        buy(1, 3);
        pause(250);
        assertThat(relay.entries).hasSize(1);
        follower.onClosed("MNQ", "target");
        sell(2, 2);
        eventually(() -> net() == -2);
    }

    @Test
    void afterItsOwnStopTheFollowerSkipsTheRestOfTheTrade() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3);
        relay.bracketFills();
        buy(2, 5);
        pause(300);
        assertThat(relay.entries).hasSize(1);
        assertThat(net()).isZero();
    }

    @Test
    void aPositionWithoutAWorkingStopIsClosed() {
        relay.withoutStop = true;
        start();
        buy(3, 3);
        eventually(() -> relay.entries.size() == 1 && relay.count("/positions/close") > 0 && net() == 0);
    }

    @Test
    void bracketOrdersLeftAfterTheCloseAreCancelled() {
        relay.leaveOrdersAfterClose = true;
        start();
        buy(3, 3);
        eventually(() -> net() == 3);
        follower.onClosed("MNQ", "stop");
        eventually(() -> net() == 0 && relay.workingStops().isEmpty() && relay.workingTargets().isEmpty());
    }

    @Test
    void aRefusedOrRejectedEntryIsReportedAndNotRepeated() {
        relay.refuseEntries = true;
        start();
        buy(3, 3);
        eventually(() -> errors("entry") == 1);
        relay.refuseEntries = false;
        relay.rejectAfterAccept = true;
        buy(3, 3);
        eventually(() -> errors("entry") == 2);
        assertThat(relay.entries).hasSize(2);
        assertThat(relay.count("/positions/close")).isZero();
    }

    @Test
    void killSwitchFlattensAndBlocksUntilReset() {
        start();
        buy(3, 3);
        eventually(() -> net() == 3);
        follower.onKillSwitch("test");
        confirmedFlat();
        buy(3, 3);
        pause(250);
        assertThat(relay.entries).hasSize(1);
        follower.onKillSwitchReset();
        buy(3, 3);
        eventually(() -> net() == 3);
    }

    @Test
    void theLeaderIsNeverBlockedByASlowRelay() {
        relay.entryDelayMs = 300;
        start();
        long t0 = System.nanoTime();
        for (int i = 0; i < 1000; i++) buy(1, 6);
        follower.onClosed("MNQ", "stop");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(250));
        eventually(() -> net() == 0 && relay.count("/positions/close") + relay.entries.size() != 1);
    }

    @Test
    void dryRunSendsNothingAndLogsNoSecret() {
        settings.put("follower.dryRun", "true");
        Logger root = (Logger) LoggerFactory.getLogger("com.topstep.trading.follower");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        try {
            start();
            buy(3, 3);
            follower.onStopChanged("MNQ", 19990);
            eventually(() -> text(logs).contains("/change"));
            follower.onClosed("MNQ", "stop");
            eventually(() -> text(logs).contains("/positions/close") && text(logs).contains(" flat ("));
        } finally {
            root.detachAppender(logs);
        }
        assertThat(relay.calls).isEmpty();
        assertThat(text(logs)).contains("NOT SENT: POST /v1/api/tv/accounts/****/orders/place", "\"stopLoss\":19980.0")
                .doesNotContain(ACCOUNT, KEY, relay.url(), "E+");
        assertThat(dir).isEmptyDirectory();
    }

    @Test
    void offByDefaultAndRefusesUnsafeSettings() {
        EngineConfig.install(EngineConfigLoader.load(Map.of(), Map.of("engine.props", "NONE")::get));
        assertThat(LucidFollower.fromConfig()).isSameAs(LeaderEvents.NONE);
        assertThat(config().toString()).doesNotContain(ACCOUNT, KEY, relay.url());

        for (String bad : List.of("http://relay.example", "https://relay.example/v1/send/x/y", "", "not a url")) {
            settings.put("follower.url", bad);
            assertThatThrownBy(this::config).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("follower.url").hasMessageNotContaining("relay.example");
        }
        EngineConfig.install(EngineConfigLoader.load(Map.of(), settings::get));
        assertThat(LucidFollower.fromConfig()).isSameAs(LeaderEvents.NONE);
        assertThat(errors("config")).isEqualTo(1);
    }

    private static String text(ListAppender<ILoggingEvent> logs) {
        StringBuilder sb = new StringBuilder();
        for (Object e : logs.list.toArray()) sb.append(((ILoggingEvent) e).getFormattedMessage()).append('\n');
        return sb.toString();
    }
}
