#!/usr/bin/env python3
"""V7 package 08: train the setup model (meta-labelling) from the backtest's setups.csv.

The core strategy proposes setups. This model estimates P(T1 is reached before the stop) from numbers
known at decision time; the engine may then skip a weak setup or halve it. It never creates a trade.
Offline only: writes a JSON model and a report into --out, never into the live folder.

    python3 tools/train_model.py data/backtest_v7/setups.csv

Exit code: 0 = trained (read the report: approved or not), 2 = refused (not enough data), 1 = bad input.
Method, gates and how to read the report: docs/v7/MODEL.md. Needs Python 3.9+, numpy, scikit-learn.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import sys
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
from sklearn.ensemble import GradientBoostingClassifier
from sklearn.linear_model import LogisticRegression

FORMAT, VERSION = "v7-setup-model", 1

# The only inputs a model may use. Each is in the LIVE SetupSnapshot or comes from an advisor. Columns that
# exist only in the backtest's fallback snapshot are left out: live they would always be missing.
FEATURES = (
    "core.raidScore", "core.tier", "core.rrT1", "core.stopTicks", "core.rangeTicks", "core.atr",
    "core.primeKillzone", "core.smt", "core.session", "core.hourEt", "core.minutesSinceSweep",
    "news.minutesToNext", "news.minutesSinceLast", "news.agreement",
    "trend.withTrade", "trend.distancePct",
    "orderflow.divergence", "orderflow.absorption", "orderflow.volume",
    "gex.netSign", "gex.distToFlipPct", "gex.callWallTicks", "gex.putWallTicks", "gex.entryAtWall",
    # derived the same way here (derived()) and in ModelAdvisor.java
    "setup.isLong", "setup.rrFinal", "setup.deltaWithTrade",
)
LABEL = "y_t1_before_stop"
R_COLUMNS = ("y_r_live", "y_r_t1")
CUT_SHORT = ("ROLL", "END_OF_DATA")     # outcome was cut off, not decided by the market

# Below this nothing is written. 150 of the rarer class is about 5-10 events per input the penalty leaves
# in play; 500 setups leave about 300 out of sample, where avg R (sd ~1.2) is known to about +-0.14.
MIN_SETUPS, MIN_MINORITY, MIN_DAYS = 500, 150, 100

FIRST_TRAIN = 0.4           # share of the data before the first test block
OUTER_FOLDS, INNER_FOLDS = 5, 3
EMBARGO = 86400             # seconds between the last training label and the first test decision
MIN_PRESENT = 0.7           # a feature known for fewer training setups is dropped
MAX_MISSING = 0.3           # a setup with more of its inputs missing is passed through, here and live
HALF = 0.5
QUANTILES = (0.0, 0.1, 0.2, 0.3, 0.4, 0.5)
LEAK_AUC = 0.95             # one honest input never separates winners this well
RESAMPLES = 10_000
SETTINGS = {
    "logistic": ({"C": 0.003}, {"C": 0.01}, {"C": 0.1}, {"C": 1.0}),
    "trees": ({"max_depth": 1, "n_estimators": 60}, {"max_depth": 2, "n_estimators": 40},
              {"max_depth": 2, "n_estimators": 100}),
}
POLICIES = [(s, h) for s in QUANTILES for h in QUANTILES if h >= s]


class LeakageError(ValueError):
    """An input that was not known when the trade was decided."""


class BadData(ValueError):
    """The file is not a usable setups.csv."""


class NotEnoughData(ValueError):
    """Too few setups to train anything worth using."""


# ---------------------------------------------------------------- data

def check_features(names):
    for n in names:
        if n.startswith(("y_", "adv", "model.")) or n not in FEATURES:
            raise LeakageError(f"'{n}' is not an allowed model input (label, outcome or unknown column)")
    if not names or len(set(names)) != len(names):
        raise ValueError("feature list is empty or has duplicates")
    return list(names)


def number(cell):
    try:
        v = float(cell)
    except (TypeError, ValueError):
        return math.nan
    return v if math.isfinite(v) else math.nan


def derived(side, entry, stop, final_target, delta_ratio):
    """Mirror of ModelAdvisor.derived()."""
    sign = 1.0 if side == "BUY" else -1.0
    risk = abs(entry - stop)
    return {"setup.isLong": 1.0 if side == "BUY" else 0.0,
            "setup.rrFinal": abs(final_target - entry) / risk if risk > 0 else math.nan,
            "setup.deltaWithTrade": sign * delta_ratio}


def seconds(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()


def iso(ts):
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class Data:
    """Filled, fully decided setups, oldest first."""

    def __init__(self, x, y, r, t, end, qty, symbols, names):
        o = np.argsort(t, kind="stable")
        self.x, self.y, self.r, self.t, self.end, self.qty = x[o], y[o], r[o], t[o], end[o], qty[o]
        self.symbols, self.names = sorted(set(symbols)), list(names)
        self.day = ((self.t + 7200) // 86400).astype(int)   # 22:00 UTC always falls in the 17-18 ET halt

    def __len__(self):
        return len(self.y)


def load(paths, names=FEATURES, r_column="y_r_live"):
    names = check_features(list(names))
    if r_column not in R_COLUMNS:
        raise ValueError(f"r column must be one of {R_COLUMNS}")
    x, y, r, t, end, qty, symbols, seen, digest = [], [], [], [], [], [], [], set(), hashlib.sha256()
    counts = {"rows": 0, "not filled": 0, "cut short": 0}
    needed = {"decision_utc", "symbol", "side", "entry", "stop", "final_target", "quantity",
              LABEL, "y_t1_exit", r_column, "y_label_end_utc"}
    for path in paths:
        raw = Path(path).read_bytes()
        digest.update(raw)
        reader = csv.DictReader(raw.decode("utf-8").splitlines())
        missing = needed - set(reader.fieldnames or ())
        if missing:
            raise BadData(f"{path}: columns missing: {', '.join(sorted(missing))}")
        for line, row in enumerate(reader, 2):
            counts["rows"] += 1
            try:
                at, until = seconds(row["decision_utc"]), seconds(row["y_label_end_utc"])
            except (ValueError, AttributeError) as e:
                raise BadData(f"{path}:{line}: unreadable time: {e}") from e
            key = (row["symbol"], row["decision_utc"], row["side"])
            if key in seen:
                raise BadData(f"{path}:{line}: setup {key} appears twice; do not pass overlapping files")
            seen.add(key)
            if row["side"] not in ("BUY", "SELL") or until < at:
                raise BadData(f"{path}:{line}: bad side, or the label ends before the decision")
            if row["y_t1_exit"] in CUT_SHORT:
                counts["cut short"] += 1
                continue
            if row[LABEL] == "":
                counts["not filled"] += 1
                continue
            net = number(row[r_column])
            if row[LABEL] not in ("0", "1") or math.isnan(net):
                raise BadData(f"{path}:{line}: bad label or result")
            values = dict(row, **derived(row["side"], number(row["entry"]), number(row["stop"]),
                                         number(row["final_target"]), number(row.get("orderflow.deltaRatio"))))
            x.append([number(values.get(n)) for n in names])
            y.append(int(row[LABEL]))
            r.append(net)
            t.append(at)
            end.append(until)
            qty.append(max(1.0, number(row["quantity"])) if row["quantity"] else 1.0)
            symbols.append(row["symbol"])
    data = Data(np.array(x, float).reshape(len(y), len(names)), np.array(y, int), np.array(r, float),
                np.array(t, float), np.array(end, float), np.array(qty, float), symbols, names)
    data.counts, data.sha256, data.r_column = counts, digest.hexdigest(), r_column
    return data


def require_enough(d):
    minority = int(min(d.y.sum(), len(d) - d.y.sum())) if len(d) else 0
    days = len(np.unique(d.day))
    if len(d) < MIN_SETUPS or minority < MIN_MINORITY or days < MIN_DAYS:
        raise NotEnoughData(f"{len(d)} labelled setups, {minority} in the rarer class, {days} trading days; "
                            f"needed: {MIN_SETUPS}, {MIN_MINORITY}, {MIN_DAYS}")


def require_no_leak(d):
    """Backstop to the allow-list: catches an allowed column that somebody filled with the answer."""
    for j, name in enumerate(d.names):
        ok = ~np.isnan(d.x[:, j])
        a = auc(d.y[ok], d.x[ok, j])
        if ok.sum() >= 50 and max(a, 1 - a) > LEAK_AUC:
            raise LeakageError(f"{name} alone separates winners from losers (AUC {a:.3f}); it must contain the outcome")


# ---------------------------------------------------------------- scoring: the reference for ModelAdvisor.java

def score(m, x):
    """P(win) for rows of x in m['features'] order; NaN = too much missing, pass the setup through."""
    x = np.asarray(x, float)
    gone = ~np.isfinite(x)
    x = np.where(gone, np.array(m["impute"]), x)
    if m["type"] == "logistic":
        z = np.full(len(x), m["intercept"])
        for j, c in enumerate(m["coef"]):
            z = z + c * ((x[:, j] - m["mean"][j]) / m["scale"][j])
    else:
        z = np.full(len(x), m["intercept"])
        single = x.astype(np.float32).astype(float)     # scikit-learn compares single-precision inputs
        rows = np.arange(len(x))
        for tree in m["trees"]:
            feature, threshold = np.array(tree["feature"]), np.array(tree["threshold"])
            left, right, node = np.array(tree["left"]), np.array(tree["right"]), np.zeros(len(x), int)
            while (feature[node] >= 0).any():
                f = feature[node]
                child = np.where(single[rows, np.maximum(f, 0)] <= threshold[node], left[node], right[node])
                node = np.where(f >= 0, child, node)
            z = z + np.array(tree["value"])[node]
    p = 1.0 / (1.0 + np.exp(-(m["calibration"]["a"] * z + m["calibration"]["b"])))
    return np.where(gone.mean(axis=1) > m["maxMissingShare"], np.nan, p)


def multiplier(m, p):
    with np.errstate(invalid="ignore"):
        return np.where(p < m["skipBelow"], 0.0, np.where(p < m["sizing"]["halfBelow"], m["sizing"]["multiplier"], 1.0))


def tradable(mult, qty):
    """What the multiplier does to whole contracts, as AdvisorChain.Result.quantity: half of 1 is still 1."""
    return np.where(mult == 0, 0.0, np.maximum(1.0, np.floor(qty * mult + 1e-9)) / qty)


# ---------------------------------------------------------------- training

def splits(d, folds):
    """Walk-forward: train on the past only. Purge + embargo: every training label ended EMBARGO before the test."""
    cuts = [int(round(len(d) * (FIRST_TRAIN + (1 - FIRST_TRAIN) * k / folds))) for k in range(folds + 1)]
    cuts = [int(np.searchsorted(d.day, d.day[c])) if c < len(d) else len(d) for c in cuts]   # whole days
    for a, b in zip(cuts, cuts[1:]):
        train = np.flatnonzero(d.end[:a] + EMBARGO <= d.t[a]) if a < b else np.array([], int)
        if len(train):
            yield train, np.arange(a, b)


def fit_raw(d, rows, family, setting, seed):
    """One uncalibrated model as its JSON form. Imputation, scaling and the feature list come from `rows` only."""
    x, y = d.x[rows], d.y[rows]
    if min(y.sum(), len(y) - y.sum()) < 10:
        raise NotEnoughData(f"a training block has only {int(y.sum())} wins in {len(y)} setups")
    present = np.isfinite(x).mean(axis=0)
    keep = [j for j in range(x.shape[1]) if present[j] >= MIN_PRESENT and np.nanstd(x[:, j]) > 1e-12]
    if not keep:
        raise NotEnoughData("no input is known for enough setups")
    x = x[:, keep]
    impute = np.nanmedian(x, axis=0)
    x = np.where(np.isfinite(x), x, impute)
    m = {"type": family, "features": [d.names[j] for j in keep], "impute": impute.tolist(),
         "maxMissingShare": MAX_MISSING, "calibration": {"a": 1.0, "b": 0.0},
         "skipBelow": 0.0, "sizing": {"halfBelow": 0.0, "multiplier": HALF}}
    if family == "logistic":
        mean, scale = x.mean(axis=0), x.std(axis=0)
        scale[scale == 0] = 1.0
        est = LogisticRegression(C=setting["C"], max_iter=2000, tol=1e-8).fit((x - mean) / scale, y)
        m.update(mean=mean.tolist(), scale=scale.tolist(), coef=est.coef_[0].tolist(), intercept=float(est.intercept_[0]))
    else:
        rate = 0.05
        est = GradientBoostingClassifier(learning_rate=rate, subsample=0.7, random_state=seed,
                                         min_samples_leaf=max(10, len(y) // 25), **setting).fit(x, y)
        trees = []
        for (e,) in est.estimators_:
            t = e.tree_
            leaf = t.children_left < 0
            trees.append({"feature": np.where(leaf, -1, t.feature).tolist(),
                          "threshold": np.where(leaf, 0.0, t.threshold).tolist(),
                          "left": t.children_left.tolist(), "right": t.children_right.tolist(),
                          "value": (rate * t.value[:, 0, 0]).tolist()})
        m.update(intercept=float(math.log(y.mean() / (1 - y.mean()))), trees=trees)
    return m, est


def columns(d, m):
    return d.x[:, [d.names.index(n) for n in m["features"]]]


def fit(d, rows, family, seed):
    """Setting, calibration and thresholds from walk-forward predictions INSIDE `rows`, then a refit on all of them."""
    sub = subset(d, rows)
    held = []
    for setting in SETTINGS[family]:
        idx, p = [], []
        for train, test in splits(sub, INNER_FOLDS):
            m, _ = fit_raw(sub, train, family, setting, seed)
            idx.append(test)
            p.append(score(m, columns(sub, m)[test]))
        if not idx:
            raise NotEnoughData("no inner validation block")
        idx, p = np.concatenate(idx), np.concatenate(p)
        ok = np.isfinite(p)
        if not 0 < sub.y[idx[ok]].sum() < ok.sum():
            raise NotEnoughData("an inner validation block has only one outcome")
        held.append((logloss(sub.y[idx[ok]], p[ok]), idx[ok], p[ok]))
    best = min(range(len(held)), key=lambda i: held[i][0])
    _, idx, p = held[best]
    z = np.log(p / (1 - p))
    platt = LogisticRegression(C=1e3).fit(z[:, None], sub.y[idx])
    m, _ = fit_raw(sub, np.arange(len(sub)), family, SETTINGS[family][best], seed)
    a, b = float(platt.coef_[0, 0]), float(platt.intercept_[0])
    if a <= 0:      # no better than a coin on held-out setups: say the base rate and leave every trade alone
        base = sub.y.mean()
        m["calibration"] = {"a": 0.0, "b": float(math.log(base / (1 - base)))}
        return m
    m["calibration"] = {"a": a, "b": b}
    q = 1.0 / (1.0 + np.exp(-(a * z + b)))
    best_r = -math.inf
    for s, h in POLICIES:
        skip, half = (float(np.quantile(q, v)) if v else 0.0 for v in (s, h))
        trial = {"skipBelow": skip, "sizing": {"halfBelow": half, "multiplier": HALF}}
        gain = float(np.mean(tradable(multiplier(trial, q), sub.qty[idx]) * sub.r[idx]))
        if gain > best_r + 1e-12:
            best_r = gain
            m.update(trial)
    return m


def subset(d, rows):
    return Data(d.x[rows], d.y[rows], d.r[rows], d.t[rows], d.end[rows], d.qty[rows], d.symbols, d.names)


# ---------------------------------------------------------------- evaluation

def logloss(y, p):
    p = np.clip(p, 1e-12, 1 - 1e-12)
    return float(-np.mean(np.where(y == 1, np.log(p), np.log(1 - p))))


def auc(y, s):
    """Rank formula with ties counted half; 0.5 when only one class is there."""
    pos = int(np.sum(y == 1))
    if pos == 0 or pos == len(y):
        return 0.5
    _, inv, cnt = np.unique(s, return_inverse=True, return_counts=True)
    rank = (np.cumsum(cnt) - (cnt - 1) / 2.0)[inv]
    return float((rank[y == 1].sum() - pos * (pos + 1) / 2) / (pos * (len(y) - pos)))


def block_skill(n, rr, mm, mr):
    """One test block's total R with the model, minus the same average size spread evenly over its setups.

    Per block, never pooled: each block has its own model, so the average size differs between blocks. Pooled, a
    block that happens to skip more in a bad stretch would count as skill at picking setups.
    """
    return mr - mm * rr / n


def selection_skill(block, r, mult):
    """Point estimate, in R per setup, of what bootstrap() puts an interval around."""
    parts = [block == b for b in np.unique(block)]
    return float(sum(block_skill(i.sum(), r[i].sum(), mult[i].sum(), (mult * r)[i].sum()) for i in parts) / len(r))


def bootstrap(day, block, r, mult, alpha, seed):
    """Resamples whole trading days inside each test block. Returns CIs of (with - without) and of the skill."""
    rng = np.random.default_rng(seed)
    total = max(RESAMPLES, int(math.ceil(20 / alpha)))
    gain, skill = np.zeros(total), np.zeros(total)
    for b in np.unique(block):
        i = block == b
        _, g = np.unique(day[i], return_inverse=True)
        sums = np.stack([np.bincount(g, w) for w in (np.ones(i.sum()), r[i], mult[i], mult[i] * r[i])], axis=1)
        for start in range(0, total, 1000):
            part = slice(start, min(start + 1000, total))
            s = sums[rng.integers(0, len(sums), (part.stop - start, len(sums)))].sum(axis=1)
            n, rr, mm, mr = s.T
            gain[part] += mr - rr
            skill[part] += block_skill(n, rr, mm, mr)
    levels = [alpha / 2, 1 - alpha / 2]
    return [np.quantile(v / len(r), levels).tolist() for v in (gain, skill)]


def evaluate(d, family, alpha, seed):
    """The whole recipe replayed through time: every number below is from setups the model had not seen."""
    n = len(d)
    p, base, used = np.full(n, np.nan), np.full(n, np.nan), np.zeros(n, bool)
    mult, loss_up, block = np.ones(n), {}, np.zeros(n, int)
    rng = np.random.default_rng(seed)
    for train, test in splits(d, OUTER_FOLDS):
        m = fit(d, train, family, seed)
        x = columns(d, m)[test]
        p[test], base[test], used[test], block[test] = score(m, x), d.y[train].mean(), True, test[0]
        mult[test] = multiplier(m, p[test])
        ok = np.isfinite(p[test])
        if ok.any():
            before = logloss(d.y[test][ok], p[test][ok])
            for j, name in enumerate(m["features"]):
                z = x.copy()
                z[:, j] = rng.permutation(z[:, j])
                q = score(m, z)
                both = ok & np.isfinite(q)
                change = logloss(d.y[test][both], q[both]) - before if both.any() else 0.0
                loss_up[name] = loss_up.get(name, 0.0) + change * len(test)
    if not used.any():
        raise NotEnoughData("no out-of-sample block")
    mult = tradable(mult, d.qty)
    scored = used & np.isfinite(p)
    if not scored.any():
        raise NotEnoughData("too many inputs missing: no out-of-sample setup could be scored")
    gain, skill = bootstrap(d.day[used], block[used], d.r[used], mult[used], alpha, seed)
    r, k = d.r[used], mult[used]
    e = {"setups": int(used.sum()), "scored": int(scored.sum()),
         "auc": auc(d.y[scored], p[scored]),
         "logLoss": logloss(d.y[scored], p[scored]), "logLossBaseRate": logloss(d.y[scored], base[scored]),
         "avgRWithout": float(r.mean()), "avgRWith": float((k * r).mean()),
         "skipped": int((k == 0).sum()), "reduced": int(((k > 0) & (k < 1)).sum()), "avgSize": float(k.mean()),
         "improvement": float(((k - 1) * r).mean()), "improvementCI": gain,
         "selectionSkill": selection_skill(block[used], r, k), "selectionSkillCI": skill}
    e["importance"] = dict(sorted(((f, v / used.sum()) for f, v in loss_up.items()), key=lambda kv: -kv[1]))
    e["calibration"] = []
    for part in np.array_split(np.flatnonzero(scored)[np.argsort(p[scored], kind="stable")], 5):
        if len(part):
            e["calibration"].append({"setups": len(part), "predicted": float(p[part].mean()),
                                     "actual": float(d.y[part].mean()), "avgR": float(d.r[part].mean())})
    years = np.array([datetime.fromtimestamp(v, timezone.utc).year for v in d.t])
    e["years"] = []
    for year in np.unique(years[used]):
        i, s = used & (years == year), scored & (years == year)
        e["years"].append({"year": int(year), "setups": int(i.sum()), "auc": auc(d.y[s], p[s]) if s.any() else None,
                           "avgRWithout": float(d.r[i].mean()), "avgRWith": float((mult[i] * d.r[i]).mean())})
    return e


def choose(results):
    """Trees replace the simpler model only when better on BOTH out-of-sample log loss and avg R."""
    names = list(results)
    best = names[0]
    for n in names[1:]:
        if results[n]["logLoss"] < results[best]["logLoss"] and results[n]["avgRWith"] > results[best]["avgRWith"]:
            best = n
    return best


def gates(e):
    return {"log loss beats the base rate": e["logLoss"] < e["logLossBaseRate"],
            "improvement in R after costs: whole CI above 0": e["improvementCI"][0] > 0,
            "better than trading smaller at random in the same period: whole CI above 0": e["selectionSkillCI"][0] > 0,
            # a filter cannot rescue a losing strategy; this is also where noise was approved most often
            "average R with the model is above 0": e["avgRWith"] > 0}


def train(d, seed=7, prior_trials=0, families=("logistic", "trees")):
    """Returns the finished model document. Raises instead of returning anything untrustworthy."""
    if prior_trials < 0:
        raise ValueError("prior trials cannot be negative")
    check_features(d.names)
    require_enough(d)
    require_no_leak(d)
    looks = len(families) + prior_trials
    alpha = 0.05 / looks
    results = {f: evaluate(d, f, alpha, seed) for f in families}
    family = choose(results)
    m = fit(d, np.arange(len(d)), family, seed)
    passed = gates(results[family])
    doc = {"format": FORMAT, "version": VERSION, "approved": all(passed.values()), "symbols": d.symbols}
    doc.update(m)
    doc["training"] = {"from": iso(d.t[0]), "to": iso(d.t[-1]), "labelsEnd": iso(d.end.max()), "setups": len(d),
                       "wins": int(d.y.sum()), "tradingDays": len(np.unique(d.day)), "dataSha256": d.sha256,
                       "resultColumn": d.r_column, "seed": seed}
    doc["trials"] = {"familiesCompared": len(families), "priorTrials": prior_trials, "confidence": 1 - alpha,
                     "settingsTriedInsideTraining": sum(len(SETTINGS[f]) for f in families),
                     "thresholdPairsTriedInsideTraining": len(POLICIES)}
    doc["gates"], doc["metrics"] = passed, results
    return doc


# ---------------------------------------------------------------- output

def report(doc, d):
    t, e, tr = doc["training"], doc["metrics"][doc["type"]], doc["trials"]
    ci = lambda v: f"{v[0]:+.3f} to {v[1]:+.3f}"
    out = ["# Setup model report", "",
           "**APPROVED: the engine may use it once `advisor.model.mode=ACTIVE`.**" if doc["approved"] else
           "**NOT APPROVED: the engine only logs its number, whatever the mode.**", "",
           f"Trained on {t['setups']} filled setups ({t['wins']} reached T1), {t['tradingDays']} trading days, "
           f"{t['from'][:10]} to {t['to'][:10]}, {', '.join(doc['symbols'])}. "
           f"Rows left out: {d.counts['not filled']} never filled, {d.counts['cut short']} cut short.",
           f"Results are net R (`{t['resultColumn']}`), out of sample only.", "", "## Gates", ""]
    out += [f"- {'PASS' if ok else 'FAIL'}: {name}" for name, ok in doc["gates"].items()]
    out += ["", "## Candidates on the same out-of-sample setups", "",
            f"Intervals are {tr['confidence']:.2%} (95% shared over {tr['familiesCompared'] + tr['priorTrials']} looks at this data). "
            f"Chosen: **{doc['type']}**.", "",
            "| model | setups | AUC | log loss | base rate | avg R without | avg R with | improvement CI | vs just smaller, CI | skipped | halved |",
            "|---|--:|--:|--:|--:|--:|--:|---|---|--:|--:|"]
    for f, v in doc["metrics"].items():
        out.append(f"| {f} | {v['setups']} | {v['auc']:.3f} | {v['logLoss']:.4f} | {v['logLossBaseRate']:.4f} | "
                   f"{v['avgRWithout']:+.3f} | {v['avgRWith']:+.3f} | {ci(v['improvementCI'])} | {ci(v['selectionSkillCI'])} | "
                   f"{v['skipped']} | {v['reduced']} |")
    out += ["", f"Tried inside training folds only: {tr['settingsTriedInsideTraining']} settings, "
            f"{tr['thresholdPairsTriedInsideTraining']} threshold pairs.",
            "", "## Calibration (fifths, lowest prediction first)", "",
            "| setups | predicted | actual | avg R |", "|--:|--:|--:|--:|"]
    out += [f"| {c['setups']} | {c['predicted']:.1%} | {c['actual']:.1%} | {c['avgR']:+.3f} |" for c in e["calibration"]]
    out += ["", "## By year", "", "| year | setups | AUC | avg R without | avg R with |", "|---|--:|--:|--:|--:|"]
    out += [f"| {y['year']} | {y['setups']} | {'n/a' if y['auc'] is None else format(y['auc'], '.3f')} | "
            f"{y['avgRWithout']:+.3f} | {y['avgRWith']:+.3f} |" for y in e["years"]]
    out += ["", "## What it leans on", "", "Rise in out-of-sample log loss when the column is shuffled; about 0 = no use.", "",
            "| input | rise |", "|---|--:|"]
    out += [f"| `{f}` | {v:+.5f} |" for f, v in e["importance"].items()]
    unused = [n for n in d.names if n not in doc["features"]]
    out += ["", f"Final model: skip below {doc['skipBelow']:.3f}, half size below {doc['sizing']['halfBelow']:.3f}.",
            f"Not used (known for under {MIN_PRESENT:.0%} of setups, or constant): {', '.join(unused) or 'none'}.",
            f"Data sha256 `{t['dataSha256']}`, seed {t['seed']}.", ""]
    return "\n".join(out)


def main(argv=None):
    ap = argparse.ArgumentParser(description="Train the V7 setup model from setups.csv (offline).")
    ap.add_argument("setups", nargs="+", help="setups.csv; several files must not overlap")
    ap.add_argument("--out", default="data/model", help="output folder (default data/model, ignored by git)")
    ap.add_argument("--features", help="comma-separated subset of the allowed inputs")
    ap.add_argument("--r-column", choices=R_COLUMNS, default="y_r_live", help="result to improve")
    ap.add_argument("--prior-trials", type=int, default=0, help="models already tried on this data; widens the interval")
    ap.add_argument("--seed", type=int, default=7)
    a = ap.parse_args(argv)
    try:
        d = load(a.setups, a.features.split(",") if a.features else FEATURES, a.r_column)
        doc = train(d, a.seed, a.prior_trials)
    except NotEnoughData as e:
        print(f"REFUSED, nothing written: {e}", file=sys.stderr)
        return 2
    except (OSError, ValueError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / "setup_model.json").write_text(json.dumps(doc, indent=1, allow_nan=False) + "\n", encoding="utf-8")
    (out / "model_report.md").write_text(report(doc, d), encoding="utf-8")
    print(f"{'APPROVED' if doc['approved'] else 'NOT APPROVED'}. Read {out / 'model_report.md'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
