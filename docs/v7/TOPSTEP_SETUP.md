# Topstep setup (your Mac, your practice account)

All times are Central Time (CT). Checked against the official pages on 2026-12-22.

## The rules Topstep sets for API trading

From [TopstepX API Access](https://help.topstep.com/en/articles/11187768-topstepx-api-access):

- Orders may only come from **your own computer**. No VPS, no VPN, no remote server. Turn your VPN off first.
- No high-frequency trading.
- **Live Funded accounts may not use the API.** The engine refuses them.
- There is no sandbox. Topstep says to test on a Practice account, which is what this setup does.
- You are responsible for what the bot does.

A [Practice Account](https://help.topstep.com/en/articles/8284134-practice-account) needs an active Trading Combine
subscription. It starts at $150K whatever your Combine size, and you can reset it for free.

## 1. Install two things

- **Java 21** (exactly 21), for example Temurin 21 from https://adoptium.net. Check: `java -version`
- **Node 20 or newer** from https://nodejs.org. Check: `node -v`

If you have several Java versions, run this in the Terminal window you use:
`export JAVA_HOME=$(/usr/libexec/java_home -v 21)`

## 2. Get your API key

It costs $29 a month and you buy it yourself. Topstep's page lists a promo code, `topstep`, for 50% off.

1. Create an account at `dashboard.projectx.com`.
2. There: **Subscriptions → ProjectX API Access**, and subscribe.
3. In TopstepX: **Settings → API → Add Link**. Do this before step 4, or step 4 fails.
4. In TopstepX: **Settings → API → Add API Key**. Copy the key.

Treat the key like a password. Do not paste it in a chat, an email or this repository.

## 3. Save your login on your Mac

In Terminal:

```bash
mkdir -p ~/.topstep ~/topstep-trading
touch ~/.topstep/credentials.properties
chmod 600 ~/.topstep/credentials.properties
open -e ~/.topstep/credentials.properties
```

Type these four lines, with your own values, and save:

```
apiUrl=https://api.topstepx.com
username=YOUR TOPSTEPX USERNAME
apiKey=YOUR API KEY
accountId=YOUR PRACTICE ACCOUNT NAME
```

`accountId` must be the exact name or number of the practice account. API names start with `PRAC`. If you are not
sure, start the engine anyway: it refuses to trade and prints the list of your accounts. Copy the right one.

## 4. Copy the practice settings

From the project folder:

```bash
cp config/profiles/practice.properties ~/topstep-trading/engine.properties
```

This sets `live.enabled=true` and `topstep.allowedAccounts=PRACTICE`.

## 5. Start

Use two Terminal windows, both in the project folder.

```bash
# window 1: the engine (caffeinate keeps the Mac awake while it runs)
caffeinate -i ./gradlew :api-backend:bootRun

# window 2: the dashboard
cd dashboard-frontend && npm install && npm run dev
```

Open http://localhost:3000, press **Start LIVE**, and confirm.

## 6. Check before you walk away

- The banner goes from "LIVE — Topstep connected, loading history" to "LIVE — trading your Topstep account".
  Loading can take a few minutes. It does not trade while loading.
- Window 1 shows `Resolved trading account: PRAC...`. **If that is not your practice account, press Stop.**
- Window 1 shows `CONTRACT BINDING MNQ -> ... (source=BROKER_SEARCH ...)`.
- After the first fill, open TopstepX and check that you can see a stop order for the position.

Keep the lid open and the internet on. If the engine or the Mac dies, the stop and target already at Topstep stay
there, but nothing manages the trade. Manage it yourself in TopstepX.

## 7. Stop

| What you want | What to do |
|---|---|
| Pause new trades, keep managing the open one | **Pause** |
| Close the open trade now | **Flatten All** |
| Finish for the day | **Stop**: cancels resting entries, closes positions at market, shuts down |
| Emergency | **KILL SWITCH**: cancels entries, closes positions, blocks new orders until you restart window 1 |
| The dashboard does not react | In TopstepX, cancel all orders and close the position by hand |

Always look at TopstepX afterwards: no position, no working orders. Press **Stop** before closing window 1; closing
the window alone does not close a trade.

## Risk limits LIVE uses

LIVE uses the Topstep $50K profile. SIM and backtests keep the Lucid profile.

| Limit | Engine | Topstep $50K | Source |
|---|---|---|---|
| Daily loss | $1,000, then the kill switch | $1,000, optional at checkout | [Daily Loss Limit](https://help.topstep.com/en/articles/10490293-daily-loss-limit-in-the-trading-combine-and-express-funded-account) |
| Maximum loss | $2,000, then the kill switch | $2,000 | [Combine Parameters](https://help.topstep.com/en/articles/8284197-trading-combine-parameters) |
| Profit target | $3,000, then no new entries | $3,000 | same |
| Position size | 5 contracts (20 micros in scalp mode) | 5 minis or 50 micros | same |
| Flat by | 14:45, no entries until 17:00 | 15:10; Topstep starts flattening at 15:08 | [Trading hours](https://help.topstep.com/en/articles/8284206-when-and-what-products-can-i-trade) |

The numbers in the code match the official page, so none were changed. Things the engine does **not** handle:

- **Consistency target (55%)**: in a Combine, your best day must stay below 55% of the profit target ($1,650).
- **Holidays with an early close**: do not run the engine on those days
  ([holiday hours](https://help.topstep.com/en/articles/13350348-topstep-holiday-trading-hours)).
- The maximum loss is measured from the balance at start-up. Restarting starts that measurement again, and the daily
  loss count too. Do not restart to get around a limit.

## If it does not start

| Message | Meaning |
|---|---|
| `LIVE is off ...` | `live.enabled=true` is missing in `~/topstep-trading/engine.properties` |
| `Missing Topstep credentials` | The file from step 3 is missing or a line is empty |
| `Authentication rejected` | Wrong username or key, or the subscription or link from step 2 is not active |
| `Configured account ... not found among active accounts` | Copy the right name from the list in the message |
| `ACCOUNT REFUSED ...` | The account is not a practice account, or TopstepX did not prove that it is. The message says why |

`topstep.allowedAccounts=SIMULATED` also allows Trading Combine and Express Funded accounts. Leave it on `PRACTICE`
until you decide to change it.
