# V7 build spec

Owner-approved 2026-12-22. Leader = the owner's own Topstep account (PRACTICE first), traded by the Java
engine through the TopstepX API from the owner's own computer. TradingView gets the same entry upgrade and
stays a separate, standalone path. Nothing here promises profit; the backtest decides what stays on.

## Hard rules (a reviewer rejects any PR that breaks one)

- **H1 Off = unchanged.** With every V7 key at its default, signals, orders and `parity/java_signals.csv`
  (sha256 `1926014584d8...bdbd7d`) are byte-identical to `a4e1ac4`.
- **H2 Advisors only reduce.** Skip, shrink, or a closer target. Never add size, widen a stop, flip or create a trade.
  Missing, stale or broken data = the setup passes through unchanged.
- **H3 Every filled contract has a working stop** at the broker, of the filled quantity, at all times. If that
  cannot be guaranteed, flatten.
- **H4 One direction.** Never long and short at the same time, on any instrument or account the code controls.
- **H5 Leader guard.** LIVE needs `live.enabled=true`. `topstep.allowedAccounts=PRACTICE` refuses any account the
  API does not identify as a practice account. No code sends an order in a test, a build or CI.
- **H6 Topstep rules** (help.topstep.com/en/articles/11187768): orders only from the owner's own device, never a
  VPS/VPN/remote server; no HFT; not on Live Funded accounts. Do not add anything that lets a server trigger an order.
- **H7 No look-ahead.** Decisions use only data stamped at or before `SetupSnapshot.decisionTime`.
- **H8 No secrets** in git, logs, URLs or test fixtures. Keys live in `~/.topstep/credentials.properties`,
  `~/topstep-trading/` or environment variables on the owner's machine.
- **H9 No invented numbers.** Unit tests may use synthetic bars; never present synthetic results as performance.
- **H10 Small.** Reuse what exists. No new framework, no new runtime dependency without a reason in the PR.

## Shared contracts (branch `feat/v7-00-foundation`; do not change signatures without the reviewer's OK)

`advice/SetupSnapshot`, `advice/Advice`, `advice/SignalAdvisor`, `advice/AdvisorChain`, `entry/EntryLadder`,
and all V7 keys in `EngineConfig` (already registered; do not edit that block).

Advisor names and order: `news`, `trend`, `orderflow`, `gex`, `model`. Feature names are `<advisor>.<camelCase>`.

## Work packages

| # | Package | Owns |
|---|---|---|
| 01 | Topstep connection | `connector/*`, `legacy/`, `LiveTradingRemovedException`, `TradingEngineMain`, `EngineFacade.startLive`, constructor + `createConnector` of `LiveEngineRunner`, `ControlController`, dashboard banner, `docs/v7/TOPSTEP_SETUP.md` |
| 02 | Ladder + advisor wiring, live and SIM | `execution/*`, signal/fill handling in `LiveEngineRunner`, `SimEngineRunner`, `entry/*` |
| 03 | News | `news/*`, `advice/NewsAdvisor` |
| 04 | Backtest | `backtest/v7/*`, `tools/backtest_*.py`, `docs/v7/BACKTEST.md` |
| 05 | TradingView | `pine/*`, `tools/pine_*.py`, `tools/payload_check.py`, runbook |
| 06 | Order flow | `orderflow/*`, `advice/OrderFlowAdvisor` |
| 07 | GEX + daily trend | `gex/*`, `advice/GexAdvisor`, `advice/TrendAdvisor`, `tools/gex_*.py` |
| 08 | Trained model | `tools/train_model.py`, `advice/ModelAdvisor` |
| 09 | Lucid follower | `follower/*` |

## Build and test

`gradle build` runs in GitHub Actions on every PR and is the authority. In the Claude workspace, `jt [Pattern...]`
(`/home/claude/bin/jt`) compiles and runs trading-engine tests in about 30 s; one logging test
(`EngineTelemetryTest.ringKeepsLast200`) fails there only because of an older logback.

## Secrets

`~/.topstep/credentials.properties`: `apiUrl`, `username`, `apiKey`, `accountId`. The owner types them in himself.
