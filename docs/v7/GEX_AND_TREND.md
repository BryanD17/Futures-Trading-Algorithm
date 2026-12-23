# Daily trend and gamma exposure (V7 package 07)

Both advisors are OFF by default (`advisor.trend.mode`, `advisor.gex.mode`: `OFF | SHADOW | ACTIVE`).
They can only shrink a trade or bring its final target closer. Missing, stale or broken data = the trade is unchanged.
Start with `SHADOW`: it logs the numbers below and changes nothing.

## What each one does

**Trend.** Takes the close of the last completed CME day (days roll at 18:00 ET) and compares it with the
`trend.emaDays` (20) EMA of daily closes. Trade against that side: size x `trend.againstMultiplier` (0.5).
Today's unfinished day never counts. Passes until 20 completed days are loaded, or if the last one is more than 5 days old.
The EMA starts from the mean of the first 20 closes it has, so live (about 21 days of history) and a long backtest
can differ slightly when price sits very close to the EMA.

**Gamma.**

| Situation | Action |
|---|---|
| Net gamma negative | size x `gex.negativeMultiplier` (0.5) |
| Net gamma positive, a wall strictly between T1 and the final target | final target = one tick before the wall, never closer than T1 |
| Entry within `gex.wallTicks` (20) of a wall | recorded as a feature, no action |
| No file, data older than `gex.maxAgeHours` (30), or stamped after the decision | no action |

Recorded features: `trend.dailySign`, `trend.distancePct`, `trend.withTrade` (1 with, -1 against, 0 flat);
`gex.netSign`, `gex.distToFlipPct`, `gex.callWallTicks` / `gex.putWallTicks` (wall minus entry, in ticks), `gex.entryAtWall`.
An unknown level has no feature rather than a zero.

## What the evidence supports

- **Walls as support/resistance: not supported.** The V7 brief cites a 14-year controlled test in which call and put
  walls held no better than ordinary strikes at the same distance from the open. (Its source was not re-checked in this
  package.) So a wall never triggers, blocks or enlarges a trade. The target rule is a mild convention, not a proven edge.
- **Regime and volatility: supported, but much of it is the VIX.** An options-data vendor
  [tested its own GEX product](https://dev.to/tomasz_dobrowolski_35d32c/i-backtested-my-own-gex-product-across-8-years-of-spy-most-of-it-is-just-vix-a53)
  on SPY, 2018-2026: rank correlation with next-day volatility was -0.36, fell to -0.14 after controlling for VIX, and to
  -0.03 (not significant) after also controlling for at-the-money IV. Negative gamma means "expect bigger swings", not a direction.
- **The dealer sign is an assumption.** Net gamma assumes dealers are long calls and short puts. Open interest does not
  show who holds which side, so the sign can be wrong.
- **Open interest is published once a day**, so same-day positions are missing.
- **The daily trend rule** is a common filter, not something this package tested. No performance result is claimed
  here; the package 04 backtest decides whether either advisor stays on.

## Daily routine

1. Put your own FlashAlpha key in `~/topstep-trading/gex.properties` as `flashalphaApiKey=<your key>`
   (or in the environment variable `FLASHALPHA_API_KEY`). Never commit it.
2. Before 09:30 ET, on your own computer: `python3 tools/gex_fetch.py --mnq 28010.25 --mes 7012.50`
   (the two prices are explained below).
3. The engine picks up `~/topstep-trading/gex_levels.json` within 30 seconds.

Set `advisor.gex.mode` before starting the engine: the file is only opened if the mode is not `OFF` at start.

The tool also needs the MNQ/MES price **at the moment of the index price**. Before the open that is yesterday's 16:00 ET
close, not the current futures price; mixing the two would shift every wall by the overnight move. Read the 16:00 ET
closes off your chart and type them: `--mnq 28010.25 --mes 7012.50`. After a holiday or early close use the futures price
at the last index print. The levels are then scaled by futures/index (NDX to MNQ, SPX to MES).

`--topstep-history` reads that 1-minute bar with your TopstepX login instead (history calls only, no orders). It is off by
default: [Topstep says](https://help.topstep.com/en/articles/11187768-topstepx-api-access) a second API-key session that
connects to the market-data hub takes the stream away from the first. The tool never connects to that hub, but Topstep
does not say whether a second login alone is harmless, and this was not tested against a running engine. Do not use it
while the engine is trading.

Without any vendor (numbers from any chart you are allowed to read; `-` = unknown; only the sign of net gamma matters):

    python3 tools/gex_fetch.py --enter NDX 27876.5 28010.25 +1 28000 27000 27365

## Data source decision (terms read on 2026-12-22)

| Source | Decision |
|---|---|
| [FlashAlpha](https://flashalpha.com/docs/lab-api-stock-summary) | **Used.** Documented REST API with your own key. The [tier page](https://flashalpha.com/docs/tiers.md) opens the stock summary (net GEX, flip, walls) for index symbols to the Free plan (5 requests a day; the tool uses 2). The [terms](https://flashalpha.com/terms) grant use for your own internal or personal purposes, and forbid redistribution, sharing the key and going around the rate limits. The tier page names SPX among its index examples but not NDX; if NDX is refused the tool says so and still writes SPX. |
| [Cboe delayed quotes](https://www.cboe.com/terms) | **Not used.** The terms allow one personal copy but forbid storing it in a retrieval system or deriving a product or index from it without consent, and say the material is not for trading. Nothing there clearly permits automated access. |
| [Tradier](https://docs.tradier.com/docs/market-data) | **Not used.** Data is only for people trading in a Tradier account; the sandbox has no indices or greeks. |
| [MarketData.app](https://www.marketdata.app/pricing/) | **Not used.** The free plan's option data is 24 hours old and limited to 100 credits a day. |
| Databento OPRA | Not evaluated. A paid raw feed; `gex/GexCalculator` could turn such a chain into levels. |

Terms and plans change; read the vendor's page before you sign up. Do not repost the levels.

`gex/GexCalculator` (chain rows to net GEX, walls and flip) is tested but has no data source connected yet:
the daily file uses the vendor's own levels.

## File formats

`gex_levels.json` (written by the tool, replaced atomically):

    {"version": 1, "createdAt": "...", "snapshots": [
      {"asOf": "2026-12-22T14:00:01Z", "underlying": "NDX", "spot": 20000.0, "futuresPrice": 20200.0,
       "netGex": 2.5e9, "callWall": 20200.0, "putWall": 19400.0, "flip": 19600.0,
       "future": "MNQ", "ratio": 1.01, "futuresLevels": {"callWall": 20402.0, "putWall": 19594.0, "flip": 19796.0}}]}

(example numbers). `asOf`, `spot`, `futuresPrice` and `netGex` are required. The engine computes the futures levels
itself; `futuresLevels` is there for you to read or draw.

**History for backtests:** a CSV, one row per day and index, levels in index points, blank = unknown:

    asOf,underlying,spot,futuresPrice,netGex,callWall,putWall,flip
    2026-12-22T14:00:01Z,NDX,20000,20200,2500000000,20200,19400,19600

Run with `-Dgex.file=/path/history.csv` (the `.csv` ending selects this format). A decision uses the latest row stamped at
or before it. Rules for an honest history:

- `asOf` is when you could have **known** the row, not the trading day it describes. Rows computed from end-of-day data
  must be stamped after that data was published, otherwise the backtest looks ahead.
- `futuresPrice` must come from the same price series as the backtest bars (back-adjusted contracts differ).
- One unreadable row rejects the whole file, with the line number in the log.

The tool appends each day's row to `~/topstep-trading/gex_history.csv`, so a real point-in-time history builds up from the
first run. No past history is included, so gamma cannot be backtested until rows exist.

## Runner hook (package 02)

Next to every `chartEngine.onCandle(candle)` (completed 1-minute bars, warm-up and live):

    advisorChain.onCandle(candle);

The 1-minute backfill covers only a few days, so also run this once after the higher-timeframe seed, per symbol:

    aggregation.getCandlesSnapshot(BarAggregationManager.Timeframe.D1, 60).forEach(advisorChain::seedDaily);
