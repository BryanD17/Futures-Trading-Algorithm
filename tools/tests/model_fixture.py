"""SYNTHETIC setups for the setup-model tests, and the Java/Python parity files built from them.

Random numbers with a planted (or no) signal. They say nothing about the market.
Regenerate the parity files after a format change:  python3 tools/tests/model_fixture.py
"""
import csv
import json
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import train_model as tm  # noqa: E402

PARITY = ROOT / "trading-engine/src/test/resources/model"
CORE = ["core.raidScore", "core.stopTicks", "core.rrT1", "trend.withTrade", "orderflow.deltaRatio"]


def rows(seed, n=900, signal=0.0, shift=0.0):
    """setups.csv rows; P(win) depends on raidScore and on delta in the trade's direction, times `signal`."""
    g = np.random.default_rng(seed)
    out = []
    for i in range(n):
        buy = bool(g.random() < 0.5)
        f = {"core.raidScore": g.normal(), "core.stopTicks": g.uniform(20, 80), "core.rrT1": g.uniform(1, 2),
             "trend.withTrade": float(g.choice([-1, 1])), "orderflow.deltaRatio": g.uniform(-1, 1)}
        z = signal * (f["core.raidScore"] + 1.5 * f["orderflow.deltaRatio"] * (1 if buy else -1))
        win = int(g.random() < 1 / (1 + np.exp(-z)))
        t = 1_600_000_020 + i * 100_800      # every 28 hours: two and a half to three years
        stop, final = (19_990.0, 20_025.0) if buy else (20_010.0, 19_975.0)
        row = {"decision_utc": tm.iso(t), "symbol": "MNQ", "side": "BUY" if buy else "SELL", "entry": 20_000.0,
               "stop": stop, "final_target": final, "quantity": 6,
               "adv1_skip": 0, "y_filled": 1, "y_t1_before_stop": win, "y_t1_exit": "TARGET" if win else "STOP",
               "y_r_t1": 1.0 if win else -1.05, "y_r_live": round((1.3 if win else -1.05) + g.normal() * .2 + shift, 4),
               "y_label_end_utc": tm.iso(t + 7200)}
        row.update({k: round(float(v), 6) for k, v in f.items()})
        out.append(row)
    return out


def write(path, data):
    with open(path, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, list(data[0]))
        w.writeheader()
        w.writerows(data)
    return path


def parity(folder, tmp):
    """One file per model type: the model plus setups with the probability Python gives them (null = pass)."""
    folder.mkdir(parents=True, exist_ok=True)
    d = tm.load([write(Path(tmp) / "setups.csv", rows(5, signal=1.0))])
    g = np.random.default_rng(9)
    for family in ("logistic", "trees"):
        m = tm.fit(d, np.arange(len(d)), family, 7)
        m = {"format": tm.FORMAT, "version": tm.VERSION, "approved": False, "symbols": ["MNQ"], **m,
             "training": {"labelsEnd": tm.iso(d.end.max()), "note": "SYNTHETIC random numbers, test only"}}
        cuts = [(m["features"][f], t) for tree in m.get("trees", []) for f, t in zip(tree["feature"], tree["threshold"]) if f >= 0]
        vectors = []
        for i in range(60):
            buy = bool(i % 2)
            f = {"core.raidScore": g.normal() * 3, "core.stopTicks": g.uniform(0, 200), "core.rrT1": g.uniform(0, 5),
                 "trend.withTrade": float(g.choice([-1, 0, 1])), "orderflow.deltaRatio": g.uniform(-1, 1)}
            if cuts and i >= 30:            # exactly on, and a hair off, a tree threshold
                name, t = cuts[i % len(cuts)]
                f["orderflow.deltaRatio" if name == "setup.deltaWithTrade" else name] = \
                    (t if name != "setup.deltaWithTrade" or buy else -t) + (i % 3 - 1) * 1e-10
            for k in g.permutation(CORE)[:i % 5 if i % 3 == 0 else 0]:
                del f[k]
            entry, stop, final = 20_000.25, 20_000.25 - (9.5 if buy else -9.5), 20_000.25 + (31.75 if buy else -31.75)
            x = dict(f, **tm.derived("BUY" if buy else "SELL", entry, stop, final, f.get("orderflow.deltaRatio", np.nan)))
            p = float(tm.score(m, [[x.get(n, np.nan) for n in m["features"]]])[0])
            vectors.append({"side": "BUY" if buy else "SELL", "entry": entry, "stop": stop, "finalTarget": final,
                            "features": {k: float(v) for k, v in f.items()}, "p": None if np.isnan(p) else p})
        (folder / f"{family}.json").write_text(json.dumps({"model": m, "vectors": vectors}) + "\n", encoding="utf-8")


if __name__ == "__main__":
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        parity(PARITY, tmp)
