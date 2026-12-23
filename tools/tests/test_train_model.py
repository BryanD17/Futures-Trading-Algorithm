"""Unit tests for tools/train_model.py on SYNTHETIC setups (see model_fixture.py)."""
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

try:
    import sklearn  # noqa: F401
except ImportError:
    if os.environ.get("CI"):
        raise
    raise unittest.SkipTest("scikit-learn not installed: pip install -r tools/requirements-model.txt")

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import model_fixture as fx  # noqa: E402
import train_model as tm  # noqa: E402


class TrainModelTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)

    def load(self, data, **kw):
        return tm.load([fx.write(self.dir / "setups.csv", data)], **kw)

    def run_main(self, *args):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as err:
            return tm.main([str(a) for a in args]), err.getvalue()

    def test_a_planted_signal_is_learned_and_the_run_is_repeatable(self):
        path = fx.write(self.dir / "setups.csv", fx.rows(1, signal=1.0))
        files = []
        for name in ("a", "b"):
            self.assertEqual(self.run_main(path, "--out", self.dir / name)[0], 0)
            files.append((self.dir / name / "setup_model.json").read_bytes())
        self.assertEqual(files[0], files[1])
        doc = json.loads(files[0])
        self.assertTrue(doc["approved"], doc["gates"])
        best = doc["metrics"][doc["type"]]
        self.assertGreater(best["auc"], 0.7)
        self.assertEqual(set(list(best["importance"])[:2]), {"core.raidScore", "setup.deltaWithTrade"})
        self.assertFalse([n for n in doc["features"] if n.startswith("y_")])
        self.assertIn("**APPROVED", (self.dir / "a" / "model_report.md").read_text(encoding="utf-8"))

    def test_noise_is_not_approved(self):
        approved = []
        for seed in range(30):      # half of them a losing strategy, where skipping anything "helps"
            d = self.load(fx.rows(1000 + seed, n=600, shift=-0.4 if seed % 2 else 0.0))
            approved.append(tm.train(d, families=("logistic",))["approved"])
        approved.append(tm.train(self.load(fx.rows(77, n=600)))["approved"])
        self.assertLessEqual(sum(approved), 1, "nominal rate is under 2.5%")

    def test_skipping_everything_in_a_losing_strategy_is_not_skill(self):
        n = 400
        r = np.random.default_rng(3).normal(-0.5, 1, n)
        gain, skill = tm.bootstrap(np.arange(n), np.zeros(n), r, np.zeros(n), 0.05, 1)
        self.assertGreater(gain[0], 0)
        self.assertLessEqual(skill[0], 1e-12)

    def test_skipping_more_in_a_bad_period_is_timing_not_skill(self):
        n, block = 400, np.repeat([0, 1], 200)
        r = np.random.default_rng(3).normal(0, 0.3, n) + np.where(block == 0, -1.0, 1.0)
        mult = np.where(block == 0, 0.0, 1.0)
        self.assertGreater((mult * r).mean() - mult.mean() * r.mean(), 0.4, "pooled, this looks like skill")
        _, skill = tm.bootstrap(np.arange(n), block, r, mult, 0.05, 1)
        self.assertLessEqual(skill[0], 1e-9)
        self.assertAlmostEqual(tm.selection_skill(block, r, mult), 0.0)

    def test_picking_setups_inside_each_period_is_skill(self):
        n, block = 400, np.repeat([0, 1], 200)
        r = np.random.default_rng(3).normal(0, 1, n) + np.where(block == 0, -1.0, 1.0)
        mult = np.where(r < np.where(block == 0, -1.0, 1.0), 0.0, 1.0)
        _, skill = tm.bootstrap(np.arange(n), block, r, mult, 0.05, 1)
        self.assertGreater(skill[0], 0)
        self.assertTrue(skill[0] < tm.selection_skill(block, r, mult) < skill[1])

    def test_a_model_that_only_loses_less_is_not_approved(self):
        e = {"logLoss": 0.6, "logLossBaseRate": 0.7, "improvementCI": [0.1, 0.3], "selectionSkillCI": [0.05, 0.2]}
        self.assertTrue(all(tm.gates(dict(e, avgRWith=0.01)).values()))
        for avg in (0.0, -0.05):
            passed = tm.gates(dict(e, avgRWith=avg))
            self.assertEqual([ok for ok in passed.values()], [True, True, True, False])
        self.assertEqual(len(tm.gates(dict(e, avgRWith=1.0))), 4)

    def test_outcomes_can_never_be_inputs(self):
        path = fx.write(self.dir / "setups.csv", fx.rows(1, n=20))
        for name in ("y_r_live", "y_t1_before_stop", "y_mfe_r", "adv1_skip", "model.pWin", "contract"):
            with self.assertRaises(tm.LeakageError):
                tm.load([path], names=["core.raidScore", name])
            self.assertEqual(self.run_main(path, "--features", name, "--out", self.dir / "x")[0], 1)
        self.assertFalse((self.dir / "x").exists())

    def test_an_allowed_column_holding_the_answer_is_refused(self):
        data = fx.rows(1, n=600)
        for row in data:
            row["core.rrT1"] = row["y_r_live"]
        with self.assertRaises(tm.LeakageError):
            tm.train(self.load(data))

    def test_training_labels_end_before_the_test_block(self):
        data = fx.rows(1, n=600)
        for i, row in enumerate(data):      # some labels run for days
            if i % 7 == 0:
                row["y_label_end_utc"] = tm.iso(tm.seconds(row["decision_utc"]) + 5 * 86400)
        d = self.load(data)
        blocks = list(tm.splits(d, tm.OUTER_FOLDS))
        self.assertEqual(len(blocks), tm.OUTER_FOLDS)
        purged = 0
        for train, test in blocks:
            self.assertLessEqual(d.end[train].max() + tm.EMBARGO, d.t[test].min())
            self.assertFalse(set(d.day[train]) & set(d.day[test]))
            purged += test[0] - len(train)
        self.assertGreater(purged, 0)
        self.assertEqual(blocks[-1][1][-1], len(d) - 1)

    def test_too_little_data_writes_nothing(self):
        few = fx.rows(1, n=tm.MIN_SETUPS - 1, signal=1.0)
        lopsided = fx.rows(1, n=700)
        for i, row in enumerate(lopsided):
            row["y_t1_before_stop"] = int(i % 7 == 0)
        for data in (few, lopsided):
            path = fx.write(self.dir / "setups.csv", data)
            code, err = self.run_main(path, "--out", self.dir / "x")
            self.assertEqual(code, 2)
            self.assertIn("REFUSED", err)
        self.assertFalse((self.dir / "x").exists())

    def test_rows_without_a_market_outcome_are_left_out(self):
        data = fx.rows(1, n=10)
        data[0].update({"y_t1_before_stop": "", "y_r_live": "", "y_filled": 0})
        data[1]["y_t1_exit"] = "ROLL"
        data[2]["y_t1_exit"] = "END_OF_DATA"
        d = self.load(data)
        self.assertEqual((len(d), d.counts["not filled"], d.counts["cut short"]), (7, 1, 2))

    def test_bad_files_are_errors(self):
        twice = fx.rows(1, n=5)
        for data in (twice + twice[:1], [{"decision_utc": "x"}]):
            path = fx.write(self.dir / "setups.csv", data)
            self.assertEqual(self.run_main(path)[0], 1)

    def test_exported_model_equals_scikit_learn(self):
        d = self.load(fx.rows(2, signal=1.0))
        rows = np.arange(len(d))
        for family, settings in tm.SETTINGS.items():
            m, est = tm.fit_raw(d, rows, family, settings[-1], 7)
            x = tm.columns(d, m)
            own = (x - np.array(m["mean"])) / np.array(m["scale"]) if family == "logistic" else x
            np.testing.assert_allclose(tm.score(m, x), est.predict_proba(own)[:, 1], atol=1e-9, rtol=0)

    def test_half_of_one_contract_is_still_one(self):
        np.testing.assert_allclose(tm.tradable(np.array([0.5, 0.5, 0.5, 0.0]), np.array([1.0, 3.0, 6.0, 6.0])),
                                   [1.0, 1 / 3, 0.5, 0.0])

    def test_parity_vectors_still_match_this_scorer(self):
        for family in ("logistic", "trees"):
            f = json.loads((fx.PARITY / f"{family}.json").read_text(encoding="utf-8"))
            m, seen = f["model"], {True: 0, False: 0}
            self.assertFalse(m["approved"])
            for v in f["vectors"]:
                x = dict(v["features"], **tm.derived(v["side"], v["entry"], v["stop"], v["finalTarget"],
                                                     v["features"].get("orderflow.deltaRatio", np.nan)))
                p = tm.score(m, [[x.get(n, np.nan) for n in m["features"]]])[0]
                seen[v["p"] is None] += 1
                np.testing.assert_allclose(p, np.nan if v["p"] is None else v["p"], atol=1e-9, rtol=0)
            self.assertTrue(all(seen.values()), "vectors must cover scored and passed setups")


if __name__ == "__main__":
    unittest.main()
