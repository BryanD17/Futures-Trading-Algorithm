package com.topstep.trading.connector;

import com.topstep.trading.strategy.TradingSessionCalendar;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the broker says about one account: its balance and every execution, whoever sent the order. The engine's own
 * bookings know only the engine's trades; this also has the owner's.
 *
 * @param accountName the API name, e.g. {@code 50KTC-V2-...}
 * @param balance     NaN when the API sends none
 * @param settled     false when a position is open or the balance moved during the read: the rest is then no basis for a decision
 */
public record AccountBooks(String accountName, double balance, List<Execution> executions, boolean settled) {

    /**
     * One leg of {@code POST /Trade/search}.
     *
     * @param gross $ of the position this leg closes; null for a leg that opens one
     * @param costs fees and commissions, positive $
     */
    public record Execution(String id, String orderId, Instant at, Double gross, double costs) {
        public boolean closes() { return gross != null; }
        public double net() { return (gross == null ? 0 : gross) - costs; }
    }

    /** A day of the account: net $ and the number of closing legs. */
    public record Day(double net, int closes) {}

    private static final Pattern COMBINE = Pattern.compile("^(50|100|150)KTC(?![A-Z0-9]).*");

    public static AccountBooks unsettled(String accountName) { return new AccountBooks(accountName, Double.NaN, List.of(), false); }

    /** The balance a Trading Combine starts with, by its name; empty for every other account (practice, funded). */
    public static OptionalDouble combineStart(String accountName) {
        Matcher m = COMBINE.matcher(accountName == null ? "" : accountName.trim().toUpperCase(Locale.ROOT));
        return m.matches() ? OptionalDouble.of(Integer.parseInt(m.group(1)) * 1000.0) : OptionalDouble.empty();
    }

    /** Net $ of everything executed at or after {@code from}. */
    public double netSince(Instant from) {
        return executions.stream().filter(e -> !e.at().isBefore(from)).mapToDouble(Execution::net).sum();
    }

    /** Net $ and closing legs since {@code from} of the orders {@code which} accepts, by order id. */
    public Day sum(Instant from, Predicate<String> which) {
        double net = 0;
        int closes = 0;
        for (Execution e : executions) {
            if (e.at().isBefore(from) || !which.test(e.orderId())) continue;
            net += e.net();
            if (e.closes()) closes++;
        }
        return new Day(net, closes);
    }

    /** By Topstep trading day (17:00 Chicago roll). */
    public Map<LocalDate, Day> days() {
        Map<LocalDate, Day> out = new TreeMap<>();
        for (Execution e : executions) {
            out.merge(TradingSessionCalendar.sessionDate(e.at()), new Day(e.net(), e.closes() ? 1 : 0),
                    (a, b) -> new Day(a.net() + b.net(), a.closes() + b.closes()));
        }
        return out;
    }
}
