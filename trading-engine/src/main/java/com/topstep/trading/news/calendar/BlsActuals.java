package com.topstep.trading.news.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Released values from the BLS Public Data API v1 (no key; 25 queries a day, 25 series
 * a query). The API gives index levels, so the headline figure is derived here. The
 * newest month must be the month the release is about, otherwise there is no actual.
 */
public final class BlsActuals {

    public static final String URL = "https://api.bls.gov/publicAPI/v1/timeseries/data/";
    private static final ObjectMapper JSON = new ObjectMapper();

    private enum Calc { PCT_1M, PCT_12M, CHANGE, LEVEL }

    private record Series(String id, Calc calc) {}

    /** Keys are the calendar titles, lower case. */
    private static final Map<String, Series> BY_TITLE = new LinkedHashMap<>();
    static {
        BY_TITLE.put("cpi m/m", new Series("CUSR0000SA0", Calc.PCT_1M));
        BY_TITLE.put("core cpi m/m", new Series("CUSR0000SA0L1E", Calc.PCT_1M));
        BY_TITLE.put("cpi y/y", new Series("CUUR0000SA0", Calc.PCT_12M));
        BY_TITLE.put("core cpi y/y", new Series("CUUR0000SA0L1E", Calc.PCT_12M));
        BY_TITLE.put("ppi m/m", new Series("WPSFD4", Calc.PCT_1M));
        BY_TITLE.put("core ppi m/m", new Series("WPSFD49104", Calc.PCT_1M));
        BY_TITLE.put("non-farm employment change", new Series("CES0000000001", Calc.CHANGE));
        BY_TITLE.put("unemployment rate", new Series("LNS14000000", Calc.LEVEL));
    }

    private BlsActuals() {}

    public static boolean supports(String title) {
        return BY_TITLE.containsKey(title.toLowerCase(Locale.ROOT).trim());
    }

    /** One request for everything: a single query of the daily allowance. */
    public static String requestBody() {
        return BY_TITLE.values().stream().map(s -> '"' + s.id() + '"')
                .collect(Collectors.joining(",", "{\"seriesid\":[", "]}"));
    }

    /** Title (lower case) -> value for {@code month}; titles without data for that month are absent. */
    public static Map<String, Double> parse(String json, YearMonth month) throws IOException {
        JsonNode root = JSON.readTree(json);
        if (root == null || !"REQUEST_SUCCEEDED".equals(root.path("status").asText())) {
            throw new IOException("BLS API: " + (root == null ? "empty" : root.path("status").asText() + " " + root.path("message")));
        }
        JsonNode results = root.path("Results");
        if (results.isArray()) results = results.path(0);   // the documentation shows both shapes
        Map<String, Map<YearMonth, BigDecimal>> levels = new HashMap<>();
        for (JsonNode s : results.path("series")) {
            Map<YearMonth, BigDecimal> byMonth = levels.computeIfAbsent(s.path("seriesID").asText(), k -> new HashMap<>());
            for (JsonNode d : s.path("data")) {
                String period = d.path("period").asText();
                if (!period.matches("M(0[1-9]|1[0-2])")) continue;   // M13 = annual average
                try {
                    byMonth.put(YearMonth.of(Integer.parseInt(d.path("year").asText()), Integer.parseInt(period.substring(1))),
                            new BigDecimal(d.path("value").asText().replace(",", "")));
                } catch (NumberFormatException e) {
                    // "-" marks a month BLS did not publish: leave it out
                }
            }
        }
        Map<String, Double> out = new HashMap<>();
        BY_TITLE.forEach((title, s) -> {
            Map<YearMonth, BigDecimal> m = levels.getOrDefault(s.id(), Map.of());
            BigDecimal now = m.get(month);
            BigDecimal then = m.get(month.minusMonths(s.calc() == Calc.PCT_12M ? 12 : 1));
            if (now == null || (s.calc() != Calc.LEVEL && (then == null || then.signum() == 0))) return;
            out.put(title, switch (s.calc()) {
                case LEVEL -> now.doubleValue();
                case CHANGE -> now.subtract(then).doubleValue();
                case PCT_1M, PCT_12M -> now.subtract(then).multiply(BigDecimal.valueOf(100))
                        .divide(then, 1, RoundingMode.HALF_UP).doubleValue();
            });
        });
        return out;
    }
}
