package com.topstep.trading.advice;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.news.calendar.CalendarFormats;
import com.topstep.trading.news.calendar.NewsCalendar;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Synthetic bars and invented release values; market times are US Eastern. */
class NewsAdvisorTest {

    private static final String DAY = "2027-01-13";
    private static final String HOT = DAY + ",08:30,CPI m/m,USD,HIGH,INFLATION,0.3,0.5,0.2,%\n";
    private static final double BASE = 20000;

    @BeforeEach @AfterEach
    void defaults() { EngineConfig.reset(); }

    // ── pause window ──

    @ParameterizedTest
    @CsvSource({"08:24:59,false", "08:25:00,true", "08:30:00,true", "08:40:00,true", "08:40:01,false"})
    void pauseIncludesBothEnds(String time, boolean skip) {
        assertThat(advisor(HOT).advise(trade(DAY + "T" + time, OrderSide.BUY)).skip()).isEqualTo(skip);
    }

    @ParameterizedTest
    @CsvSource({"08:24:59,false", "08:25:00,true", "08:30:00,true", "08:40:00,true", "08:40:01,false"})
    void restingEntriesAreBlockedForExactlyThePause(String time, boolean blocked) {
        Instant t = et(DAY + "T" + time);
        assertThat(advisor(HOT).entryBlock(t) != null).isEqualTo(blocked);
        assertThat(new NewsAdvisor(() -> NewsCalendar.EMPTY).entryBlock(t)).as("no calendar blocks nothing").isNull();
        for (var mode : SignalAdvisor.Mode.values()) {
            String why = new AdvisorChain(List.of(advisor(HOT)), n -> mode).entryBlock(t);
            assertThat(why != null).as("%s", mode).isEqualTo(blocked && mode == SignalAdvisor.Mode.ACTIVE);
        }
    }

    @ParameterizedTest   // clocks change on 2027-03-14 and 2027-11-07; 8:30 ET must follow
    @CsvSource({"2027-03-12,2027-03-12T13:30:00Z", "2027-03-14,2027-03-14T12:30:00Z", "2027-03-15,2027-03-15T12:30:00Z",
            "2027-11-05,2027-11-05T12:30:00Z", "2027-11-07,2027-11-07T13:30:00Z", "2027-11-08,2027-11-08T13:30:00Z"})
    void releaseTimeFollowsDaylightSaving(String day, Instant release) {
        var a = advisor(day + ",08:30,CPI m/m,USD,HIGH,INFLATION,,,,\n");
        assertThat(a.advise(trade(release.minusSeconds(300), OrderSide.BUY)).skip()).isTrue();
        assertThat(a.advise(trade(release.minusSeconds(301), OrderSide.BUY)).skip()).isFalse();
        assertThat(a.advise(trade(release.plusSeconds(600), OrderSide.BUY)).skip()).isTrue();
        assertThat(a.advise(trade(release.plusSeconds(601), OrderSide.BUY)).skip()).isFalse();
    }

    @Test
    void onlyHighImpactUsdPauses() {
        var a = advisor(DAY + ",08:30,Something,USD,MEDIUM,OTHER,,,,\n" + DAY + ",08:30,Other,EUR,HIGH,OTHER,,,,\n");
        assertThat(a.advise(trade(DAY + "T08:30:00", OrderSide.BUY)).skip()).isFalse();
    }

    @Test
    void fomcPausesAroundStatementAndPressConference() {
        var a = advisor("2027-01-27,14:00,FOMC Statement,USD,HIGH,CENTRAL_BANK,,,,\n"
                + "2027-01-27,14:30,FOMC Press Conference,USD,HIGH,CENTRAL_BANK,,,,\n");
        feed(a, "2027-01-27T08:00", "2027-01-27T14:00", BASE);
        feed(a, "2027-01-27T14:00", "2027-01-27T14:30", BASE + 20);
        feed(a, "2027-01-27T14:30", "2027-01-27T15:00", BASE - 30);
        assertThat(a.advise(trade("2027-01-27T13:55:00", OrderSide.BUY)).skip()).isTrue();
        // between the two pauses: reaction to the statement
        assertThat(a.advise(trade("2027-01-27T14:15:00", OrderSide.BUY)).skip()).isFalse();
        assertThat(a.advise(trade("2027-01-27T14:15:00", OrderSide.SELL)).skip()).isTrue();
        assertThat(a.advise(trade("2027-01-27T14:25:00", OrderSide.BUY)).skip()).isTrue();
        assertThat(a.advise(trade("2027-01-27T14:40:00", OrderSide.SELL)).skip()).isTrue();
        // one event of two parts: measured from before the statement
        Advice s = a.advise(trade("2027-01-27T14:41:00", OrderSide.SELL));
        assertThat(s.skip()).isFalse();
        assertThat(s.features()).containsEntry("news.reactionTicks", -120.0).doesNotContainKey("news.surpriseSign");
        assertThat(s.reason()).contains("price reaction only");
    }

    @Test
    void aLaterSeparateReleaseHasItsOwnPauseAndReplacesTheBias() {
        var a = advisor(HOT + DAY + ",10:00,ISM Services PMI,USD,HIGH,PMI_SURVEYS,52,50,51,\n");
        feed(a, DAY + "T02:00", DAY + "T08:30", BASE);
        feed(a, DAY + "T08:30", DAY + "T10:00", BASE - 20);
        feed(a, DAY + "T10:00", DAY + "T10:30", BASE + 40);
        assertThat(a.advise(trade(DAY + "T09:54:59", OrderSide.SELL)).skip()).isFalse();   // still the CPI bias
        assertThat(a.advise(trade(DAY + "T09:55:00", OrderSide.SELL)).skip()).isTrue();
        assertThat(a.advise(trade(DAY + "T10:10:00", OrderSide.SELL)).skip()).isTrue();
        // 10:11 is inside the CPI window too, but the newer release decides: up 60 from 09:59
        Advice l = a.advise(trade(DAY + "T10:11:00", OrderSide.BUY));
        assertThat(l.skip()).isFalse();
        assertThat(l.reason()).startsWith("ISM Services PMI:");
        assertThat(l.features()).containsEntry("news.reactionTicks", 240.0).doesNotContainKey("news.surpriseSign");
        assertThat(a.advise(trade(DAY + "T10:11:00", OrderSide.SELL)).skip()).isTrue();
    }

    // ── result and reaction ──

    @Test
    void agreementPassesTheMatchingSideOnly() {
        var a = reacted(HOT, -20);
        Advice s = a.advise(trade(DAY + "T08:45:00", OrderSide.SELL));
        assertThat(s.skip()).isFalse();
        assertThat(s.features()).containsEntry("news.surpriseSign", -1.0).containsEntry("news.agreement", 1.0)
                .containsEntry("news.reactionTicks", -80.0).containsEntry("news.minutesSinceLast", 15.0);
        Advice l = a.advise(trade(DAY + "T08:45:00", OrderSide.BUY));
        assertThat(l.skip()).isTrue();
        assertThat(l.features()).containsEntry("news.agreement", -1.0);
    }

    @Test
    void coolInflationIsBullish() {
        var a = reacted(HOT.replace("0.3,0.5", "0.3,0.2"), 20);
        assertThat(a.advise(trade(DAY + "T08:45:00", OrderSide.BUY)).features())
                .containsEntry("news.surpriseSign", 1.0).containsEntry("news.agreement", 1.0);
    }

    @Test
    void conflictSkipsBothSidesUntilA15mShiftPicksOne() {
        var a = reacted(HOT, 20);   // hot print, price up
        for (OrderSide side : List.of(OrderSide.BUY, OrderSide.SELL)) {
            assertThat(a.advise(trade(DAY + "T08:50:00", side)).skip()).isTrue();
        }
        feed(a, DAY + "T09:00", DAY + "T09:16", BASE - 30);   // the 09:00 bar closes below the last swing low
        // the shift is known only once the 09:15 bar has arrived
        assertThat(a.advise(trade(DAY + "T09:14:00", OrderSide.SELL)).skip()).isTrue();
        Advice s = a.advise(trade(DAY + "T09:15:00", OrderSide.SELL));
        assertThat(s.skip()).isFalse();
        assertThat(s.reason()).contains("cleared by a 15m MSS bearish");
        assertThat(a.advise(trade(DAY + "T09:15:00", OrderSide.BUY)).skip()).isTrue();
    }

    @Test
    void theReleaseBarItselfCannotClearTheConflict() {
        var a = reacted(HOT, 20);   // the 08:30 bar closes above the swing high: that IS the reaction
        assertThat(a.advise(trade(DAY + "T08:58:00", OrderSide.BUY)).skip()).isTrue();
    }

    @Test
    void biasEndsAtBiasMaxMinutes() {
        var a = reacted(HOT, 20);
        assertThat(a.advise(trade(DAY + "T10:29:59", OrderSide.BUY)).skip()).isTrue();
        assertThat(a.advise(trade(DAY + "T10:30:00", OrderSide.BUY)).skip()).isFalse();
    }

    @Test
    void missingActualUsesPriceAloneAndSaysSo() {
        Advice s = reacted(HOT.replace("0.3,0.5", "0.3,"), -20).advise(trade(DAY + "T08:45:00", OrderSide.BUY));
        assertThat(s.skip()).isTrue();
        assertThat(s.reason()).contains("price reaction only");
        assertThat(s.features()).doesNotContainKey("news.surpriseSign");
    }

    @Test
    void anActualIsInvisibleBeforeItWasKnown() {
        String late = HOT.strip() + "," + et(DAY + "T08:50:00") + "\n";
        var a = reacted(late, 20);
        assertThat(a.advise(trade(DAY + "T08:49:00", OrderSide.BUY)).skip()).isFalse();
        assertThat(a.advise(trade(DAY + "T08:50:00", OrderSide.BUY)).skip()).isTrue();
    }

    @Test
    void barsAfterTheDecisionDoNotChangeIt() {
        var a = reacted(HOT, -20);
        Advice before = a.advise(trade(DAY + "T08:45:00", OrderSide.SELL));
        feed(a, DAY + "T08:59", DAY + "T10:00", BASE + 200);
        assertThat(a.advise(trade(DAY + "T08:45:00", OrderSide.SELL))).isEqualTo(before);
    }

    @Test
    void jobsResultHasNoSign() {
        var a = reacted(DAY + ",08:30,Non-Farm Employment Change,USD,HIGH,EMPLOYMENT,150,300,140,K\n", 20);
        Advice s = a.advise(trade(DAY + "T08:45:00", OrderSide.BUY));
        assertThat(s.skip()).isFalse();
        assertThat(s.features()).doesNotContainKey("news.surpriseSign");
    }

    @Test
    void goldTakesNoSignFromInflation() {
        var a = advisor(HOT);
        for (var c : candles("MGC", DAY + "T02:00", DAY + "T08:30", 2000)) a.onCandle(c);
        for (var c : candles("MGC", DAY + "T08:30", DAY + "T08:59", 2020)) a.onCandle(c);
        var s = new SetupSnapshot("MGC", OrderSide.BUY, et(DAY + "T08:45:00"), 1, 1, 1, 1, 1, 1, 1, 1, 1, Map.of());
        assertThat(a.advise(s).skip()).isFalse();
    }

    @Test
    void twoReleasesAtOnce() {
        String jobless = DAY + ",08:30,Unemployment Claims,USD,HIGH,EMPLOYMENT,220,200,210,K\n";
        assertThat(reacted(HOT + jobless, -20).advise(trade(DAY + "T08:45:00", OrderSide.SELL)).reason())
                .contains("CPI m/m + Unemployment Claims").contains("agrees");
        // headline hot, core cool: mixed, so price decides
        String cool = DAY + ",08:30,Core CPI m/m,USD,HIGH,INFLATION,0.3,0.1,0.2,%\n";
        Advice mixed = reacted(HOT + cool, 20).advise(trade(DAY + "T08:45:00", OrderSide.BUY));
        assertThat(mixed.skip()).isFalse();
        assertThat(mixed.features()).containsEntry("news.surpriseSign", 0.0);
    }

    @Test
    void flatReactionLeavesTheResultInCharge() {
        var a = reacted(HOT, 1);
        assertThat(a.advise(trade(DAY + "T08:45:00", OrderSide.SELL)).skip()).isFalse();
        assertThat(a.advise(trade(DAY + "T08:45:00", OrderSide.BUY)).skip()).isTrue();
    }

    // ── missing data passes through (H2) ──

    @Test
    void noBarsPassesThrough() {
        Advice a = advisor(HOT).advise(trade(DAY + "T08:45:00", OrderSide.BUY));
        assertThat(a.skip()).isFalse();
        assertThat(a.reason()).contains("no bars");
    }

    @Test
    void missingOrStaleCalendarPassesThroughWithAWarning() {
        Advice none = new NewsAdvisor(() -> NewsCalendar.EMPTY).advise(trade(DAY + "T08:30:00", OrderSide.BUY));
        assertThat(none.skip()).isFalse();
        assertThat(none.reason()).contains("missing or stale");

        Instant fetched = et(DAY + "T08:30:00").minus(NewsCalendar.MAX_AGE);
        var rows = CalendarFormats.readCsv(HOT).get(NewsCalendar.IMPORT);
        var a = new NewsAdvisor(() -> new NewsCalendar(List.of(NewsCalendar.Feed.downloaded(NewsCalendar.BLS, rows, fetched))));
        assertThat(a.advise(trade(DAY + "T08:30:00", OrderSide.BUY)).skip()).isTrue();
        Advice stale = a.advise(trade(DAY + "T08:30:01", OrderSide.BUY));
        assertThat(stale.skip()).isFalse();
        assertThat(stale.reason()).contains("missing or stale: bls");
    }

    @Test
    void offReadsNothingAndTheDefaultChainIsUnchanged() {
        assertThat(Advisors.defaultChain().evaluate(trade(DAY + "T08:30:00", OrderSide.BUY)))
                .isSameAs(AdvisorChain.Result.UNCHANGED);
    }

    // ── helpers ──

    private static NewsAdvisor advisor(String rows) {
        var feed = NewsCalendar.Feed.fixed(NewsCalendar.IMPORT, CalendarFormats.readCsv(rows).get(NewsCalendar.IMPORT));
        var calendar = new NewsCalendar(List.of(feed));
        return new NewsAdvisor(() -> calendar);
    }

    /** Six quiet hours, then the price sits {@code points} away from 08:30 to 08:58. */
    private static NewsAdvisor reacted(String rows, double points) {
        var a = advisor(rows);
        feed(a, DAY + "T02:00", DAY + "T08:30", BASE);
        feed(a, DAY + "T08:30", DAY + "T08:59", BASE + points);
        return a;
    }

    private static void feed(NewsAdvisor a, String from, String to, double price) {
        candles("MNQ", from, to, price).forEach(a::onCandle);
    }

    private static List<Candle> candles(String symbol, String from, String to, double price) {
        return java.util.stream.Stream.iterate(et(from), t -> t.isBefore(et(to)), t -> t.plusSeconds(60))
                .map(t -> new Candle(symbol, t, price, price + 2, price - 2, price, 10)).toList();
    }

    private static SetupSnapshot trade(String time, OrderSide side) { return trade(et(time), side); }

    private static SetupSnapshot trade(Instant t, OrderSide side) {
        return new SetupSnapshot("MNQ", side, t, BASE, BASE, BASE, BASE, BASE, BASE, BASE, BASE, 6, Map.of());
    }

    private static Instant et(String local) {
        return LocalDateTime.parse(local).atZone(NewsCalendar.ET).toInstant();
    }
}
