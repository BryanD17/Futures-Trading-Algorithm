package com.topstep.trading.gex;

import java.time.Instant;

/**
 * One option chain row.
 *
 * @param expiry       the moment the contract stops trading (PM-settled index options: 16:00 ET)
 * @param iv           implied volatility as a fraction (0.15 = 15%), NaN if unknown
 * @param gamma        vendor gamma per 1.00 of the underlying, NaN = compute it from {@code iv}
 */
public record OptionRow(boolean call, double strike, Instant expiry, double openInterest, double iv, double gamma) {}
