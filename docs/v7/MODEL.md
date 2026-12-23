# V7 setup model

**No trained model ships with this repo.** Training needs at least 500 filled setups; the repo holds a few weeks of
bars, which is far too little. Until you train one, the model part does nothing.

## What it does

The strategy finds a setup. The model then answers one question: *how often did setups that looked like this reach
T1 before the stop?* It learns that from your own backtest. A weak setup is skipped or traded at half size.

It is a filter. It cannot create a trade, add size, flip direction or move a stop. That is the "discretion" it builds:
which of the strategy's setups to leave alone.

It learns only when you run the command below. It never changes itself while trading.

## Train it

Once:

```bash
pip install -r tools/requirements-model.txt
```

1. Get at least 3 years of data and run the backtest ([BACKTEST.md](BACKTEST.md)), with the advisors in SHADOW so
   their numbers land in `setups.csv`. Leave `model` out of the list:

   ```bash
   ./gradlew :trading-engine:backtestV7 --args="--mnq data/databento --mes data/databento --advisors news=SHADOW,trend=SHADOW,gex=SHADOW"
   ```

2. Train (minutes at most; no GPU):

   ```bash
   python3 tools/train_model.py data/backtest_v7/setups.csv
   ```

3. Read `data/model/model_report.md`. If, and only if, line 3 says **APPROVED**, install the model and restart the engine:

   ```bash
   cp data/model/setup_model.json ~/topstep-trading/setup_model.json
   ```

4. Watch it in SHADOW first (`advisor.model.mode=SHADOW` logs `model.pWin` and changes nothing), then set `ACTIVE`.

**Monthly:** add the new month of data, repeat 1 to 3. Pass `--prior-trials N` with the number of models you have already
trained on this data: each new look is another chance to get lucky, and the test gets stricter to match. If the new model is
not approved, that is evidence against the old one too; set the mode back to SHADOW.

Remove the file, or set `advisor.model.mode=OFF`, to switch it off.

| Option | Meaning |
|---|---|
| `--r-column y_r_t1` | judge by "everything out at T1" instead of the live bracket (`y_r_live`) |
| `--features a,b,c` | use only these inputs; they must be on the allowed list |
| `--prior-trials N`, `--seed N`, `--out DIR` | earlier attempts, random seed, output folder |

The engine reads `model.file` (empty = `~/topstep-trading/setup_model.json`) once at start.
`model.skipBelow` above 0 replaces the model's own skip line; that value was not tested by the report.

## Read the report

- **Gates.** All four must pass, otherwise `approved` is false and the engine ignores the model even in ACTIVE:
  1. its probabilities beat simply quoting the usual win rate;
  2. average R after costs is better with the model, and the whole confidence interval is above zero;
  3. it also beats *trading smaller at random in the same period*, and that whole interval is above zero too. Each of the five
     test periods is compared with itself. So neither "skip everything in a losing strategy" nor "happened to trade
     less in a bad month" counts as skill.
  4. average R with the model is above zero. A filter that only makes a losing strategy lose less is not approved.
- **AUC**: 0.50 = coin flip. Expect 0.52 to 0.60 if there is anything there. Much higher usually means a leak.
- **Calibration**: when it says 40%, about 40% should have won.
- **By year**: a gain that comes from one year only is weak evidence.
- **What it leans on**: inputs near 0 were not useful.

Everything in the report is out of sample. "Not approved" is the most likely result, and a useful one.

## How it is tested

- **Walk-forward.** Train on the past, test on the next block, five times. The first 40% is only ever used for training.
  Training setups whose outcome was not settled a full day before the test block are dropped.
- **Two candidates**: a regularised logistic regression and small boosted trees. The trees win only if they are better on both
  out-of-sample log loss and average R. Settings, probability calibration and thresholds are picked inside the
  training part, never on the test blocks.
- **Interval**: resamples whole trading days inside each test period, 95% shared over every look at the data (Bonferroni).
- **Half size is counted honestly**: half of one contract is still one contract.
- **Minimum data**: 500 filled setups, 150 of the rarer outcome, 100 trading days. That leaves about 300 test setups, where
  average R is still only known to about ±0.14 R. Below it the tool refuses and writes nothing.
- **Inputs** come from a fixed list of numbers known at decision time. Label columns (`y_*`), advisor verdicts and unknown
  columns stop the run. So does an allowed column that predicts the result too well to be honest.

**How often does it approve a useless model?** Measured on synthetic random data where no input has any link to the result
(900 setups per run). Approved by mistake:

| Win rate of the made-up strategy | logistic only, 1000 runs each | both candidates (the default), 200 runs each |
|---|--:|--:|
| steady, about break-even | 0.2% | 0.0% |
| steady, loses money | 1.4% | 1.0% |
| drifts slowly up and down, about break-even | 0.3% | 0.5% |
| drifts slowly up and down, loses money | 1.1% | 3.0% (6 of 200) |
| drifts, and wins and losses come in runs, about break-even | 0.4% | not measured |
| drifts, and wins and losses come in runs, loses money | 1.1% | not measured |

200 runs are few: 6 of 200 fits a true rate anywhere from about 1% to 6%. The table was measured with gates 1 to 3 only.
The weak spot was a strategy that loses money, so gate 4 was added afterwards: with it, logistic only, 4 of 2000 runs were approved (0.2%; 1 of 500 on
the drifting, losing strategy) and 0 of 100 with both candidates on the drifting, break-even one.

## When the engine passes a setup through unchanged

No file; broken file or another version (also logged as an error); not approved; another symbol than it was trained on; more than
30% of its inputs missing; or a setup from the training period. The last one means a backtest with `model=ACTIVE` only
shows an effect on data newer than the training data, which is the only fair test.

Up to 30% missing inputs are filled with the training median. So keep the advisors you trained with at least in SHADOW
when trading live, or their inputs will be missing.

## Limits

- It learns from filled setups: "win chance" means *if the entry fills*.
- Labels come from a simulated single limit at full size, not from your real fills or the 3-2-1 ladder.
- Other advisors may shrink the same trade; the report judges the model alone.
- An input known for under 70% of setups is dropped. Order flow has no history in 1-minute bars, so it is not used
  until such history exists.
- `news` and `gex` columns need history files covering the dates (`-Dnews.calendarFile=`, `-Dgex.file=`; see
  [BACKTEST.md](BACKTEST.md) section 9). Without them they stay empty; the report's "Not used" line shows what was missing.
- `core.*` inputs use the live snapshot's names. Rebuild `setups.csv` with a version that contains package 02, or several
  of them will be missing.
- The market changes. An approved model is evidence about the past, not a promise.

## For developers

The JSON (`format` `v7-setup-model`, `version` 1) holds everything needed to score. `score()` in `tools/train_model.py` and
`SetupModel.score` in Java are two copies of one formula, pinned to 1e-9 by
`trading-engine/src/test/resources/model/*.json` (random numbers, never approved). After a change:
`python3 tools/tests/model_fixture.py`.
