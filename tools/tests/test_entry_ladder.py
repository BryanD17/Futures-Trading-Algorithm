"""V7: the Pine entry ladder (pine/src/78_ladder.pine) against vectors exported from EntryLadder.java
(EntryLadderVectorsTest writes and re-checks the CSV). Pine cannot run here, so the real Pine TEXT of the
pure functions is translated token by token into Python and executed; nothing is re-implemented."""
import csv
import math
import os
import re
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.dirname(HERE)
REPO = os.path.dirname(TOOLS)
sys.path.insert(0, TOOLS)

import pine_lint  # noqa: E402

SRC = os.path.join(REPO, "pine", "src")
VECTORS = os.path.join(HERE, "fixtures", "entry_ladder_vectors.csv")
TYPE = r"(?:array<\w+>|float|int|bool|string)"


def slurp(*p):
    with open(os.path.join(*p), encoding="utf-8") as fh:
        return fh.read()


class Arr(list):
    get = list.__getitem__
    set = list.__setitem__
    push = list.append
    size = list.__len__

    def sum(self):
        return sum(self) if self else math.nan     # like Pine


class PineMath:
    """na propagates like Pine; comparisons with nan are False in both languages."""
    floor, abs = staticmethod(math.floor), staticmethod(abs)

    @staticmethod
    def min(*a):
        return math.nan if any(x != x for x in a) else min(a)

    @staticmethod
    def max(*a):
        return math.nan if any(x != x for x in a) else max(a)


def ternary(expr):
    """a ? b : c -> (b) if (a) else (c), innermost parentheses included (no nesting used in the source)."""
    while True:
        m = re.search(r"([^()?,]*(?:\([^()]*\))?[^()?,]*)\?([^?:]*):([^?:,()]*)", expr)
        if not m:
            return expr
        expr = expr[:m.start()] + " (({}) if ({}) else ({}))".format(*(m.group(k).strip() for k in (2, 1, 3))) + expr[m.end():]


def translate(src, names):
    """The named top-level functions of a Pine source, as executable Python."""
    lines, keep, out = pine_lint.strip_comments(src).split("\n"), False, []
    for ln in lines:
        head = re.match(r"^(\w+)\((.*)\) =>\s*$", ln)
        if ln and not ln.startswith(" "):
            if keep:
                flush(out)
            keep = bool(head) and head.group(1) in names
            if keep:
                params = ", ".join(p.split()[-1] for p in head.group(2).split(","))
                out.append("def {}({}):".format(head.group(1), params))
            continue
        if not keep or not ln.strip():
            continue
        ind, body = re.match(r"^( *)(.*)$", ln.rstrip()).groups()
        body = re.sub(r"array\.new<\w+>\(", "arr_new(", body)
        body = re.sub(r"^{} (\w+) = ".format(TYPE), r"\1 = ", body).replace(":=", "=")
        body = re.sub(r"\btrue\b", "True", re.sub(r"\bfalse\b", "False", body))
        m = re.match(r"^for (\w+) = (.+) to (.+)$", body)
        if m:
            body = "for {} in range({}, ({}) + 1):".format(*m.groups())
        elif re.match(r"^(if|else|while)\b", body):
            body = body.replace("else if", "elif") + ":"
        elif "?" in body:
            m = re.match(r"^(\w+ = )(.*)$", body)
            body = m.group(1) + ternary(m.group(2)) if m else ternary(body)
        out.append(ind + body)
    if keep:
        flush(out)
    return "\n".join(out)


def flush(out):
    """The last expression of a Pine function is its return value."""
    out[-1] = "    return " + out[-1].strip()


def load():
    ns = {"math": PineMath, "na": lambda x: x != x, "arr_new": lambda n, v=None: Arr([v] * n), "float": float, "int": int}
    code = translate(slurp(SRC, "78_ladder.pine"), {"ladderRound", "ladderLow", "ladderHigh", "ladderSplit", "ladderCheaper", "ladderPlan", "sumQty"})
    exec(compile(code, "78_ladder.pine", "exec"), ns)
    code = translate(slurp(SRC, "72_advisors.pine"), {"advisedQty"})
    exec(compile(code, "72_advisors.pine", "exec"), ns)
    return ns


class LadderPortTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pine = load()

    def test_every_java_vector(self):
        with open(VECTORS, newline="") as fh:
            rows = list(csv.DictReader(fh))
        self.assertGreater(len(rows), 600)
        sizes = set()
        for i, r in enumerate(rows):
            v = {k: float(r[k]) for k in ("line", "zoneLow", "zoneHigh", "oteLow", "oteHigh", "stop", "tick", "tickValue", "budget")}
            px, qty = self.pine["ladderPlan"](1 if r["side"] == "BUY" else -1, v["line"], v["zoneLow"], v["zoneHigh"],
                                              v["oteLow"], v["oteHigh"], v["stop"], int(r["quantity"]),
                                              Arr(int(x) for x in r["weights"].split()), v["tick"], v["tickValue"], v["budget"])
            want = [(float(a), int(b)) for a, b in (x.split("x") for x in r["rungs"].split())]
            self.assertEqual(list(zip(px, qty)), want, (i + 2, r))
            self.assertLessEqual(sum(q * abs(p - v["stop"]) / 0.25 * 0.5 for p, q in want), max(v["budget"], 0) + 1e-6 if want else 0)
            sizes.add(len(want))
        self.assertEqual(sizes, {0, 1, 2, 3})

    def test_split_table(self):
        for q, want in ((1, [1, 0, 0]), (2, [1, 1, 0]), (3, [1, 1, 1]), (4, [2, 1, 1]), (5, [2, 2, 1]), (6, [3, 2, 1])):
            self.assertEqual(self.pine["ladderSplit"](q, Arr([3, 2, 1])), want)

    def test_a_plan_that_fits_nothing_has_size_zero(self):
        px, qty = self.pine["ladderPlan"](1, 100.0, 99.0, 101.0, 98.0, 102.0, 50.0, 6, Arr([3, 2, 1]), 0.25, 0.5, 20.0)
        self.assertEqual((px, self.pine["sumQty"](qty)), ([], 0))
        self.assertFalse(qty.sum() < 1)     # the raw sum is na and slips through a size check
        self.assertEqual(self.pine["sumQty"](Arr([3, 2, 1])), 6)

    def test_advised_quantity_only_reduces(self):
        f = self.pine["advisedQty"]
        self.assertEqual([f(q, 0.5) for q in (0, 1, 2, 3, 5, 6)], [0, 1, 1, 1, 2, 3])
        for q in range(12):
            self.assertEqual(f(q, 1.0), q)
            self.assertLessEqual(f(q, 0.7), q)


class LadderContractTest(unittest.TestCase):
    def setUp(self):
        self.s80 = slurp(SRC, "80_strategy.pine")

    def test_market_orders_are_the_v6_orders(self):
        """MARKET_ON_CONFIRM unchanged: the four V6 order calls appear verbatim, under the market branch only."""
        v6 = slurp(REPO, "pine", "dist", "LucidICT_v6.pine")
        calls = [ln.strip() for ln in v6.split("\n") if re.match(r"\s+strategy\.(entry|exit)\(", ln)]
        self.assertEqual(len(calls), 4)
        market = self.s80[self.s80.index('            if i_entryMode == "MARKET_ON_CONFIRM"'):self.s80.index('            if i_entryMode != "MARKET_ON_CONFIRM"')]
        for c in calls:
            self.assertIn(c, market)
            self.assertEqual(self.s80.count(c), 1)

    def test_every_cancel_rule_is_present(self):
        block = self.s80[self.s80.index("// -- 3b."):self.s80.index("// -- 4.")]
        for why in ("T1 hit", "stop hit", "position closed", "setup invalidated", "expired", "daily stop"):
            self.assertIn('limitCancel := "{}"'.format(why), block)
        self.assertIn("strategy.cancel(ladderId(ldDir, i))", block)
        for why in ("no-entry time", "flatten time", "manual blackout"):
            self.assertIn('r := "{}"'.format(why), self.s80)

    def test_limit_modes_can_never_be_live(self):
        s75 = slurp(SRC, "75_payload.pine")
        body = s75[s75.index("relayLive() =>"):s75.index("buildTag(")]
        self.assertIn('i_entryMode == "MARKET_ON_CONFIRM" and i_tradingEnabled and', body)

    def test_advisors_default_off_and_footprint_only_in_premium(self):
        s10 = slurp(SRC, "10_inputs.pine")
        self.assertRegex(s10, r'i_trendMode\s+= input\.string\("OFF"')
        self.assertRegex(s10, r'i_gexRegime\s+= input\.string\("NONE"')
        self.assertRegex(s10, r'i_entryMode\s+= input\.string\("MARKET_ON_CONFIRM"')
        normal, premium = (pine_lint.strip_comments(slurp(REPO, "pine", "dist", n)) for n in ("LucidICT_v7.pine", "LucidICT_v7_premium.pine"))
        self.assertEqual(pine_lint.Lint(normal).calls("request.footprint"), [])
        self.assertEqual(len(pine_lint.Lint(premium).calls("request.footprint")), 1)
        self.assertRegex(premium, r'i_ofMode\s+= input\.string\("OFF"')


if __name__ == "__main__":
    unittest.main()
