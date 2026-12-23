#!/usr/bin/env python3
"""Build the daily gamma levels file for the engine (docs/v7/GEX_AND_TREND.md).

Run it yourself, on your own computer, once before the 09:30 ET open:

  python3 tools/gex_fetch.py --mnq 28010 --mes 7012 # FlashAlpha (your own key) + futures prices typed in
  python3 tools/gex_fetch.py --topstep-history      # read those two prices with your TopstepX login instead
  python3 tools/gex_fetch.py --enter NDX 27876.5 28010.25 +1 28000 27000 27365   # no vendor at all
  python3 tools/gex_fetch.py --csv my_levels.csv    # rows you exported yourself

--enter takes: underlying spot futuresPrice netGex callWall putWall flip ("-" = unknown; only the
sign of netGex matters). The CSV columns are the history columns below.

Key: environment variable FLASHALPHA_API_KEY, or the line flashalphaApiKey=... in
~/topstep-trading/gex.properties. It is sent in a header and never printed.
Reads market data only; it cannot place an order. Standard library only.

--topstep-history opens a second API-key login next to a running engine. Topstep documents that a second
API-key session can take over the engine's market-data stream; this tool only makes history calls and never
connects to the Market Hub, but Topstep does not say that this is safe, so it is off unless you ask for it.
Do not use it while the engine is trading.
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import json
import math
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
UTC = dt.timezone.utc
FUTURE_OF = {"NDX": "MNQ", "SPX": "MES"}
COLUMNS = ["asOf", "underlying", "spot", "futuresPrice", "netGex", "callWall", "putWall", "flip"]
FLASHALPHA = "https://lab.flashalpha.com/v1/stock/{}/summary"
MAX_BAR_GAP = dt.timedelta(minutes=15)


class GexError(Exception):
    """A problem to show to the owner as one line."""


# ---- pure helpers -----------------------------------------------------------------------------

def parse_time(text):
    """ISO-8601 with any number of fraction digits -> aware UTC datetime."""
    s = str(text).strip().replace("Z", "+00:00")
    if "." in s:
        head, tail = s.split(".", 1)
        digits = len(tail) - len(tail.lstrip("0123456789"))
        s = head + "." + tail[:digits][:6].ljust(6, "0") + tail[digits:]
    t = dt.datetime.fromisoformat(s)
    if t.tzinfo is None:
        raise ValueError(f"time without a zone: {text}")
    return t.astimezone(UTC)


def iso(t):
    return t.astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def index_price_time(t):
    """When an index print seen at t was made: t itself in the cash session, else the last 16:00 ET close.

    Holidays and early closes are not known here. Most end in "no futures bar". On a cash holiday with
    futures trading the result is only right if the vendor's price time is the real last print: type the prices.
    """
    e = t.astimezone(ET)
    if e.weekday() < 5 and dt.time(9, 30) <= e.time() <= dt.time(16, 0):
        return t.astimezone(UTC)
    day = e.date() if e.time() > dt.time(16, 0) else e.date() - dt.timedelta(days=1)
    while day.weekday() >= 5:
        day -= dt.timedelta(days=1)
    return dt.datetime.combine(day, dt.time(16, 0), ET).astimezone(UTC)


def number(v):
    """float, or None for blank / "-" / null / NaN."""
    if v is None or str(v).strip() in ("", "-"):
        return None
    f = float(v)
    return f if math.isfinite(f) else None


def snapshot(as_of, underlying, spot, futures_price, net_gex, call_wall, put_wall, flip, source):
    """One validated entry. The engine repeats these checks (gex/GexSnapshot.java)."""
    u = str(underlying).strip().upper()
    if u not in FUTURE_OF:
        raise GexError(f"underlying must be NDX or SPX, got {underlying}")
    spot, futures_price, net_gex = number(spot), number(futures_price), number(net_gex)
    if spot is None or spot <= 0 or futures_price is None or futures_price <= 0:
        raise GexError(f"{u}: spot and futures price must be > 0")
    if net_gex is None:
        raise GexError(f"{u}: net GEX is missing")
    ratio = futures_price / spot
    if not 0.9 < ratio < 1.1:
        raise GexError(f"{u}: futures/index = {ratio:.4f} is not plausible; check both prices")
    levels = {"callWall": number(call_wall), "putWall": number(put_wall), "flip": number(flip)}
    return {
        "asOf": iso(as_of), "underlying": u, "spot": spot, "futuresPrice": futures_price,
        "netGex": net_gex, **levels, "source": source,
        "future": FUTURE_OF[u], "ratio": round(ratio, 8),
        # for reading and drawing; the engine maps the index levels itself with the same ratio
        "futuresLevels": {k: None if v is None else round(v * ratio, 2) for k, v in levels.items()},
    }


def bar_close_at(bars, when):
    """Close of the last 1m bar that had ENDED by `when` (bar "t" = its start); None if older than 15 min."""
    best = None
    for b in bars:
        end = parse_time(b["t"]) + dt.timedelta(minutes=1)
        if end <= when and (best is None or end > best[0]):
            best = (end, float(b["c"]))
    return best[1] if best and when - best[0] <= MAX_BAR_GAP else None


def from_flashalpha(doc):
    """FlashAlpha stock summary -> everything except the futures price."""
    exp, price = doc.get("exposure"), doc.get("price") or {}
    sym = doc.get("symbol", "?")
    if not exp:
        raise GexError(f"{sym}: the vendor has no options data loaded right now")
    delayed = doc.get("snapshot_as_of") or {}
    as_of = parse_time(delayed.get("captured_at") or doc["as_of"])
    spot = number(price.get("last")) or number(price.get("mid"))
    status = exp.get("gamma_flip_status")   # "available", or the reason the flip is unverified
    return {
        "as_of": as_of, "underlying": sym, "spot": spot, "net_gex": exp.get("net_gex"),
        "call_wall": exp.get("call_wall"), "put_wall": exp.get("put_wall"),
        "flip": exp.get("gamma_flip") if status in (None, "available") else None,
        # no price time = unknown moment: the Topstep lookup refuses it rather than guess
        "price_time": index_price_time(min(as_of, parse_time(price["last_update"]))) if price.get("last_update") else None,
    }


# ---- network ----------------------------------------------------------------------------------

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect would carry the key header to another address."""

    def redirect_request(self, *args, **kwargs):
        return None


def http_json(url, headers=None, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, headers={
        "Accept": "application/json", "Content-Type": "application/json", "User-Agent": "gex-fetch/1", **(headers or {})})
    try:
        with urllib.request.build_opener(_NoRedirect).open(req, timeout=30) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as e:
        hint = {401: "key not accepted", 403: "not in your plan", 429: "daily limit reached"}.get(e.code, "")
        raise GexError(f"{url}: HTTP {e.code} {hint}".strip()) from None
    except (urllib.error.URLError, TimeoutError, ValueError) as e:
        raise GexError(f"{url}: {getattr(e, 'reason', e)}") from None


def read_props(path):
    if not path.is_file():
        return {}
    lines = (line.strip() for line in path.read_text().splitlines())
    return {k.strip(): v.strip() for k, v in (x.split("=", 1) for x in lines if "=" in x and not x.startswith("#"))}


class Topstep:
    """1m closes from the owner's own TopstepX API login (history calls only)."""

    def __init__(self, props, call=http_json):
        if not all(props.get(k) for k in ("apiUrl", "username", "apiKey")):
            raise GexError("no Topstep credentials: pass --mnq and --mes instead")
        base = props["apiUrl"].rstrip("/")
        if not base.lower().startswith("https://"):
            raise GexError("apiUrl must start with https://")
        self.base, self.call = base if base.endswith("/api") else base + "/api", call
        auth = call(self.base + "/Auth/loginKey", None, {"userName": props["username"], "apiKey": props["apiKey"]})
        if not auth.get("token"):
            raise GexError(f"Topstep login refused (errorCode {auth.get('errorCode')})")
        self.headers = {"Authorization": "Bearer " + auth["token"]}

    def price(self, future, when):
        found = self.call(self.base + "/Contract/search", self.headers, {"searchText": future, "live": False}).get("contracts") or []
        mine = [c for c in found if (c["id"].split(".") + [""] * 4)[3] == future]
        contract = next((c for c in mine if c.get("activeContract")), mine[0] if mine else None)
        if contract is None:
            raise GexError(f"no {future} contract found")
        r = self.call(self.base + "/History/retrieveBars", self.headers, {
            "contractId": contract["id"], "live": False, "unit": 2, "unitNumber": 1, "limit": 60, "includePartialBar": False,
            "startTime": iso(when - dt.timedelta(minutes=30)), "endTime": iso(when)})
        close = bar_close_at(r.get("bars") or [], when)
        if close is None:
            raise GexError(f"no {future} bar near {iso(when)} (holiday or early close?): pass --{future.lower()}")
        return close


# ---- output -----------------------------------------------------------------------------------

def write_json(path, snaps, now):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps({"version": 1, "createdAt": iso(now), "snapshots": snaps}, indent=2) + "\n")
    os.replace(tmp, path)   # the engine never sees half a file


def append_history(path, snaps):
    """One row per snapshot; the same (asOf, underlying) is written once."""
    old = list(csv.DictReader(path.open(newline=""))) if path.is_file() else []
    have = {(r["asOf"], r["underlying"]) for r in old}
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", newline="") as f:
        w = csv.DictWriter(f, COLUMNS, extrasaction="ignore")
        if not old and path.stat().st_size == 0:
            w.writeheader()
        for s in snaps:
            if (s["asOf"], s["underlying"]) not in have:
                w.writerow({k: "" if s[k] is None else s[k] for k in COLUMNS})


# ---- modes ------------------------------------------------------------------------------------

def fetch_all(symbols, key, typed_prices, topstep, call=http_json):
    """Returns (snapshots, errors); one index failing does not lose the other."""
    snaps, errors, client = [], [], None
    for u in symbols:
        try:
            v = from_flashalpha(call(FLASHALPHA.format(u), {"X-Api-Key": key}))
            price = typed_prices.get(FUTURE_OF[u])
            if price is None:
                if v["price_time"] is None:
                    raise GexError(f"{u}: the vendor gave no price time: pass --{FUTURE_OF[u].lower()}")
                client = client or topstep()
                price = client.price(FUTURE_OF[u], v["price_time"])
            snaps.append(snapshot(v["as_of"], u, v["spot"], price, v["net_gex"],
                                  v["call_wall"], v["put_wall"], v["flip"], "flashalpha"))
        except GexError as e:
            errors.append(str(e))
        except (KeyError, ValueError, TypeError, AttributeError) as e:
            errors.append(f"{u}: unexpected vendor answer ({type(e).__name__}: {e})")
    return snaps, errors


def main(argv=None, now=None, call=http_json, home=None):
    now, home = now or dt.datetime.now(UTC), home or Path.home()
    data = home / "topstep-trading"
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--symbols", default="NDX,SPX")
    p.add_argument("--mnq", type=float, help="MNQ price at the moment of the NDX price (before the open: yesterday 16:00 ET)")
    p.add_argument("--mes", type=float, help="same for MES / SPX")
    p.add_argument("--topstep-history", action="store_true",
                   help="read missing futures prices with your TopstepX login (not while the engine is trading)")
    p.add_argument("--enter", nargs=7, action="append",
                   metavar=("UNDERLYING", "SPOT", "FUTURE", "NETGEX", "CALLWALL", "PUTWALL", "FLIP"))
    p.add_argument("--as-of", help="time of the --enter numbers, ISO-8601 with zone (default: now)")
    p.add_argument("--csv", type=Path, help="CSV with the columns " + ",".join(COLUMNS))
    p.add_argument("--out", type=Path, default=data / "gex_levels.json")
    p.add_argument("--history", type=Path, default=data / "gex_history.csv")
    a = p.parse_args(argv)
    errors = []
    try:
        if a.enter:
            t = parse_time(a.as_of) if a.as_of else now
            snaps = [snapshot(t, *row, "manual") for row in a.enter]
        elif a.csv:
            with a.csv.open(newline="") as f:
                snaps = [snapshot(parse_time(r["asOf"]), *(r[c] for c in COLUMNS[1:]), "csv") for r in csv.DictReader(f)]
        else:
            symbols = [s.strip().upper() for s in a.symbols.split(",") if s.strip()]
            unknown = [s for s in symbols if s not in FUTURE_OF]
            if unknown:
                raise GexError(f"--symbols knows NDX and SPX, not {unknown}")
            key = os.environ.get("FLASHALPHA_API_KEY") or read_props(data / "gex.properties").get("flashalphaApiKey")
            if not key:
                raise GexError("no FlashAlpha key (see --help), or use --enter / --csv")
            typed = {k: v for k, v in (("MNQ", a.mnq), ("MES", a.mes)) if v is not None}
            missing = [FUTURE_OF[u] for u in symbols if FUTURE_OF[u] not in typed]
            if missing and not a.topstep_history:   # checked before the vendor call: it has a daily limit
                raise GexError("type the futures price at the moment of the index price: "
                               + " ".join(f"--{m.lower()} PRICE" for m in missing) + " (or --topstep-history, see --help)")
            snaps, errors = fetch_all(symbols, key, typed,
                                      lambda: Topstep(read_props(home / ".topstep" / "credentials.properties"), call), call)
        if any(parse_time(s["asOf"]) > now + dt.timedelta(minutes=5) for s in snaps):
            raise GexError("asOf is in the future; check the time and its zone")
        if not snaps and not errors:
            raise GexError("no rows")
    except (GexError, OSError, KeyError, ValueError, TypeError) as e:
        errors, snaps = [f"{type(e).__name__}: {e}" if not isinstance(e, GexError) else str(e)], []
    for e in errors:
        print("ERROR", e, file=sys.stderr)
    if not snaps:
        print("Nothing written. The engine ignores gamma when its file is missing or too old.", file=sys.stderr)
        return 1
    write_json(a.out, snaps, now)
    append_history(a.history, snaps)
    for s in snaps:
        lv = s["futuresLevels"]
        print(f"{s['future']}: {'positive' if s['netGex'] > 0 else 'negative' if s['netGex'] < 0 else 'neutral'} gamma, "
              f"call wall {lv['callWall']}, put wall {lv['putWall']}, flip {lv['flip']} (futures points, as of {s['asOf']})")
    print(f"Wrote {a.out}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
