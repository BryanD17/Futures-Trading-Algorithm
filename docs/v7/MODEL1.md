# Model 1: both strategies on one account

`config/profiles/practice.properties` switches the practice account to this (`live.strategy=COMBINED`). It is for a **practice
account only**, and it has not had a single real fill yet.

## What it trades

Only MNQ (Micro Nasdaq), up to **5 contracts**, with two strategies that share the account:

- **Momentum** ([MOMENTUM.md](MOMENTUM.md)): decides every half hour from 10:00 to 15:00 New York time, closes at 15:30.
- **V7**: waits with a limit order for a pullback after a liquidity sweep. Its entry, stop and targets are its own, unchanged.

**One trade at a time.** While a trade is open or an entry order waits, every new signal is skipped and not made up for later. First
come, first served. In window 1 such a line says `SKIPPED`. Neither strategy closes or changes a trade of the other.

## How big a trade is

One trade risks **at most $550** at its stop, before fees and slippage (one MNQ point is $2 per contract):

| | Stop | Contracts |
|---|---|---|
| Momentum | 55 points from its entry limit | 5 (5 x 55 x $2 = $550) |
| V7 | its own | $550 / ($2 x points to the stop), rounded down, at most 5. A stop over 275 points: no trade |

The size stays the same on a losing day. The ladder is not used, and the trend, gamma, order-flow and model checks change nothing here.
The news pause works for both.

## When it stops

The day here is the **Topstep trading day: it starts at 17:00 Chicago time**. The result of the day is what was booked plus the open
trade, valued at the best and the worst price of every minute.

| `account.phase` | Day ends when it is up | Day ends when it is down | Phase is done at |
|---|---|---|---|
| `EVAL` | $1,550, or what is still missing to $3,000 if that is less | $1,000 | $3,000 booked |
| `FUNDED` | what is still missing to $3,000 | $700 | $3,000 booked |

When a day ends, it cancels waiting entries, closes the trade at the market price, and opens nothing until the next trading day. The
stop order stays until Topstep has accepted the closing order; if that fails, it tries again every minute.

- It looks **once a minute** and closes at the market price. A day can end below its win limit or beyond its loss limit.
- **All amounts are before fees**, because the engine does not count fees. Your real balance is lower. Before you believe
  `EVAL PASSED`, look at the balance in TopstepX.
- The other protections work as before: maximum loss limit, kill switch, 15:45 New York safety close.

## The two messages at the end of a phase

- `EVAL PASSED (+$3,000): stop. Activate the funded account, set account.phase=FUNDED, reset state`
- `HANDOFF: big day done (+$3,000). The owner trades the $250 days himself.`

After either of them it opens nothing any more, also not tomorrow and not after a restart.

## Switch the phase

1. **Stop** the engine. No trade may be open.
2. In `~/topstep-trading/engine.properties` change `account.phase=EVAL` to `account.phase=FUNDED` (or back).
3. Start again. A changed phase resets the saved state by itself: the phase profit starts at $0. Window 1 says `NEW PHASE`.

**Start the same phase again** (for example a new evaluation after a failed one): stop the engine, delete the state file, start.

```bash
rm ~/topstep-trading/combined.state
```

`topstep.allowedAccounts=PRACTICE` stays as it is: this program refuses every account that is not a practice account.

## Restart

Everything above is saved in `~/topstep-trading/combined.state` with every booked trade. So after a restart on the same day an ended
day stays ended, and the result of the day and of the phase go on where they were.

- **File missing or damaged**: it warns, keeps a damaged file as `combined.state.bad`, and starts at $0. An ended day is then open again.
- **A trade or order was open when the program died and is gone at the next start**: it cannot know the result. It says
  `UNKNOWN RESULT` and does not trade until the next trading day. The profit itself is corrected from TopstepX (next section).
- The kill switch and the maximum loss measurement are not saved; they start again with the program.

With `live.strategy=MOMENTUM` the day (profit stop and profit lock) is saved the same way, in `~/topstep-trading/momentum.state`.

## Trades you make by hand

At the start, and every minute while the account is flat, the program reads the balance and all trades of the account from TopstepX.
Those numbers replace its own: **after fees, and with your own trades in them**. So a profit you made by hand shortens the way to the
$3,000, a loss lengthens it, and both count for the day limits (+$1,550 / -$1,000).

- **Combine in `EVAL`**: phase profit = balance minus the starting balance. Nothing has to be typed in, whenever you traded.
- **Practice and funded accounts**: the balance does not tell the phase profit, so it adds up the trades since the last read. Trades from
  before the program's first day are not in it. To correct it by hand, stop the engine, set `phaseProfit=` and delete the lines
  `anchorAt=` and `anchorProfit=`.
- It sends no entry before the first successful read. A later read that fails keeps the last numbers.
- An evaluation counts as passed on profit after fees; the last trade aims $25 higher for that.
- "By hand" on the dashboard is every closing order this program did not send (its own are listed in `bot-orders.txt`).
- **Do not have a trade of your own open while it runs.** Open profit or loss of yours is not counted until you are flat. A position of up
  to 5 contracts looks like one of its own: it puts a stop on it and may close it. A larger one is left alone and blocks new entries.

## What you see at the start

In the `V7 BOOT SUMMARY` of window 1, on one line:

    strategy   COMBINED (model 1: momentum and V7, one position at a time), phase EVAL, phase profit +$0.00 of $3000, today +$0.00
    with limits +$1550 / -$1000, at most 5 MNQ and $550 risk a trade, state in /Users/you/topstep-trading/combined.state, momentum: 14/14 days of history

`NO TRADES NOW:` names the reason. `MISSING HISTORY` means that momentum does not trade; V7 still does.

## Settings

| Line in `engine.properties` | Default |
|---|---|
| `account.phase` | `EVAL` |
| `combined.maxRiskPerTrade` | 550 |
| `combined.eval.maxDailyWin` | 1550 |
| `combined.eval.maxDailyLoss` | 1000 |
| `combined.funded.maxDailyLoss` | 700 |
| `combined.phaseTarget` | 3000 |

None of them can be switched off: `0`, a negative number or a typo stops the start with an error. So does a daily loss above $1,000 or a
trade risk above the daily loss.

## Know this

- Two full stops in a row are $1,100. The second is cut at the daily limit, but only once a minute.
- Momentum skips holidays and early-close days. **V7 does not**: do not run the program on those days.
- V7 itself still leaves out a setup when one contract would risk more than what is left of the $1,000 day.
- To go back, set `live.strategy=MOMENTUM` or `V7` and start again with no trade open.
