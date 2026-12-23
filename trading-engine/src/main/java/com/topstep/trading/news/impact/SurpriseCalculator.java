package com.topstep.trading.news.impact;

import com.topstep.trading.news.MacroNewsConfig;
import com.topstep.trading.news.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Calculates surprise scores from economic releases.
 * The surprise is normalized using historical standard deviations for each category.
 */
public class SurpriseCalculator {

    private static final Logger log = LoggerFactory.getLogger(SurpriseCalculator.class);

    // Historical standard deviations for normalizing surprises
    // These should be calibrated from historical data
    private static final Map<EventCategory, Double> CATEGORY_STDEV = Map.of(
        EventCategory.INFLATION, 0.2,        // CPI typically varies by ~0.2%
        EventCategory.EMPLOYMENT, 50.0,      // NFP varies by ~50K
        EventCategory.GDP_GROWTH, 0.5,       // GDP varies by ~0.5%
        EventCategory.PMI_SURVEYS, 2.0,      // PMI varies by ~2 points
        EventCategory.CONSUMER, 5.0,         // Retail sales varies by ~5%
        EventCategory.CENTRAL_BANK, 0.25,    // Rate decisions by 25bps
        EventCategory.HOUSING, 10.0,         // Housing starts varies by ~10%
        EventCategory.TRADE, 5.0,            // Trade balance varies by ~$5B
        EventCategory.OTHER, 1.0
    );

    // Indicators where lower is better (for the currency)
    private static final String[] LOWER_IS_BETTER = {
        "unemployment",
        "jobless",
        "initial claims"
    };

    // Per-indicator stdev overrides where the category default is the wrong
    // scale: EMPLOYMENT's 50.0 is calibrated for NFP in thousands, but the
    // unemployment rate moves in fractions of a percent and jobless claims
    // vary by ~25K
    private static final Map<String, Double> NAME_STDEV_OVERRIDES = Map.of(
        "unemployment", 0.2,
        "jobless", 25.0,
        "initial claims", 25.0
    );

    private final MacroNewsConfig config;

    public SurpriseCalculator() {
        this(MacroNewsConfig.defaults());
    }

    public SurpriseCalculator(MacroNewsConfig config) {
        this.config = config;
    }

    /**
     * Calculate surprise metrics for a release.
     * Sets the surprise, surpriseZScore, and direction fields on the release.
     *
     * @param release The release to calculate surprise for
     */
    public void calculateSurprise(EconomicRelease release) {
        EconomicEvent event = release.getEvent();
        Double actual = release.getActual();
        Double forecast = event.getForecast();

        if (actual == null || forecast == null) {
            // Can't calculate surprise without both values
            release.setSurpriseDirection(SurpriseDirection.INLINE);
            release.setSurprise(0.0);
            release.setSurpriseZScore(0.0);
            log.debug("No surprise calculation for {}: actual={}, forecast={}",
                    event.getName(), actual, forecast);
            return;
        }

        // Calculate raw surprise
        // Rounded: 0.3 - 0.2 is 0.09999999999999998 in binary, which would fall below
        // the in-line threshold while the same 0.1 miss at 0.4 - 0.3 would not.
        double surprise = Math.round((actual - forecast) * 1e9) / 1e9;
        release.setSurprise(surprise);

        // Calculate z-score
        double stdev = resolveStdev(event);
        double zScore = surprise / stdev;
        release.setSurpriseZScore(zScore);

        // Determine direction
        double threshold = config.getInlineSurpriseThreshold();
        if (Math.abs(zScore) < threshold) {
            release.setSurpriseDirection(SurpriseDirection.INLINE);
        } else if (isBetterThanExpected(event, surprise)) {
            release.setSurpriseDirection(SurpriseDirection.BETTER_THAN_EXPECTED);
        } else {
            release.setSurpriseDirection(SurpriseDirection.WORSE_THAN_EXPECTED);
        }

        log.debug("Calculated surprise for {}: actual={}, forecast={}, surprise={}, zScore={:.2f}, direction={}",
                event.getName(), actual, forecast, surprise, zScore, release.getSurpriseDirection());
    }

    /**
     * Calculate a quick surprise score without modifying the release.
     *
     * @param event The economic event
     * @param actual The actual value
     * @return The z-score of the surprise
     */
    public double calculateZScore(EconomicEvent event, double actual) {
        Double forecast = event.getForecast();
        if (forecast == null) {
            return 0.0;
        }

        double surprise = actual - forecast;
        return surprise / resolveStdev(event);
    }

    /**
     * Resolve the stdev for an event: name-specific override first,
     * then the category default.
     */
    private double resolveStdev(EconomicEvent event) {
        String name = event.getName().toLowerCase();
        for (Map.Entry<String, Double> override : NAME_STDEV_OVERRIDES.entrySet()) {
            if (name.contains(override.getKey())) {
                return override.getValue();
            }
        }
        return CATEGORY_STDEV.getOrDefault(event.getCategory(), 1.0);
    }

    /**
     * Determine if a surprise is "better" for the currency.
     * Higher is better for most metrics, but not all.
     *
     * @param event The economic event
     * @param surprise The raw surprise value (actual - forecast)
     * @return true if the surprise is positive for the currency
     */
    public boolean isBetterThanExpected(EconomicEvent event, double surprise) {
        String name = event.getName().toLowerCase();

        // Check if this is an indicator where lower is better
        boolean lowerIsBetter = false;
        for (String indicator : LOWER_IS_BETTER) {
            if (name.contains(indicator)) {
                lowerIsBetter = true;
                break;
            }
        }

        if (lowerIsBetter) {
            return surprise < 0;  // Negative surprise (lower actual) is better
        }
        return surprise > 0;  // Positive surprise (higher actual) is better
    }

    /**
     * Get the historical standard deviation for a category.
     * Useful for custom calculations.
     *
     * @param category The event category
     * @return The standard deviation value
     */
    public double getCategoryStdev(EventCategory category) {
        return CATEGORY_STDEV.getOrDefault(category, 1.0);
    }

    /**
     * Check if an event name indicates lower is better.
     *
     * @param eventName The event name
     * @return true if lower values are considered better
     */
    public boolean isLowerBetter(String eventName) {
        String lower = eventName.toLowerCase();
        for (String indicator : LOWER_IS_BETTER) {
            if (lower.contains(indicator)) {
                return true;
            }
        }
        return false;
    }
}
