# Start here (Mac, Topstep practice account)

The program on your Mac watches MNQ, MES and MGC and trades MNQ and MGC on your **Topstep practice account** through
the TopstepX API. TradingView is a separate path (`docs/RUNBOOK_TRADINGVIEW.md`); you do not need it here.

**Nothing here is proven to make money.** See "What is unproven" before you use anything but a practice account.

## Once

1. Install Java 21 and Node 20 or newer.
2. Get a TopstepX API key and save your login in `~/.topstep/credentials.properties`.
   Both steps click by click: [TOPSTEP_SETUP.md](TOPSTEP_SETUP.md), sections 1 to 3.
3. In the project folder, copy the practice settings:
   ```bash
   mkdir -p ~/topstep-trading
   cp config/profiles/practice.properties ~/topstep-trading/engine.properties
   ```

These settings only accept an account that TopstepX itself reports as a practice account.

## Every trading day

1. VPN off, Mac plugged in, lid open. Do not run on days when the market closes early.
2. **Gamma levels**, before 09:30 ET. Without them, that check passes every trade. With no data vendor, type the numbers in:
   ```bash
   python3 tools/gex_fetch.py --enter NDX <index price> <MNQ price at that moment> <+1 or -1> <call wall> <put wall> <flip>
   ```
   Use `-` for a number you do not have. Other ways: [GEX_AND_TREND.md](GEX_AND_TREND.md).
3. **News**: the dates come by themselves. Only if you want forecasts used, save the weekly file yourself: [NEWS.md](NEWS.md).
4. **Start**, in two Terminal windows in the project folder:
   ```bash
   caffeinate -i ./gradlew :api-backend:bootRun      # window 1
   cd dashboard-frontend && npm install && npm run dev   # window 2
   ```
   Open http://localhost:3000, press **Start LIVE**, confirm. Loading takes a few minutes.
5. In window 1, read the block **V7 BOOT SUMMARY**. It must say `practice account: YES`. A line
   `!! DATA MISSING for ...` names the checks that will do nothing today. `model` is listed as missing until that part is merged.

## What a trade looks like in window 1

| Line | Meaning |
|---|---|
| `LIVE Signal APPROVED` | a setup passed the strategy and the risk limits |
| `ADVISOR: x0.5 \| news: ... \| trend: ... \| orderflow: ... \| gex: ...` | what each check said; `x0.5` = half size, `skip` = no trade |
| `[LADDER] MNQ BUY 3 @ ... resting` (up to 3 lines) | the entry limits wait at the broker |
| `[BRACKET] LADDER MNQ LONG 3 @ avg ..., stop ...` | contracts filled, and their stop is in |
| `PARTIAL TP FILLED`, then `Stop moved to breakeven` | the first part took profit, the rest cannot lose more than costs and slippage |
| `closed for fills: news: ...` | the news pause cancelled entries that had not filled |

`LIVE Signal DENIED` or `Signal SKIPPED` gives the reason. Many days have no trade.

## Stop

| You want | Do |
|---|---|
| No new trades | **Pause** |
| Out of the open trade | **Flatten All** |
| Done for the day | **Stop**, then close window 1 |
| Emergency | **KILL SWITCH** |
| The dashboard does not answer | cancel all orders and close the position **in TopstepX** |

Then look at TopstepX: no position and no working orders. Closing the window alone does not close a trade.

## Order flow: check the direction first

Order flow starts in `SHADOW`: it is logged and changes nothing. TopstepX does not document whether its buy/sell flag means what
we assume. Look for `aggressor check MNQ` in window 1. Only after 60% or more on two different days change
`advisor.orderflow.mode` to `ACTIVE`; if it says `INVERTED`, leave it. Steps: [ORDER_FLOW.md](ORDER_FLOW.md).

## Limits you must know

- **If the Mac or the internet dies while entry limits rest, one can fill at Topstep with no stop**, because the program
  places the stop after the fill. Open TopstepX (phone works) at once: cancel the orders, or set a stop by hand.
- Fills are noticed about every 2 seconds, so even normally a new fill is without its stop for a few seconds.
- **A restart sets the daily loss count and the maximum-loss measurement back to zero.** Topstep keeps counting. Do not
  restart to keep trading after a losing day.
- Do not trade the same account by hand while it runs.

## What is unproven

- That it makes money. The repo holds one week of data, far too little. Buy history and run the [backtest](BACKTEST.md) first.
- That the news, trend, gamma and order-flow checks help. They can only skip a trade, shrink it or take profit earlier.
- Real TopstepX behaviour. All tests use a fake broker on the build machine. Watch the first trades from start to finish.
- The Lucid copier is **off**. Read [LUCID_FOLLOWER.md](LUCID_FOLLOWER.md) and get Topstep's and Lucid's written answers before using it.
