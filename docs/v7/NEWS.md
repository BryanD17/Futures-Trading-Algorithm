# V7 news advisor

`advisor.news.mode=OFF|SHADOW|ACTIVE` (default OFF: no file read, no download). It can only skip a new entry;
open trades keep their stop and target. Restart the engine after changing the mode: the calendar is loaded at startup,
so an engine started with OFF has none (it then passes every setup and reports the calendar as missing).

## Rule

All times are the setup's `decisionTime` (market time).

1. **Pause.** Skip from `news.pauseBeforeMinutes` (5) before to `news.pauseAfterMinutes` (10) after every
   high-impact USD release, both ends included.
2. **After the pause, until `news.biasMaxMinutes` (120)** after the release:

| Result (actual vs forecast) | Price reaction | Trade |
|---|---|---|
| agrees with price | clear | the matching side trades, the other side is skipped |
| conflicts with price | clear | both sides skipped |
| unknown, in line, mixed, or not inflation | clear | the side of the reaction trades, the other is skipped |
| clear | flat | the side of the result trades, the other is skipped |
| none | flat | no bias, trades normally |

A skipped side is cleared by a 15m market structure shift in its direction. The 15m bar must open after the
pause ends, so the release bar cannot confirm itself. Detector: `MarketStructureShiftDetector.forStdvOte()`.

- **Result sign:** inflation only (CPI, PPI, PCE): hotter = bearish, cooler = bullish, for NQ/ES and their micros.
  Jobs, growth and Fed releases have no fixed sign, and neither does gold; price decides. The result is "in line"
  when the miss is under 0.1 points (`SurpriseCalculator`).
- **Reaction:** last 1m close before the release against the last one inside the pause. Under half the average 15m
  range before the release it counts as flat.
- **Releases up to 45 minutes apart are one event** (FOMC statement and press conference): measured from before the
  first, timed from the last. A later, separate release replaces the earlier bias.
- **Missing data passes through** with the reason in the advice and one telemetry error a day.

Features: `news.minutesToNext`, `news.minutesSinceLast`, `news.surpriseSign`, `news.reactionTicks`,
`news.agreement` (1 agrees, 0 no bias, -1 conflict). An unknown value is left out, not set to 0.

## Live sources

Downloads run on a background thread, on the owner's computer, and start with the first bar stamped "now".

| Data | Source | How often |
|---|---|---|
| CPI, PPI, jobs dates | BLS calendar `www.bls.gov/schedule/news_release/bls.ics` | every 12 h |
| PCE (Personal Income and Outlays), GDP dates | BEA calendar `www.bea.gov/news/schedule/ics/online-calendar-subscription.ics` | every 12 h |
| FOMC dates | bundled `news/official_releases.csv`, from the Fed's published 2027 schedule | **update once a year** |
| Actuals for CPI, PPI, payrolls, unemployment | BLS Public Data API v1, no key | after a release that has a forecast, at most 20 queries a day |
| Forecasts, and releases such as ISM, retail sales, JOLTS | weekly export file the owner downloads (below) | weekly, by hand |

A download gets 45 seconds at most. A failed one is retried after 5, 10, 20 ... minutes, at most 6 hours. The last good copy is kept in
`news.calendarFile` (default `~/topstep-trading/news_calendar.csv`) and trusted for 72 hours. The bundled file also
holds the BLS dates through December 2027 as a fallback; the live calendar wins for the period it covers.

**Terms.** BLS allows 25 keyless queries a day and asks that BLS.gov be cited with the access date; BLS.gov cannot
vouch for data or analyses after retrieval. BLS may block robots that carry no contact details; the engine sends
only a generic name, so a 403 is possible and the bundled dates then apply. The Forex Factory notices prohibit
copying its calendar data without consent and do not mention the export, so the engine **never downloads it**.

**Weekly export (optional, enables the "result" half of the rule).** No official source publishes forecasts.
Forex Factory's calendar page has a "Weekly Export" JSON link. If the owner accepts that site's terms he can save it as
`ff_calendar_thisweek.json` next to the calendar file; it is picked up within a minute. Without it the reaction alone decides.

`TradingEconomicsProvider` is unchanged and not connected: it puts its key in the URL, which SPEC rule H8 forbids.

## Backtest: history from CSV

Point `news.calendarFile` at a CSV. A file without the engine's `# fetched.` lines is the owner's: it is never
written to, the network stays off, and it is the only source. Same columns as `MockCalendarProvider`:

```
date,time,name,currency,impact,category,forecast,actual,previous,unit,actual_at,source
2025-03-12,08:30,CPI m/m,USD,HIGH,INFLATION,0.3,0.2,0.5,%
```

- `date` ISO, `time` 24 h US Eastern (daylight saving is handled). `impact` HIGH/MEDIUM/LOW or 3/2/1.
- `forecast` and `actual` in the same unit; blank = unknown. The category is derived from `name`; the column is ignored.
- `actual_at` (optional, ISO UTC) = when the actual was known; blank = release time. `source` stays blank.
- The file covers the first row's day to the last row's day. Outside that, setups pass with a warning.
- A row that cannot be read is skipped and logged. Lines starting with `#` are comments.

The values in the example are made up. No history file ships with the repo.

## Runner wiring (package 02)

Nothing news-specific: `Advisors.defaultChain()` creates the advisor and `AdvisorChain.onCandle(candle)` must get every
completed 1m bar, warm-up included, before `evaluate`. In `ACTIVE`, `entryBlock` also cancels entries that already rest when
the pause begins: ladder limits within about 5 seconds, a single limit (ladder off) within about 30. A position that is
already open keeps its stop and targets.

## Not verified

The build environment cannot reach these sites. Tests use small fixtures in the published formats.

- No live download from BLS, BEA or the BLS API has been made by this code. The BEA calendar's exact titles and
  time format are assumed from the BEA schedule page; an answer without a known release counts as a failed download.
- How soon after 8:30 the BLS API has the new month. If it is late, the reaction alone decides.
- FOMC times 14:00 and 14:30 are the ones the Fed listed for 9 December 2026, assumed for 2027. The Fed calls the
  dates tentative.
- The 45-minute, half-range and 72-hour constants are design choices, not fitted. The backtest should judge them.
