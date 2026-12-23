"""tools/gex_fetch.py against fixtures in the vendors' documented formats. All numbers are synthetic; no network."""
import contextlib
import csv
import datetime as dt
import importlib.util
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("gex_fetch", ROOT / "tools" / "gex_fetch.py")
gf = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gf)

NOW = gf.parse_time("2026-12-22T14:00:05Z")        # Tuesday 09:00 ET
MONDAY_CLOSE = "2026-12-21T21:00:00Z"              # 16:00 ET


def summary(symbol, last, **exposure):
    exp = {"net_gex": 2.5e9, "gamma_flip": last * 0.98, "gamma_flip_status": "available",
           "call_wall": last * 1.01, "put_wall": last * 0.97, "regime": "positive_gamma"}
    exp.update(exposure)
    return {"symbol": symbol, "as_of": "2026-12-22T14:00:01.7318173Z", "market_open": False,
            "price": {"bid": None, "ask": None, "mid": None, "last": last, "last_update": "2026-12-22T14:00:01Z"},
            "exposure": exp}


class FakeNet:
    def __init__(self, answers):
        self.answers, self.calls = answers, []

    def __call__(self, url, headers=None, body=None):
        self.calls.append((url, headers, body))
        for part, answer in self.answers.items():
            if part in url:
                if isinstance(answer, Exception):
                    raise answer
                return answer(body) if callable(answer) else answer
        raise AssertionError("unexpected call " + url)


def topstep_answers():
    def contracts(body):
        return {"contracts": [{"id": f"CON.F.US.{body['searchText']}.Z26", "activeContract": False},
                              {"id": f"CON.F.US.{body['searchText']}.H27", "activeContract": True}]}

    def bars(body):
        px = 20200.0 if "MNQ" in body["contractId"] else 6060.0
        return {"success": True, "bars": [{"t": "2026-12-21T21:00:00Z", "c": 1.0},   # ends after the close
                                          {"t": "2026-12-21T20:59:00Z", "c": px}]}
    return {"/Auth/loginKey": {"token": "tok"}, "/Contract/search": contracts, "/History/retrieveBars": bars}


class GexFetchTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        (self.home / ".topstep").mkdir()
        (self.home / ".topstep" / "credentials.properties").write_text("apiUrl=https://t.invalid\nusername=u\n" + "apiKey" + "=k\n")
        env = mock.patch.dict(os.environ, {"FLASHALPHA_API_KEY": "fa"})
        env.start()
        self.addCleanup(env.stop)

    def run_main(self, *argv, net=None, now=NOW):
        self.out, self.err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(self.err):
            return gf.main(list(argv), now=now, call=net or FakeNet({}), home=self.home)

    def levels(self):
        doc = json.loads((self.home / "topstep-trading" / "gex_levels.json").read_text())
        return {s["underlying"]: s for s in doc["snapshots"]}

    def test_index_price_time(self):
        def at(s):
            return gf.iso(gf.index_price_time(gf.parse_time(s)))
        self.assertEqual(at("2026-12-22T14:00:00Z"), MONDAY_CLOSE)              # before the open
        self.assertEqual(at("2026-12-21T14:00:00Z"), "2026-12-18T21:00:00Z")    # Monday morning -> Friday
        self.assertEqual(at("2026-12-20T23:30:00Z"), "2026-12-18T21:00:00Z")    # Sunday evening
        self.assertEqual(at("2026-12-22T15:00:00Z"), "2026-12-22T15:00:00Z")    # in session
        self.assertEqual(at("2026-12-23T01:00:00Z"), "2026-12-22T21:00:00Z")    # evening
        self.assertEqual(at("2026-07-01T22:00:00Z"), "2026-07-01T20:00:00Z")    # daylight saving: 16:00 ET = 20:00Z
        self.assertEqual(at("2026-03-09T13:00:00Z"), "2026-03-06T21:00:00Z")    # Friday close before the clock change

    def test_fetch_maps_with_the_futures_price_of_the_index_close(self):
        net = FakeNet({"/stock/NDX/": summary("NDX", 20000.0), "/stock/SPX/": summary("SPX", 6000.0, net_gex=-1e9), **topstep_answers()})
        self.assertEqual(self.run_main("--topstep-history", net=net), 0)
        lv = self.levels()
        self.assertEqual(lv["NDX"]["future"], "MNQ")
        self.assertAlmostEqual(lv["NDX"]["ratio"], 1.01)
        self.assertAlmostEqual(lv["NDX"]["futuresLevels"]["callWall"], 20402.0)
        self.assertEqual((lv["SPX"]["future"], lv["SPX"]["futuresPrice"]), ("MES", 6060.0))
        self.assertLess(lv["SPX"]["netGex"], 0)
        self.assertEqual(lv["NDX"]["asOf"], "2026-12-22T14:00:01Z")
        bars = [b for u, _, b in net.calls if "retrieveBars" in u]
        self.assertEqual({b["endTime"] for b in bars}, {MONDAY_CLOSE})
        self.assertTrue(all("H27" in b["contractId"] for b in bars))
        self.assertEqual(len([1 for u, _, _ in net.calls if "loginKey" in u]), 1)
        # keys travel in headers / bodies, never in a URL or in the output
        self.assertFalse([u for u, _, _ in net.calls if "fa" in u.split("/v1/")[-1]])
        self.assertNotIn("tok", self.out.getvalue() + self.err.getvalue())

    def test_no_order_endpoint_is_known(self):
        self.assertNotIn("/Order", (ROOT / "tools" / "gex_fetch.py").read_text())

    def test_one_index_failing_keeps_the_other_and_says_so(self):
        net = FakeNet({"/stock/NDX/": summary("NDX", 20000.0), "/stock/SPX/": gf.GexError("SPX: HTTP 403 not in your plan")})
        self.assertEqual(self.run_main("--mnq", "20200", "--mes", "6060", net=net), 1)
        self.assertEqual(set(self.levels()), {"NDX"})
        self.assertIn("403", self.err.getvalue())

    def test_unusable_answers_write_nothing(self):
        for doc in (dict(summary("NDX", 20000.0), exposure=None), summary("NDX", 20000.0, net_gex=None), {"symbol": "NDX"}, [], {"exposure": 5}):
            net = FakeNet({"/stock/NDX/": doc})
            self.assertEqual(self.run_main("--symbols", "NDX", "--mnq", "20200", net=net), 1, doc)
        self.assertFalse((self.home / "topstep-trading" / "gex_levels.json").exists())

    def test_unverified_flip_is_dropped_and_delayed_snapshot_keeps_its_time(self):
        doc = summary("NDX", 20000.0, gamma_flip_status="no_crossing", put_wall=None)
        doc["snapshot_as_of"] = {"captured_at": "2026-12-21T20:30:00Z", "delayed": True}
        v = gf.from_flashalpha(doc)
        self.assertIsNone(v["flip"])
        self.assertIsNone(v["put_wall"])
        self.assertEqual(gf.iso(v["as_of"]), "2026-12-21T20:30:00Z")
        self.assertEqual(gf.iso(v["price_time"]), "2026-12-21T20:30:00Z")

    def test_bar_close_at(self):
        bars = [{"t": "2026-12-21T20:44:00Z", "c": 5}]
        close = gf.parse_time(MONDAY_CLOSE)
        self.assertEqual(gf.bar_close_at(bars, close), 5)                                   # ended exactly 15 min before
        self.assertIsNone(gf.bar_close_at(bars, close + dt.timedelta(seconds=1)))
        self.assertIsNone(gf.bar_close_at([{"t": MONDAY_CLOSE, "c": 5}], close))            # not finished yet
        self.assertIsNone(gf.bar_close_at([], close))

    def test_manual_entry_and_history(self):
        row = ("--enter", "ndx", "20000", "20200", "+1", "20100", "-", "19800")
        self.assertEqual(self.run_main(*row), 0)
        self.assertEqual(self.run_main(*row), 0)   # same moment again: one history row
        self.assertIsNone(self.levels()["NDX"]["putWall"])
        self.assertEqual(self.run_main(*row, now=NOW + dt.timedelta(days=1)), 0)
        with (self.home / "topstep-trading" / "gex_history.csv").open(newline="") as f:
            rows = list(csv.DictReader(f))
        self.assertEqual([r["asOf"] for r in rows], ["2026-12-22T14:00:05Z", "2026-12-23T14:00:05Z"])
        self.assertEqual(list(rows[0]), gf.COLUMNS)

    def test_manual_mistakes_are_refused(self):
        for row in (("QQQ", "600", "600", "1", "-", "-", "-"), ("NDX", "20000", "6060", "1", "-", "-", "-"),
                    ("NDX", "0", "20200", "1", "-", "-", "-"), ("NDX", "20000", "20200", "-", "-", "-", "-")):
            self.assertEqual(self.run_main("--enter", *row), 1, row)
        ok = ("--enter", "NDX", "20000", "20200", "1", "-", "-", "-")
        self.assertEqual(self.run_main(*ok, "--as-of", "2026-12-23T14:00:00Z"), 1)   # future
        self.assertEqual(self.run_main(*ok, "--as-of", "2026-12-22T14:00:00"), 1)    # no zone

    def test_csv_round_trip(self):
        self.run_main("--enter", "SPX", "6000", "6060", "-1", "6100", "5900", "-")
        src = self.home / "topstep-trading" / "gex_history.csv"
        self.assertEqual(self.run_main("--csv", str(src), "--out", str(self.home / "x.json")), 0)
        self.assertEqual(json.loads((self.home / "x.json").read_text())["snapshots"][0]["futuresLevels"]["callWall"], 6161.0)

    def test_topstep_login_only_on_request(self):
        net = FakeNet({"/stock/NDX/": summary("NDX", 20000.0), "/stock/SPX/": summary("SPX", 6000.0), **topstep_answers()})
        self.assertEqual(self.run_main(net=net), 1)
        self.assertEqual(self.run_main("--mnq", "20200", net=net), 1)   # MES still missing
        self.assertEqual(net.calls, [])                                  # no login, no vendor request spent
        self.assertIn("--mes PRICE", self.err.getvalue())
        self.assertEqual(self.run_main("--mnq", "20200", "--mes", "6060", net=net), 0)
        self.assertFalse([u for u, _, _ in net.calls if "loginKey" in u])

    def test_topstep_needs_https_and_a_price_time(self):
        with self.assertRaises(gf.GexError):
            gf.Topstep({"apiUrl": "http://t.invalid", "username": "u", "apiKey": "k"}, FakeNet({}))
        doc = summary("NDX", 20000.0)
        doc["price"]["last_update"] = None
        net = FakeNet({"/stock/NDX/": doc, **topstep_answers()})
        self.assertEqual(self.run_main("--symbols", "NDX", "--topstep-history", net=net), 1)
        self.assertIn("no price time", self.err.getvalue())
        self.assertEqual(len(net.calls), 1)

    def test_missing_key(self):
        with mock.patch.dict(os.environ):
            del os.environ["FLASHALPHA_API_KEY"]
            self.assertEqual(self.run_main(), 1)
        self.assertIn("no FlashAlpha key", self.err.getvalue())

    def test_redirects_are_not_followed(self):
        self.assertIsNone(gf._NoRedirect().redirect_request(None, None, 302, "", {}, "https://elsewhere.invalid"))


if __name__ == "__main__":
    unittest.main()
