# V7 order flow

A confirmation at entry, not a signal. Order-flow imbalance predicts futures prices only over very short
horizons, so this layer never opens a trade; it can only halve one. It has not been backtested here on real
trades, so whether it helps is unknown. Run it in `SHADOW` first and compare the logged features with results.

## What it does

| Setting | Default | Meaning |
|---|---|---|
| `advisor.orderflow.mode` | `OFF` | `OFF` opens no connection at all; `SHADOW` logs; `ACTIVE` applies |
| `orderflow.windowSeconds` | 60 | "Recent" |
| `orderflow.againstMultiplier` | 0.5 | Size multiplier when delta is clearly against the trade |

The size is reduced only if all of these hold; a short is the exact mirror of a long:

1. `delta / volume` over the window is at or beyond 0.20 against the trade (a 60/40 split).
2. The window holds at least 100 trades. With 100 balanced trades the ratio's standard deviation is about 0.1.
3. No divergence and no absorption in favour of the trade.

These are conventional round numbers, not fitted. They are constants in `OrderFlowTracker` and `OrderFlowAdvisor`.
Do not tune them on the data that is then used to judge them.

**Swept level**: `SetupSnapshot` has no field for it, so it is the band between stop and entry, where the sweep
extreme lies by construction. An extreme beyond the stop is a broken level and counts for nothing.

- **Divergence** (10 windows): price made a new extreme in the band, compared with the extreme more than one window
  earlier, while cumulative delta at that point was better than at the earlier one.
- **Absorption** (last window): delta clearly against, volume at least 1.5x the average of the 9 earlier windows, yet
  price moved at most half their average range.

| Feature | |
|---|---|
| `orderflow.deltaRatio` | -1 (all sellers) to +1 (all buyers), not flipped for shorts |
| `orderflow.volume`, `orderflow.ageSeconds` | contracts in the window; age of the newest trade |
| `orderflow.divergence`, `orderflow.absorption` | 1 or 0, in favour of the trade |
| `orderflow.cumDelta` | delta since 18:00 ET. **Left out unless the data covers the whole session**, so live it needs a stream that has run unbroken since 18:00 |

**No opinion** (pass, no features): no trade in the window, or data not unbroken over the last 10 windows (10 minutes
by default). That includes start-up, any reconnect, an unreadable trade, and more than 262,144 trades in the lookback.

Two limits to know: trades are read as of `decisionTime`, so the reading describes the moment of the signal, not a
limit fill minutes later. And while a connection dies silently, up to 30 s pass before it is noticed.

## Live source: TopstepX market hub

`MarketHubStream` receives market data only and cannot send an order. Run it on the owner's computer (H6).

| Fact | Source |
|---|---|
| Hub `https://rtc.topstepx.com/hubs/market` | [Connection URLs](https://gateway.docs.projectx.com/docs/getting-started/connection-urls) |
| WebSocket only, negotiation skipped, token in `?access_token=` (shown there for the user hub) | [Realtime](https://gateway.docs.projectx.com/docs/realtime/) |
| `GatewayTrade`: `symbolId`, `price`, `timestamp`, `type` (`TradeLogType` Buy 0, Sell 1), `volume` | same |
| Second API session: `GatewayMarketDataReplaced`, data stops, subscribing returns 4 | same |
| `GatewayLogout`: token revoked, do not reuse it | same |
| Connection limit per user, HTTP 429; other endpoints 200 requests / 60 s, `retrieveBars` 50 / 30 s | [Rate limits](https://gateway.docs.projectx.com/docs/getting-started/rate-limits) |
| Session token lasts 24 hours | [Validate session](https://gateway.docs.projectx.com/docs/getting-started/validate-session) |
| JSON framing, 0x1e separator, message types | [SignalR HubProtocol](https://raw.githubusercontent.com/dotnet/aspnetcore/main/src/SignalR/docs/specs/HubProtocol.md) |
| Ping 15 s, server timeout 30 s | [SignalR configuration](https://learn.microsoft.com/aspnet/core/signalr/configuration) |

**Not confirmed by official documentation. Check on the practice account in `SHADOW` before `ACTIVE`:**

- `SubscribeContractTrades(contractId)` is known from third-party clients only.
- The event arguments (contract id, then an array of trades) come from a
  [third-party client](https://hunter547.github.io/TopstepX-API). One trade or an array are both accepted.
- **Whether `type` is the aggressor.** The official enum says Buy / Sell without saying whose side; that same client
  calls 0 "Bid" and 1 "Ask", which could mean the opposite. If it is inverted, the advisor shrinks the wrong
  trades. See the check below.
- The exact shape of a subscribe reply.

### Aggressor check (do this before `ACTIVE`)

`config/profiles/practice.properties` ships with `advisor.orderflow.mode=SHADOW` for this reason: in `SHADOW` the stream
runs and the features are logged, but no trade is changed.

1. Run the engine on the practice account during regular hours (09:30 to 16:00 ET) with the mode at `SHADOW`.
2. Wait for the line `[orderflow] market hub live`. If it never comes, the subscribe call or reply differs from what
   is assumed above: the log says `trades refused` or `subscription not confirmed`. Stay in `SHADOW` and report it.
3. Wait for `[orderflow] aggressor check MNQ: 'type' matched the tick rule on N% of 2000 price-changing trades`. The
   stream compares every trade that changed the price with the tick rule (a trade above the previous price was most
   likely started by a buyer). It appears once per connection and symbol, within minutes in a busy market.
   - **60% or more**: `type` is the aggressor, as assumed.
   - **Below 50%**: it is logged as an error with the word `INVERTED`. Do not switch to `ACTIVE`; the mapping in
     `MarketHubStream.print` has to be swapped first.
   - **In between**: no verdict. Look at two or three more connections (restart, or other days) before deciding.
4. Only after a clear pass on at least two different days set `advisor.orderflow.mode=ACTIVE` in
   `~/topstep-trading/engine.properties`.

The tick rule is a rough yardstick, not a measurement of the truth; the thresholds above are deliberately far apart.

Reactions: a drop, 30 s of silence, a 429 or a revoked token leads to a reconnect with backoff (1 to 60 s, at least 60 s
after a 429) with the token and contract ids asked for again.

**A replaced session stops the stream until the engine restarts**, because reconnecting would cut off the other
program in turn and the two would fight. This happens when anything else logs in to the API with the same account and
opens market data: a second copy of the engine, a script, a third-party tool. The log then shows an error starting
`ORDER FLOW IS OFF`, repeated every 5 minutes for as long as it lasts, and every decision carries the advisor reason
`no or stale order flow`. Trading goes on without the order-flow layer. To fix it, close the other program and restart
the engine.

**Wiring.** `LiveEngineRunner` starts the stream after the history has loaded, for the traded symbols, unless the mode is
`OFF`, and closes it on shutdown. It uses the engine's session token, which the engine renews every 30 minutes; if the server
refuses or revokes that token, the stream logs in again once per attempt. A failing stream changes nothing but the advisor,
which then passes every setup with `no or stale order flow`.

**Age of the reading.** `decisionTime` is the OPEN of the deciding 1-minute bar, so the reading ends about a minute or more
before the order is sent, live and in the backtest alike.

The token is part of the URL. No URL or exception text is logged. Never run the engine with
`-Djdk.httpclient.HttpClient.log` set: that JDK switch prints request URLs.

## History: Databento `trades` CSV

`DatabentoTradesCsv` streams one row at a time:

```java
try (var csv = DatabentoTradesCsv.open(path, "MNQ.c.0", rangeStart)) {
    var tracker = new OrderFlowTracker();
    var advisor = new OrderFlowAdvisor(symbol -> tracker);
    // per setup, in ascending time order
    csv.advanceTo(setup.decisionTime(), tracker);
    Advice advice = advisor.advise(setup);
}
```

- `side` is the aggressor: `A` seller, `B` buyer, `N` not specified (volume counted, delta not).
  [Trades schema](https://databento.com/docs/schemas/trades.md)
- `price` is an integer in units of 1e-9 unless decimal prices were requested; INT64_MAX or empty is undefined.
  [Common fields](https://databento.com/docs/standards-and-conventions/common-fields-enums-types)
- `ts_event` is the matching engine's time, `ts_recv` the capture time. Trades are stamped `ts_recv`, the later one, so
  nothing is used before it could be known. If it is flagged unreliable (flag 8), `ts_event` is used.
- A channel gap (flag 4) or a contract roll restarts the 10 minute lookback.
- Request the file with symbol mapping if it holds more than one instrument. Files are zstd by default, which the JDK
  cannot read: use `zstd -dc file.csv.zst` into the stream constructor, or request plain or gzip.

**Size.** The CSV row layout is roughly 100 to 130 bytes. As an estimate, not a measurement, a busy index future at
1 million trades a day is over 100 MB of CSV a day and some 30 GB a year per symbol.
**Cost.** Billing is per GB of the uncompressed binary size, not the CSV size
([metered pricing](https://databento.com/docs/api-historical/basics/metered-pricing.md)). A binary trade is 48 bytes
going by its fields, so the example above is about 48 MB a day or 12 GB a year. Ask `metadata.get_cost` (free) for the
exact range first, and use a batch download: a repeated streaming request is billed again. Start with a month, or only
the hours around known setups (each needs the 10 minutes before the decision, and the session from 18:00 ET if
`orderflow.cumDelta` matters).
**Comparability.** Historical and live trades come from different feeds that may stamp and group trades differently, and
the live network delay is not in the history. A backtest result therefore does not carry over exactly.
