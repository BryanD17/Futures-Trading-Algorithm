#!/usr/bin/env python3
"""Static safety checks for the built Pine strategy (V6 Agent 02, task 02.4). Fails CI on violation.

    python3 tools/pine_lint.py pine/dist/LucidICT_v7.pine

Regex / AST-light: comments and string literals are understood, call arguments are matched by
balanced parentheses across lines, and block structure is read from Pine's indentation.

Rules (each prints PASS/FAIL with evidence):
  L1 single-strategy   exactly one strategy( declaration; no indicator(/library(            (I1)
  L2 version           first line is //@version=6
  L3 lookahead         every request.security( has lookahead = barmerge.lookahead_off, OR the
                       documented non-repainting pair lookahead_on + a [1] offset in the expression
                       (PINE_CONSTRAINTS C-03 / C-17); lookahead_on without [1] always fails  (I8/AP-2)
  L4 entries-in-80     no strategy.entry / strategy.order outside 80_strategy.pine
  L5 no-foreign-orders no order call (entry/order/exit/close/close_all/cancel) references a
                       foreign request.* symbol, a variable assigned from such a request, or any
                       request.* call                                                           (I1)
  L6 confirmed-entries every strategy.entry sits inside an `if ... barstate.isconfirmed ...` block whose
                       condition is not negated and not diluted by `or`                          (I8)
  L7 entry-has-stop    every strategy.entry id has a strategy.exit(from_entry = <id>, stop = ...)
                       (an exit without from_entry covers all entries)                         (I2)
  L8 no-secrets        no URLs, webhook endpoints, key/secret/password literals or long tokens  (R5/AP-9)
  L9 no-tick-entries   strategy() does not set calc_on_every_tick = true; pyramiding is 0, or exactly 3
                       when L11 passes                                                          (AP-3/I5/AP-10)
  L10 alert-message    every order call (entry/order/exit/close/close_all) passes a non-empty
                       alert_message = ...; an empty payload fails the relay alert
                       (PLATFORM_FACTS A6: "order calls without alert_message yield an empty string";
                       CrossTrade: the empty payload makes the alert fail)                     (04.1/I2)

  L11 ladder-only      with pyramiding 3: a strategy.entry with limit= sits under
                       `if i_entryMode != "MARKET_ON_CONFIRM"`, one without limit= under
                       `if i_entryMode == "MARKET_ON_CONFIRM"`; every entry is under `if entryReject == ""`;
                       the reject chain holds `if ldDir != 0` (one ladder at a time) and the flatOk(...)
                       check; limit entries take their side from the one `dir` of the signal    (I1/V7)
  L12 compile-classes  the CE10182 / CE10235 classes of #184-#188: no function or method name defined twice
                       or named like a Pine built-in that is called on objects; no function body that ends in
                       an assignment; no `if c ? a : b` without parentheses
  L13 empty-arrays     Pine loops count DOWN when the end is below the start, so `for i = 0 to n - 1` runs with
                       i = 0, -1 on an empty array: such a loop needs an enclosing `if n > 0`, or the comment
                       `// nonempty: <reason>`. And sum/min/max/avg of an empty array is na, which passes a
                       `< 1` check: the call needs an enclosing `if <array>.size() > 0`

Rules L4-L7 apply to every entry PRESENT: a dist with zero entries (Agent 03 not merged yet) passes
them vacuously and says so. Python 3.9+ standard library only.
"""
import re
import sys

FILE_MARKER_RE = re.compile(r"^// ==== file: (\S+) ====$")
ORDER_FUNCS = ("strategy.entry", "strategy.order", "strategy.exit", "strategy.close_all",
               "strategy.close", "strategy.cancel_all", "strategy.cancel")
BUILTIN_METHODS = {"add", "contains", "get", "set", "push", "pop", "shift", "unshift", "size", "clear", "remove",
                   "insert", "fill", "sum", "max", "min", "first", "last", "copy", "slice", "delete", "put", "keys",
                   "values", "join", "concat", "sort", "includes", "avg", "indexof", "range"}
OWN_SYMBOLS = {"syminfo.tickerid", '""', "''", "syminfo.ticker"}


# ----------------------------------------------------------------------------- lexing helpers
def strip_comments(text):
    """Remove // comments (outside string literals), keep line structure and string contents."""
    out = []
    i, n = 0, len(text)
    quote = None
    while i < n:
        ch = text[i]
        if quote:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if ch == quote or ch == "\n":
                quote = None
            i += 1
            continue
        if ch in ("'", '"'):
            quote = ch
            out.append(ch)
            i += 1
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def mask_strings(text):
    """Replace string-literal contents with spaces (same length) so regexes never match inside them."""
    out = []
    quote = None
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if quote:
            if ch == "\\" and i + 1 < n:
                out.append("  ")
                i += 2
                continue
            if ch == quote or ch == "\n":
                quote = None
                out.append(ch)
            else:
                out.append(" ")
            i += 1
            continue
        if ch in ("'", '"'):
            quote = ch
        out.append(ch)
        i += 1
    return "".join(out)


def line_of(text, pos):
    return text.count("\n", 0, pos) + 1


def find_calls(code, masked, name):
    """All calls `name(` -> list of (line_no, args_text). `masked` has strings blanked (same offsets)."""
    pat = re.compile(r"(?<![\w.])" + re.escape(name) + r"\s*\(")
    calls = []
    for m in pat.finditer(masked):
        start = m.end()
        depth = 1
        j = start
        while j < len(masked) and depth > 0:
            c = masked[j]
            if c in "([":
                depth += 1
            elif c in ")]":
                depth -= 1
            j += 1
        calls.append((line_of(masked, m.start()), code[start:j - 1], m.start()))
    return calls


def split_args(args):
    """Split a call's argument text on top-level commas."""
    parts, depth, cur = [], 0, []
    quote = None
    for ch in args:
        if quote:
            cur.append(ch)
            if ch == quote:
                quote = None
            continue
        if ch in ("'", '"'):
            quote = ch
        elif ch in "([":
            depth += 1
        elif ch in ")]":
            depth -= 1
        elif ch == "," and depth == 0:
            parts.append("".join(cur).strip())
            cur = []
            continue
        cur.append(ch)
    if "".join(cur).strip():
        parts.append("".join(cur).strip())
    return parts


def named_arg(parts, key):
    for p in parts:
        m = re.match(r"^" + re.escape(key) + r"\s*=(?!=)\s*(.+)$", p, re.S)
        if m:
            return m.group(1).strip()
    return None


def positional(parts, idx):
    pos = [p for p in parts if not re.match(r"^[A-Za-z_]\w*\s*=(?!=)", p)]
    return pos[idx].strip() if idx < len(pos) else None


# ----------------------------------------------------------------------------- the linter
class Lint:
    def __init__(self, text):
        self.text = text.replace("\r\n", "\n")
        self.lines = self.text.split("\n")
        self.code = strip_comments(self.text)
        self.masked = mask_strings(self.code)
        self.code_lines = self.code.split("\n")
        self.file_of_line = {}
        cur = None
        for i, ln in enumerate(self.lines, start=1):
            m = FILE_MARKER_RE.match(ln.strip())
            if m:
                cur = m.group(1)
            self.file_of_line[i] = cur
        self.results = []

    def add(self, rule, ok, detail):
        self.results.append((rule, ok, detail))

    def calls(self, name):
        return find_calls(self.code, self.masked, name)

    # L1
    def single_strategy(self):
        decl = self.calls("strategy")
        other = self.calls("indicator") + self.calls("library")
        ok = len(decl) == 1 and not other
        self.add("L1 single-strategy", ok,
                 "{} strategy() declaration(s), {} indicator()/library()".format(len(decl), len(other)))

    # L2
    def version(self):
        first = next((ln.strip() for ln in self.lines if ln.strip()), "")
        self.add("L2 version", first == "//@version=6", "first line: " + first[:40])

    # L3
    def lookahead(self):
        bad = []
        calls = self.calls("request.security")
        for line, args, _ in calls:
            parts = split_args(args)
            la = named_arg(parts, "lookahead")
            expr = positional(parts, 2) or named_arg(parts, "expression") or ""
            if la is not None and re.fullmatch(r"barmerge\.lookahead_off", la):
                continue
            if la is not None and re.fullmatch(r"barmerge\.lookahead_on", la) and self.all_offset(expr):
                continue
            bad.append("line {}: lookahead={}".format(line, la))
        # lookahead_on anywhere else (e.g. other request.* functions) without [1]
        for line, args, _ in self.calls("request.security_lower_tf"):
            if "lookahead" in args:
                bad.append("line {}: request.security_lower_tf has no lookahead parameter".format(line))
        n = len(calls)
        self.add("L3 lookahead", not bad,
                 ("; ".join(bad)) if bad else "{} request.security call(s), all lookahead_off (or on+[1])".format(n))

    @staticmethod
    def all_offset(expr):
        """Every element of the requested expression (a tuple or one value) ends in [1]."""
        e = expr.strip()
        items = split_args(e[1:-1]) if e.startswith("[") and e.endswith("]") else [e]
        return bool(items) and all(x.replace(" ", "").endswith("[1]") for x in items)

    def entries(self):
        return self.calls("strategy.entry")

    # L4
    def entries_in_80(self):
        bad = []
        n = 0
        for fn in ("strategy.entry", "strategy.order"):
            for line, _, _ in self.calls(fn):
                n += 1
                src = self.file_of_line.get(line)
                if src != "80_strategy.pine":
                    bad.append("{} at line {} (source {})".format(fn, line, src))
        detail = "; ".join(bad) if bad else (
            "{} entry/order call(s), all in 80_strategy.pine".format(n) if n else
            "0 strategy.entry/order calls (Agent 03 not merged yet) — vacuous PASS")
        self.add("L4 entries-in-80", not bad, detail)

    # L5
    def no_foreign_orders(self):
        foreign_names = set()
        foreign_syms = []
        for line, args, pos in self.calls_any_request():
            parts = split_args(args)
            sym = positional(parts, 0) or named_arg(parts, "symbol") or ""
            if sym.strip() in OWN_SYMBOLS:
                continue
            foreign_syms.append((line, sym.strip()))
            for tok in re.findall(r"[A-Za-z_][\w.]*", sym):
                if tok not in ("syminfo.tickerid", "ticker.new", "ticker.modify"):
                    foreign_names.add(tok)
            # LHS of the assignment on the call's line(s)
            line_start = self.masked.rfind("\n", 0, pos) + 1
            lhs = self.masked[line_start:pos]
            m = re.match(r"^\s*(?:var\s+)?(?:[\w<>\[\]]+\s+)?(\[[^\]]*\]|[A-Za-z_]\w*)\s*:?=\s*$", lhs)
            if m:
                for tok in re.findall(r"[A-Za-z_]\w*", m.group(1)):
                    foreign_names.add(tok)
        bad = []
        norders = 0
        for fn in ORDER_FUNCS:
            for line, args, _ in self.calls(fn):
                norders += 1
                masked_args = mask_strings(args)
                if "request." in masked_args:
                    bad.append("{} at line {} calls request.*".format(fn, line))
                for name in foreign_names:
                    if re.search(r"(?<![\w.])" + re.escape(name) + r"(?![\w])", masked_args):
                        bad.append("{} at line {} references foreign-symbol data '{}'".format(fn, line, name))
        detail = "; ".join(bad) if bad else "{} order call(s); foreign request symbols {} -> data names {} never used in orders".format(
            norders, [s for _, s in foreign_syms] or "none", sorted(foreign_names) or "none")
        self.add("L5 no-foreign-orders", not bad, detail)

    def calls_any_request(self):
        out = []
        pat = re.compile(r"(?<![\w.])(request\.\w+)\s*\(")
        for m in pat.finditer(self.masked):
            out.extend(c for c in find_calls(self.code, self.masked, m.group(1)) if c[2] == m.start())
        return out

    # block ancestry from indentation
    def ancestors(self, line_no):
        res = []
        cur_indent = None
        for i in range(line_no, 0, -1):
            raw = self.code_lines[i - 1]
            if not raw.strip():
                continue
            ind = len(raw) - len(raw.lstrip(" "))
            if cur_indent is None:
                cur_indent = ind
                continue
            if ind < cur_indent:
                res.append(raw.strip())
                cur_indent = ind
                if ind == 0:
                    break
        return res

    # L6
    def confirmed_entries(self):
        bad = []
        ents = self.entries()
        for line, _, _ in ents:
            anc = self.ancestors(line)
            # the guard must be an `if` whose condition contains barstate.isconfirmed, not negated and not
            # diluted by `or` (if a or barstate.isconfirmed can fire intrabar)
            ok = any(re.match(r"^(else\s+)?if\b", a) and re.search(r"(?<!not )barstate\.isconfirmed", a)
                     and not re.search(r"not\s+barstate\.isconfirmed", a)
                     and not re.search(r"(?<![\w.])or(?![\w.])", a) for a in anc)
            if not ok:
                bad.append("strategy.entry at line {} is not inside an `if barstate.isconfirmed` block (and-only guard)".format(line))
        detail = "; ".join(bad) if bad else ("{} strategy.entry call(s), all guarded".format(len(ents)) if ents
                                              else "0 strategy.entry calls — vacuous PASS")
        self.add("L6 confirmed-entries", not bad, detail)

    # L7
    def entry_has_stop(self):
        exits = []
        for line, args, _ in self.calls("strategy.exit"):
            parts = split_args(args)
            stop = named_arg(parts, "stop")
            has_stop = stop is not None and stop.strip() != "na"
            exits.append((named_arg(parts, "from_entry"), has_stop, line))
        bad = []
        ents = self.entries()
        for line, args, _ in ents:
            parts = split_args(args)
            eid = named_arg(parts, "id") or positional(parts, 0)
            ok = any(has and (fe is None or fe.strip() == (eid or "").strip()) for fe, has, _ in exits)
            if not ok:
                bad.append("strategy.entry({}) at line {} has no strategy.exit(from_entry = {}, stop = ...)".format(eid, line, eid))
        detail = "; ".join(bad) if bad else ("{} entry id(s) paired with a stop exit".format(len(ents)) if ents
                                              else "0 strategy.entry calls — vacuous PASS")
        self.add("L7 entry-has-stop", not bad, detail)

    # L8
    def no_secrets(self):
        bad = []
        pats = [
            (re.compile(r"https?://", re.I), "URL"),
            (re.compile(r"webhook\.[a-z]|hooks\.[a-z]", re.I), "webhook host"),
            (re.compile(r"""(?i)\b(key|secret|password|passwd|token|api_?key)\s*[=:]\s*["']?(?!<)[A-Za-z0-9_\-+/]{6,}"""), "credential assignment"),
            (re.compile(r"""["'][A-Za-z0-9_\-+/=]{32,}["']"""), "long token literal"),
        ]
        for i, ln in enumerate(self.lines, start=1):
            for rx, what in pats:
                if rx.search(ln):
                    bad.append("line {}: {}".format(i, what))
        # secret-like inputs must default to empty or a <PLACEHOLDER>
        for line, args, _ in self.calls("input.string"):
            parts = split_args(args)
            title = (positional(parts, 1) or named_arg(parts, "title") or "").lower()
            defval = (positional(parts, 0) or named_arg(parts, "defval") or "").strip()
            if re.search(r"secret|key|password|token|account", title):
                if defval not in ('""', "''") and not re.fullmatch(r"""["']<[A-Z0-9_]+>["']""", defval):
                    bad.append("line {}: secret-like input {} defaults to {}".format(line, title, defval))
        self.add("L8 no-secrets", not bad, "; ".join(bad) if bad else "no URLs / keys / tokens / secret defaults")

    # L9
    def no_tick_entries(self):
        decl = self.calls("strategy")
        bad = []
        if decl:
            parts = split_args(decl[0][1])
            cet = named_arg(parts, "calc_on_every_tick")
            if cet is not None and cet.strip() == "true":
                bad.append("calc_on_every_tick = true")
            pyr = named_arg(parts, "pyramiding")
            pyr = "0" if pyr is None else pyr.strip()
            if pyr not in ("0", "3"):
                bad.append("pyramiding = " + pyr)
            elif pyr == "3" and self.ladder_problems():
                bad.append("pyramiding = 3 without the ladder guards (L11)")
        self.add("L9 no-tick-entries", not bad, "; ".join(bad) if bad else "calc_on_every_tick off, pyramiding " + (pyr if decl else "0"))

    # L11
    def pyramids(self):
        decl = self.calls("strategy")
        return bool(decl) and (named_arg(split_args(decl[0][1]), "pyramiding") or "0").strip() != "0"

    def ladder_problems(self):
        if not self.entries():
            return ["no strategy.entry to justify pyramiding"]
        bad = []
        flat = re.sub(r"[ \t]+", " ", self.code)
        if not re.search(r'if ldDir != 0\s*\n\s*entryReject := "', flat):
            bad.append("no `if ldDir != 0` reject (one ladder at a time)")
        if not re.search(r"not flatOk\([^\n]*\n\s*entryReject := \"", flat):
            bad.append("no flatOk(...) reject")
        for line, args, _ in self.entries():
            parts = split_args(args)
            anc = self.ancestors(line)
            is_limit = named_arg(parts, "limit") is not None
            if named_arg(parts, "stop") is not None:
                bad.append("strategy.entry at line {} is a stop entry".format(line))
            want = 'if i_entryMode {} "MARKET_ON_CONFIRM"'.format("!=" if is_limit else "==")
            if want not in anc:
                bad.append("strategy.entry at line {} is not under `{}`".format(line, want))
            if 'if entryReject == ""' not in anc:
                bad.append("strategy.entry at line {} is not under the reject chain".format(line))
            side = positional(parts, 1) or named_arg(parts, "direction") or ""
            if is_limit and side != "dir > 0 ? strategy.long : strategy.short":
                bad.append("limit entry at line {} does not take its side from `dir`".format(line))
        return bad

    def ladder_only(self):
        bad = self.ladder_problems() if self.pyramids() else []
        self.add("L11 ladder-only", not bad, "; ".join(bad) if bad else
                 ("only the limit modes can hold more than one entry" if self.pyramids() else "pyramiding 0"))

    # L12
    def compile_classes(self):
        bad, seen = [], {}
        ml = self.masked.split("\n")
        for i, ln in enumerate(ml):
            if re.search(r"^\s*(else )?if [^(\n]*\?", ln):
                bad.append("line {}: ternary condition without parentheses".format(i + 1))
            m = re.match(r"^(?:export )?(?:method )?([A-Za-z_]\w*)\s*\([^\n]*\)\s*=>\s*(.*)$", ln)
            if not m:
                continue
            name = m.group(1)
            if name in seen:
                bad.append("line {}: {} is also defined at line {} (CE10182)".format(i + 1, name, seen[name]))
            seen[name] = i + 1
            if name in BUILTIN_METHODS:
                bad.append("line {}: {} overloads a built-in method (CE10182)".format(i + 1, name))
            if m.group(2).strip():
                continue
            body = []
            for nxt in ml[i + 1:]:
                if nxt.strip() and not nxt.startswith("    "):
                    break
                if nxt.strip():
                    body.append(nxt)
            tail = body[-1] if body else ""
            if not re.match(r"^    \S", tail) and not any(re.match(r"^    switch\b", b) for b in body):
                bad.append("line {}: {} ends inside a nested block (CE10235)".format(i + 1, name))
            elif re.match(r"^    \S.*?(:=|[+\-*/]=)", tail) or re.match(r"^    [\w<>]+ \w+ = ", tail):
                bad.append("line {}: {} ends in an assignment (CE10235)".format(i + 1, name))
        self.add("L12 compile-classes", not bad, "; ".join(bad) if bad else "{} functions checked".format(len(seen)))

    # L10
    def alert_message(self):
        bad = []
        n = 0
        for fn in ("strategy.entry", "strategy.order", "strategy.exit", "strategy.close_all", "strategy.close"):
            for line, args, _ in self.calls(fn):
                n += 1
                am = named_arg(split_args(args), "alert_message")
                if am is None:
                    bad.append("{} at line {} has no alert_message".format(fn, line))
                elif re.fullmatch(r"""\s*(["'])\s*\1\s*|na""", am):
                    bad.append("{} at line {} has an empty alert_message".format(fn, line))
        detail = "; ".join(bad) if bad else ("{} order call(s), all with a non-empty alert_message".format(n) if n
                                              else "0 order calls — vacuous PASS")
        self.add("L10 alert-message", not bad, detail)

    # L13
    def empty_arrays(self):
        bad, n = [], 0
        for i, ln in enumerate(self.masked.split("\n"), start=1):
            m = re.match(r"^\s*for \w+ = (\d+) to (.+?) - (\d+)\s*$", ln)
            if m:
                n += 1
                need = int(m.group(1)) + int(m.group(3))          # smallest length for a forward loop
                if not re.search(r"// nonempty: \S", self.lines[i - 1]) and not self.guarded(i, m.group(2), need):
                    bad.append("line {}: `{}` counts down when it is empty".format(i, ln.strip()))
            for a in re.finditer(r"([A-Za-z_][\w.]*)\.(sum|min|max|avg)\(\)", ln):
                n += 1
                if not self.guarded(i, a.group(1) + ".size()", 1):
                    bad.append("line {}: {} is na when the array is empty".format(i, a.group(0)))
        self.add("L13 empty-arrays", not bad, "; ".join(bad) if bad else "{} loop(s) / array statistic(s) checked".format(n))

    def guarded(self, line, expr, need):
        for a in self.ancestors(line):
            if not re.match(r"^((else )?if|while)\b", a) or re.search(r"(?<![\w.])or(?![\w.])", a):
                continue
            for op, v in re.findall(r"(?<![\w.])" + re.escape(expr) + r" (>=?) (\d+)", a):
                if int(v) + (op == ">") >= need:
                    return True
        return False

    def run(self):
        self.single_strategy()
        self.version()
        self.lookahead()
        self.entries_in_80()
        self.no_foreign_orders()
        self.confirmed_entries()
        self.entry_has_stop()
        self.no_secrets()
        self.no_tick_entries()
        self.alert_message()
        self.ladder_only()
        self.compile_classes()
        self.empty_arrays()
        return all(ok for _, ok, _ in self.results)


def lint_text(text):
    lt = Lint(text)
    ok = lt.run()
    return ok, lt.results


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if not argv:
        print("usage: python3 tools/pine_lint.py <file.pine> [...]", file=sys.stderr)
        return 2
    all_ok = True
    for path in argv:
        with open(path, "r", encoding="utf-8") as fh:
            text = fh.read()
        ok, results = lint_text(text)
        print("pine_lint: " + path)
        for rule, rok, detail in results:
            print("  [{}] {}: {}".format("PASS" if rok else "FAIL", rule, detail))
        print("pine_lint: {} ({}/{} rules pass)".format("OK" if ok else "FAILED",
                                                       sum(1 for _, r, _ in results if r), len(results)))
        all_ok = all_ok and ok
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
