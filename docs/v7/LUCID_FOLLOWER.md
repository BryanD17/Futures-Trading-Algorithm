# Lucid follower

Copies the trades of your own Topstep account (the leader) to your Lucid accounts through CrossTrade.
Off by default, and in dry run when first switched on.

## Before you switch it on

1. **Ask Topstep in writing.** Their API page (https://help.topstep.com/en/articles/11187768-topstepx-api-access)
   does not address copying trades to another firm. Ask support: "May my own software, on my own computer, copy the
   trades of my Topstep account to my accounts at another firm?" Keep the answer.
2. **Ask Lucid the hedging questions** in `docs/LUCID_RULES.md` section 2 (OA-4). Lucid permits trade copiers, but counts
   opposite positions across firms as hedging.
3. **Never run the TradingView alert and this follower on the same Lucid account.** Neither knows about the other,
   so you would get double size or opposite trades. Do not trade these accounts by hand either.

## Setup

1. CrossTrade **Pro** plan ($49 a month when checked on 2026-11-05). The follower must read positions back, and that needs the API,
   which Standard does not include. Link each Lucid account under **Link Demo** (`docs/v6/RELAY_SETUP.md` section 6).
2. Put this in `~/topstep-trading/engine.properties` on your own computer, never in the repository:

```
follower.enabled=true
follower.dryRun=true
follower.url=https://app.crosstrade.io
follower.key=<CrossTrade API token: not the webhook secret>
follower.accounts=<account name 1>,<account name 2>
follower.profile=LUCID_FLEX_50K_FUNDED
```

3. Run the dry run for a few days. It opens no connection; the log shows each order as `NOT SENT`, account masked.
4. Set `follower.dryRun=false` with **one Tradovate practice account** in `follower.accounts` and check the list at the end.
5. Only then use a Lucid account. All accounts in the list must have the same plan.

| Setting | Default | Meaning |
|---|---|---|
| `follower.maxContracts` | 6 | most contracts per account, all symbols together. The plan's cap also applies: for a funded account the first scaling step (20 micros on 50K) |
| `follower.maxAgeSeconds` | 3 | an older leader fill is not copied |
| `follower.maxDriftTicks` | 12 | no copy when price moved further than this from the leader's fill |

## What it does

- **Entry:** each leader fill is copied as a market order of the same size and direction, with its own stop and target
  attached at the broker. Orders that are still waiting on the leader are not copied.
- **Exit:** when the leader closes, flattens or hits the kill switch, the follower closes, checks that the account is flat,
  and checks that no stop or target order is left. It repeats this, with an error in the log each time, until all three hold.
- **Partial profit:** the follower leaves **completely** at the leader's first target. A partial close would leave a stop
  that is too large and could open the opposite trade. It therefore misses the leader's runner.
- **Stop moves** are copied when they bring the stop closer. If a move fails, the previous stop stays.
- **No copy** when: the position is unknown, the account is opposite in any symbol, another follower account still
  holds the opposite side, it holds a position the follower did not open, the last exit is not confirmed, it is 16:30 to 18:00 ET, or the fill is late. Copied positions are closed
  at 16:40 ET. On days when CME closes early, set `follower.enabled=false`; the follower does not know the holidays.
- **Restart:** it remembers its own positions in `~/topstep-trading/follower-*.json` (no account names inside). It keeps one
  only if the leader still holds that side, otherwise it closes it.

## What it costs

- **Slippage on every entry.** The leader enters with a resting limit; the follower pays the spread and whatever price moved
  since. The engine looks for leader fills only every 2 seconds, and the relay adds more. One tick on one MNQ is $0.50, so
  4 ticks on 6 MNQ is $12 a trade per account. The same stop is also further away and the target nearer. The real figure is
  unknown until you compare fills on the practice account.
- The drift check uses the engine's last price, which comes from one-minute bars. In a fast market it can miss a move, so the
  age limit does most of the work. `maxAgeSeconds` counts from when the engine **noticed** the fill.
- Skipped copies: the follower will not have every leader trade.
- Lucid commission ($0.50 per side per MNQ) and the CrossTrade plan.

## When something goes wrong

The order call has no protection against duplicates (CrossTrade documents this), so an entry is **never sent twice**. If the
answer is unclear, the follower closes the account's position and watches for 45 seconds in case the order still arrives. That
can close a good copy; the alternative is a position whose stop it cannot see.

If the log repeats `NOT CONFIRMED FLAT`, close the position in Tradovate by hand. Until you do, that account can be
on the opposite side of the leader's next trade: the follower cannot stop the leader. If the log says working orders
`the follower does not know` remain, cancel them in Tradovate: a leftover stop opens a new position when price reaches it. While the relay is unreachable the follower
cannot close anything; the stop and target at the broker are what protects you. The same holds when your computer is off.
CrossTrade's "Block Signals", "Closing Only" and trading window act on webhooks, not on these API calls. To stop the
follower, use the engine's kill switch or `follower.enabled=false`.

## Checked on 2026-12-22, and not checked

From the CrossTrade documentation (https://crosstrade.io/docs/api/tradovate/overview, https://crosstrade.io/docs/tradovate/webhooks):
the API is made for your own software (token in a header); webhooks also answer senders other than TradingView, but the API
returns order ids and positions, so the follower uses that. Paths under `/v1/api/tv/accounts/{account}`:
`POST /orders/place` (`instrument, action, qty, orderType, tif, takeProfit, stopLoss, orderId`), `POST /positions/close`,
`GET /positions`, `GET /orders`, `PUT /orders/{id}/change`, `POST /orders/{id}/cancel`. Limit: 180 requests a minute per user.

**No request was ever sent to CrossTrade.** The documentation shows no sample answer for the two reads. If they look different
from what the code expects, it treats the position as unknown and copies nothing. Check on the practice account:

1. An entry shows the right size, one stop and one target in Tradovate, and the log says `copied`.
2. A stop move by the leader moves that stop, and the target is still linked to it.
3. A leader exit leaves no position **and no working order**. The API page does not say whether `/positions/close` cancels them; the
   follower cancels its own if they remain.
4. With the network cable out during an exit, the log repeats the error, and the position closes when the network is back.
5. In the week the contract rolls, both sides trade the same month (`MNQ1!` is CrossTrade's front month).
