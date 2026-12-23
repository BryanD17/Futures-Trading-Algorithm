# V7 backtest

Runs the real strategy (the same `StdvOteRunnerStrategy`, settings and risk path that produce
`parity/java_signals.csv`) over years of 1-minute bars, then trades every setup it approves with several
entry styles. It reads files and writes files. It never connects to a broker.

## 1. Get the data (you do this; nothing here buys anything)

| What | Value |
|---|---|
| Vendor, dataset | Databento, `GLBX.MDP3` (CME Globex) |
| Schema | `ohlcv-1m` |
| Symbols | `MNQ.v.0` and `MES.v.0`, `stype_in=continuous` (front contract by volume, prices not adjusted) |
| Dates | at least 3 years up to yesterday, for example 2023-12-01 to 2026-12-01 |
| Format | CSV, compression `none`; keep the symbol mapping on |

Both symbols are needed: MES is the SMT feed for MNQ. A file with every contract (`MNQ.FUT`,
`stype_in=parent`) also works; the backtest then picks the front contract itself, from the previous day's volume.

**See the exact price before buying.** The download page on databento.com shows the cost of a request before
you submit it. Or ask the API for an estimate ([metadata.get_cost](https://databento.com/docs/api-reference-historical/metadata/metadata-get-cost.md)),
with your own key in the `DATABENTO_API_KEY` environment variable (never in this repo):

```bash
pip install databento
python3 - <<'PY'
import databento as db
print(db.Historical().metadata.get_cost(dataset="GLBX.MDP3", schema="ohlcv-1m", stype_in="continuous",
      symbols=["MNQ.v.0", "MES.v.0"], start="2023-12-01", end="2026-12-01"), "USD")
PY
```

Unpack the CSV files into `data/databento/` (git ignores `data/`). One folder may hold both symbols and many files.
If a file ends in `.zst`, run `zstd -d file.csv.zst`.

## 2. Run it

```bash
./gradlew :trading-engine:backtestV7 --args="--mnq data/databento --mes data/databento"
```

Output in `data/backtest_v7/`: `report.md` (start here), `trades.csv` (every trade of every variant),
`setups.csv` (one row per setup, for the model).

| Option | Meaning |
|---|---|
| `--symbol MES` | trade MES with MNQ as SMT feed |
| `--advisors news=ACTIVE,gex=SHADOW` | also run with these advisors; repeat the option for more scenarios. The plain strategy always runs too |
| `--trades FILE`, `--trades-symbol MNQ.v.0` | Databento `trades` CSV (plain or .gz) for the `orderflow` advisor, see `ORDER_FLOW.md` |
| `--account LUCID_FLEX_50K_EVAL` | Lucid loss limits instead of Topstep 50K |
| `--exits LIVE` | only the live bracket (default `LIVE,T1`) |
| `--contracts 6`, `--max-trades-day 3` | size cap, daily trade cap |
| `--through-ticks 1` | how far price must trade through a limit; `0` = a touch fills (optimistic) |
| `--prior-trials N` | variants you already tried in earlier runs; makes the luck correction honest |
| `--warmup-days 30`, `--out DIR` | history fed after a roll, output folder |

Costs are engine keys: `-Dbacktest.commissionPerSide=0.62 -Dbacktest.slippageTicks=1` (defaults 1.55 and 1).
Your `engine.properties` is ignored unless you name it with `-Pengine.props=<path>`; the report lists every
setting that differs from the defaults.

A 3-year run takes about a minute or two (section 7). Smoke test on the repo's week of data:

```bash
./gradlew :trading-engine:backtestV7 --args="--mnq trading-engine/src/test/resources/tape/real_MNQ_1m.json --mes trading-engine/src/test/resources/tape/real_MES_1m.json"
```

That is ONE WEEK, and the strategy was developed on it. It shows the program works, not that the strategy does.

## 3. What is traded

| Entry | How |
|---|---|
| `SINGLE` | one limit at the line |
| `LADDER_3_2_1`, `LADDER_2_2_2`, `LADDER_1_2_3` | three limits across the PD array inside the OTE band, first-reached price first (`EntryLadder`) |
| `MARKET_5M_CLOSE` | market at the close of the 5m bar holding the signal, as the TradingView script does |

| Exit | How |
|---|---|
| `LIVE` | the live bracket: tier partials (1R, 2R, 3R...), stop to entry + 2 ticks after the first; a single contract rides to the signal target |
| `T1` | everything out at T1, as TradingView does |

All variants get the same setups, $250 risk and size cap. The strategy itself is paced by the same simulated
engine the parity export uses, so results of one variant never change which setups exist. That is what makes the
comparison fair; the price is that a real account, whose fills differ, would see a slightly different list.

`LADDER_3_2_1/LIVE` was named as the headline before any multi-year data was seen.

## 4. Fill rules

A 1-minute bar does not say in which order its prices traded. Every doubt counts against the trade.

- Orders exist from the bar AFTER the deciding bar.
- A resting limit, entry or target, needs price one tick through it. It fills at its price, never better.
- An entry that arrives with price already past it executes at the next open plus slippage, never worse than its limit.
- Stop and target in one bar: stop. Entry and stop in one bar: loss. A target in a bar that filled an entry does not count.
- A first target and the breakeven stop it creates in one bar: the rest goes out at that stop.
- Stops fill at the stop or the bar's open, whichever is worse, plus slippage.
- Orders die after 90 minutes, when the strategy withdraws the setup, or when a newer setup arrives before any fill.
  A filled target cancels the remaining ladder limits.
- Flat, with no orders, from 14:45 to 17:00 CT, before any hole in the data above 30 minutes (early closes,
  weekends) and at contract rolls.
- One position at a time, 3 trades per day, no entry after the daily loss stop. Size also shrinks to the room left
  to the daily and total loss limits. A lost account is counted and a new one starts the next day, so that later
  data still counts.

## 5. Data rules

- Bar stamps are the START of the minute (Databento `ts_event`, TopstepX `t`), the engine's convention. The decision
  is known at the bar's close, one minute later; `decision_utc` in the CSVs says so.
- Rejected and counted: rows off the minute, off the tick grid, without prices, or with high below low. Duplicates
  are dropped (more volume wins), unsorted rows sorted. Bars inside the 17:00-18:00 ET halt trigger a time-zone warning.
- **Rolls.** Trades use real prices. At a roll the strategy restarts on the new contract, warmed up on the last 30
  days of the old one shifted by the price gap. So the gap is never seen as a move, and price levels stay true,
  which a back-adjusted series would break. More than 100 days of data without contract ids is refused.
- In a continuous file the gap is measured between the last old and first new bar, so it includes that minute's real
  move. It only shifts warm-up history, never a traded price.

## 6. Reading the report

- **avg R**: average result divided by the planned risk of the contracts that filled, after costs.
- **95% CI**: 10,000 resamples of whole trading days. If it includes 0, the result may be luck.
- **out-of-sample**: the last 30% of days. Nothing is fitted anywhere, so this checks stability over time.
- **walk-forward, best so far**: what you would have made by always switching to the variant that looked best up to then.
- **deflated Sharpe**: probability that the result is better than the luckiest of N worthless variants. Below 0.95 is not proof.
- **Verdict**, fixed in code: under 250 trading days or under 100 trades = not enough to tell, whatever the numbers
  look like. "Edge holds" needs a CI above zero, a positive out-of-sample and a deflated Sharpe of 0.95. Everything
  else is "no proven edge" or "loses money".

Changing settings until the report looks good defeats it. If you do try something, raise `--prior-trials`.

## 7. Speed

Measured in the build workspace: 31 ms per 1,000 bars after start-up. Three years (1.04 million MNQ bars, 1.39
million fed with roll warm-ups) took 53 seconds with `-Xmx2g`. That timing input was the repo's 3-week tape repeated
52 times; only its speed means anything.

## 8. setups.csv

One row per approved setup, taken or not.

| Columns | Meaning |
|---|---|
| `bar_open_utc`, `decision_utc` | deciding bar's stamp; its close, when the setup became known |
| `symbol`, `contract`, `side`, `decision_close`, `entry`, `stop`, `target1`, `target2`, `final_target` | the setup; `decision_close` = price when it was decided |
| `zone_low/high`, `ote_low/high` | PD array and 0.618-0.786 band |
| `quantity`, `session`, `minute_et`, `weekday` (1 = Monday, trading day), `entry_model`, `pd_array` | context |
| `core.*`, `<advisor>.*` | features from the `SetupSnapshot` and the advisors; an empty cell = unknown, not 0 |
| `advN_skip`, `advN_multiplier`, `advN_target` | what the N-th `--advisors` scenario said |
| **`y_filled`**, `y_fill_bar_utc` | labels from here on: did the single limit fill, and in which bar |
| `y_t1_before_stop`, `y_t1_exit` | 1 = T1 before the stop; 0 = stop or time exit (see `y_t1_exit`); empty = no fill |
| `y_r_t1`, `y_r_live` | net R of the single limit with each exit |
| `y_mfe_r`, `y_mae_r` | best and worst excursion with only the stop working, in R of the line |
| `y_ladder321_filled`, `y_ladder321_r_live` | contracts filled per rung, for example `3\|2\|0`, and net R |
| `y_taken_headline` | 1 = the headline variant traded it |
| `y_label_end_utc` | end of the last bar any label used |

**Leakage.** Every column before `y_filled` was known at `decision_utc`; every `y_` column comes from later bars and
must never be a model input. When splitting for training, split by date and drop training rows whose
`y_label_end_utc` is after the first test `decision_utc`. Train only on features the live snapshot also carries, and
skip rows with `y_t1_exit` = `ROLL` or `END_OF_DATA`: their outcome was cut short. Labels work each setup alone at the
full budget, so they do not depend on other trades.

## 9. Known limits

- 1-minute bars: queue position, spread and sub-minute order are unknown. The rules above are the pessimistic side.
- Live also cancels some orders when a killzone closes (`LiveEngineRunner.checkStaleOrders`); not modelled.
- Advisors get every completed bar before the decision on it, as the live engine feeds them, and at a roll the
  closes of earlier days restated on the new contract's scale. An advisor without data for a setup (not in the
  build, no historical file for those dates, still warming up) passes it unchanged. The report counts the setups an
  advisor had data for and says so in bold when that is none: such rows equal the plain strategy and test nothing.
  The trend advisor needs 20 completed days first. The gamma advisor needs a history file covering the dates
  (`-Dgex.file=<path>`); today's file says nothing about past years. The news advisor needs a calendar covering
  the dates (`-Dnews.calendarFile=<path>`, see `NEWS.md`). The order-flow advisor needs `--trades` for the traded symbol.
  The model advisor (package 08) is not part of this build yet.
- The strategy can approve a setup when price is already past its stop (seen once on MES in the repo's week). The
  live engine would fill and flatten at once; the backtest does the same.
- Results of a lost account restart at $50,000, so "net $" is the sum over accounts, not one account's balance.

Sources: Databento [OHLCV schema](https://databento.com/docs/schemas/ohlcv.md) (`ts_event` = interval start, 1e-9 prices,
no row for a minute without trades), [continuous contracts](https://databento.com/docs/examples/symbology/continuous.md)
(unadjusted, `instrument_id` = underlying contract), [batch downloads](https://databento.com/docs/api-historical/batch).
