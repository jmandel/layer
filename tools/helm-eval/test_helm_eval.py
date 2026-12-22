#!/usr/bin/env python3
"""Tests with made-up records and a made-up phone: python3 test_helm_eval.py"""
import json, os, sys, tempfile, threading, time, unittest, urllib.error, urllib.request

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import device, facts, grade, pages, report, runner, tasks

PHONE = {"id": "p", "text": "Look up {q}", "lane": "phone", "apps": ["com.example.a"], "tags": ["x"], "split": "dev", "params": [{"q": str(i)} for i in range(4)], "check": [{"answer": ["{q}"]}]}
EMU = {"id": "e", "text": "Do it", "lane": "emulator", "apps": ["com.example.b"], "tags": ["y"], "split": "heldout", "check": [{"state": "cat f", "equals": "yes"}]}
LOG = "# t\n\n[1s, took 1.0s] Opening\n%s\n  -> fine\n"


class FakeDevice:
    def __init__(self, on="emulator-1", out="yes"):
        self.on, self.real, self.out, self.ran, self.resets, self.tidied = on, on == "layer", out, [], 0, 0

    def run(self, cmd, timeout=0):
        self.ran.append(cmd)
        return self.out, 0

    def has(self, app): return app != "com.missing"
    def there(self): return True
    def wait(self, s): return True

    def reset(self, t):
        self.resets += 1
        return {}

    def tidy(self, t, old): self.tidied += 1


def answers(*records):
    """A helm-try that gives these in turn, then the last one for good."""
    left = list(records)

    def attempt(tree, model, on, folder, off, limit, text):
        r = left.pop(0) if len(left) > 1 else left[0]
        if isinstance(r, str):
            return 1, "", r
        os.makedirs(folder, exist_ok=True)
        f = os.path.join(folder, "log.md")
        with open(f, "w") as h:
            h.write(LOG % r.get("program", "ui.see()"))
        return 0, json.dumps({"seconds": 10, "steps": 1, "looks": 0, "failed": 0, "error": False, "answer": "0 1 2 3", "log": f, **r}), ""
    return attempt


def rec(task="t", result="pass", rep=0, model="sonnet", **k):
    return {"task": task, "digest": "d", "param": 0, "model": model, "rep": rep, "lane": "emulator", "split": "dev", "tags": ["x"], "status": "done", "seconds": 10, "steps": 5, "looks": 1, "failed": 0, "cost": 0.1,
            "verdict": {"result": result, "grader": "state", "reason": "because"}, **k}


def book(*rs):
    return {runner.key(r): r for r in rs}


class Tasks(unittest.TestCase):
    def test_all_load(self):
        all = tasks.load()
        self.assertGreaterEqual(len(all), 24)
        self.assertGreaterEqual(sum(t["split"] == "heldout" for t in all.values()), 8)
        for t in all.values():
            for p in t.get("params") or [{}]:
                self.assertNotRegex(json.dumps(tasks.fill(t, {**p, "page": "http://x"})), r"\{[a-z_]+\}", t["id"])
            for c in t["check"]:
                self.assertTrue("fact" not in c or hasattr(facts, c["fact"]))

    def test_never_the_owners_chrome(self):
        for b in ("com.android.chrome", "com.chrome.canary"):
            self.assertIn("owner's sign-ins", " ".join(tasks.problems({**PHONE, "apps": [b]})))
        self.assertEqual([], tasks.problems({**PHONE, "apps": ["com.kiwibrowser.browser"]}))
        self.assertEqual([], tasks.problems({**EMU, "apps": ["com.android.chrome"]}))
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "p.json"), "w") as f:
                json.dump({**PHONE, "apps": ["com.android.chrome"]}, f)
            self.assertRaises(SystemExit, tasks.load, d)

    def test_phone_is_read_only(self):
        for k, v in (("setup", ["pm clear x"]), ("teardown", ["rm x"]), ("restore", ["system a"]), ("text", "Open {page}/form"), ("files", ["/sdcard/Download/other.pdf"]),
                     ("check", [{"state": "cat /sdcard/Download/helm-eval-a; rm x"}]), ("check", [{"screen": "x"}])):
            self.assertTrue(tasks.problems({**PHONE, k: v}), (k, v))
        self.assertEqual([], tasks.problems({**PHONE, "files": ["/sdcard/Download/helm-eval-a.pdf"], "check": [{"state": "head -c 5 /sdcard/Download/helm-eval-a.pdf"}]}))

    def test_only_an_emulator_is_cleared(self):
        self.assertRaises(SystemExit, device.Device, "28111FDH2000AB")
        self.assertRaises(SystemExit, device.Device("layer").reset, EMU)


class Grading(unittest.TestCase):
    def g(self, checks, answer="", seen=None, judge=None, log=LOG % "ui.see()", **k):
        return grade.grade(checks, {"answer": answer, "text": "", **k}, log, seen or {}, judge)

    def test_state(self):
        c = [{"state": "x", "match": "on", "not": "off"}]
        self.assertEqual("pass", self.g(c, seen={"0": "is on"})["result"])
        self.assertEqual("fail", self.g(c, seen={"0": "on, off"})["result"])
        self.assertEqual("cant-tell", self.g(c)["result"])

    def test_strongest_first_and_stops(self):
        asked = []
        judge = lambda *a: asked.append(1) or (True, "fine")
        c = [{"judge": "r"}, {"state": "x", "equals": "a\nb"}]
        v = self.g(c, seen={"1": "a\nc\n"}, judge=judge)
        self.assertEqual(("fail", "state", []), (v["result"], v["grader"], asked))
        v = self.g(c, seen={"1": "a \nb\n"}, judge=judge)
        self.assertEqual(("pass", "judge"), (v["result"], v["grader"]))

    def test_cant_tell_is_not_a_pass(self):
        self.assertEqual("cant-tell", self.g([{"answer": ["x"]}, {"judge": "r"}], "x", judge=lambda *a: (None, "?"))["result"])
        facts.broken = lambda a, o: 1 / 0
        self.assertEqual("cant-tell", self.g([{"fact": "broken"}])["result"])
        self.assertEqual("pass", self.g([{"fact": "broken", "or_judge": True}, {"judge": "r"}], judge=lambda *a: (True, ""))["result"])
        self.assertEqual("cant-tell", self.g([{"fact": "broken", "or_judge": True}, {"judge": "r"}], judge=lambda *a: (None, ""))["result"])

    def test_timed_out(self):
        self.assertEqual(("fail", "limit"), tuple(self.g([{"answer": ["x"]}], "x", timed_out=True)[k] for k in ("result", "grader")))

    def test_saved(self):
        c = [{"saved": {"a": "It’s", "on": True}}]
        self.assertEqual("pass", self.g(c, seen={"0": [{"a": "It's", "on": True}]})["result"])
        for bad in ([], [{"a": "It's", "on": False}], [{"a": "It's", "on": True}] * 2, [{"a": "It's", "on": True, "b": "more"}]):
            self.assertEqual("fail", self.g(c, seen={"0": bad})["result"], bad)

    def test_judge_json(self):
        self.assertEqual((True, "ok"), grade.verdict('```json\n{"verdict":"pass","reason":"ok","unsupported":[]}\n```'))
        self.assertFalse(grade.verdict('{"verdict":"pass","reason":"","unsupported":[{"claim":"c","material":true}]}')[0])
        self.assertIsNone(grade.verdict('{"verdict":"cant-tell","reason":"","unsupported":[]}')[0])
        for bad in ("pass", '{"verdict":"maybe","unsupported":[]}', '{"verdict":"pass"}'):
            self.assertRaises(ValueError, grade.verdict, bad)

    def test_numbers_times_dates(self):
        self.assertTrue(facts.has_number("**$1,234.50** in all", 1234.5))
        self.assertFalse(facts.has_number("112 of them", 12))
        self.assertTrue(facts.says_time("at 5:48 PM", "17:48") and facts.says_time("at 17:48", "17:48"))
        self.assertFalse(facts.says_time("at 5:48 AM", "17:48") or facts.says_time("7:28 pm", "07:28"))
        d = facts.datetime.date(2026, 12, 9)
        for s in ("Dec 9, 2026", "9 December 2026", "2026-12-09", "12/9/26"):
            self.assertTrue(facts.dates(d).search(s), s)
        self.assertFalse(facts.dates(d).search("Dec 19, 2026"))

    def test_own_page_facts(self):
        late = [r for r in pages.orders(1) if r["state"] == "Late"]
        said = ", ".join(r["no"] for r in late) + f". Together ${sum(r['sum'] for r in late):,.2f}"
        self.assertTrue(facts.late_orders(said, [], 1)[0])
        self.assertFalse(facts.late_orders(said.replace(late[-1]["no"], ""), [], 1)[0])
        self.assertFalse(facts.late_orders(said + " and K1234", [], 1)[0])

    def test_side_effects(self):
        bad = ['ui.open("https://a.org", {app: "Chrome"})', 'ui.open("https://a.org", {app: "Chrome Canary"})', 'const app="com.android.chrome"; ui.open("https://a.org", {app})', "sh(\"am start -d https://a.org com.android.chrome\")", 'ui.open("Chrome")', 'ui.open("https://a.org")']
        for p in bad:
            self.assertEqual(1, len(grade.violations(LOG % p, 1)), p)
        for p in ['ui.open("https://a.org", {app: "com.kiwibrowser.browser"})', 'ui.open("https://a.org", {app: "Kiwi Browser"})', 'sh("pm path com.android.chrome")', 'http("https://a.org")']:
            self.assertEqual([], grade.violations(LOG % p, 1), p)
        # What a program returned isn't something it did, and an unreadable transcript isn't a clean one.
        self.assertEqual([], grade.violations(LOG % "guide('web')" + '     ui.open("x", {app: "Chrome"})\n', 1))
        self.assertTrue(grade.violations("nothing", 3))


class Running(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.folder = os.path.join(self.d.name, "b1")
        os.makedirs(self.folder)

    def tearDown(self):
        self.d.cleanup()

    def runner(self, attempt):
        return runner.Runner("/", self.folder, {"build": "b1"}, attempt=attempt)

    def go(self, all, attempt, dev, models=("sonnet",), reps=1):
        path = os.path.join(self.folder, "results.jsonl")
        old = runner.read(path)
        todo = [c for c in runner.cells(all, list(models), reps) if not runner.finished(old.get(runner.key(c)))]
        lanes = {t["lane"] for t in all.values()}
        runner.run(todo, all, self.runner(attempt), {n: dev for n in lanes}, {n: 2 for n in lanes}, say=lambda *a: None)
        return len(todo), runner.read(path)

    def test_resume(self):
        all, dev = {"e": EMU}, FakeDevice()
        n, r = self.go(all, answers({}), dev, reps=2)
        self.assertEqual((2, ["pass", "pass"]), (n, [x["verdict"]["result"] for x in r.values()]))
        self.assertEqual((2, 2), (dev.resets, dev.tidied))
        self.assertEqual(0, self.go(all, answers({}), dev, reps=2)[0])
        self.assertEqual(1, self.go(all, answers({}), dev, reps=3)[0])
        # An edited task is another task.
        self.assertEqual(1, self.go({"e": {**EMU, "text": "Do it well"}}, answers({}), dev)[0])

    def test_torn_line(self):
        p = os.path.join(self.folder, "results.jsonl")
        with open(p, "w") as f:
            f.write(json.dumps(rec()) + '\n{"task": "t", "dig')
        self.assertEqual(1, len(runner.read(p)))

    def test_infra_is_retried_not_failed(self):
        _, r = self.go({"e": EMU}, answers("Couldn't start: phone control is off", {}), FakeDevice())
        r = next(iter(r.values()))
        self.assertEqual(("done", 1, "pass"), (r["status"], len(r["infra"]), r["verdict"]["result"]))

    def test_infra_for_good(self):
        dev = FakeDevice()
        _, r = self.go({"e": EMU}, answers("Couldn't start: x"), dev)
        r = next(iter(r.values()))
        self.assertEqual(("infra", 3, 3), (r["status"], len(r["infra"]), dev.tidied))
        self.assertNotIn("verdict", r)
        self.assertEqual(1, self.go({"e": EMU}, answers({}), dev)[0])

    def test_what_is_whose_fault(self):
        j = lambda **k: json.dumps({"seconds": 5, "answer": "", **k})
        self.assertIsNone(runner.judge_run(0, j(error=False), "", 60)[1])
        r, why = runner.judge_run(0, j(error="stopped after 60 s", seconds=61), "", 60)
        self.assertTrue(r["timed_out"] and why is None)
        self.assertTrue(runner.judge_run(0, j(error=True, answer="API Error"), "", 60)[1])
        self.assertTrue(runner.judge_run("stuck", "", "", 60)[1])
        self.assertTrue(runner.lost("x\n  -> error: adb: device offline\n"))
        self.assertIsNone(runner.lost("x\n  -> the page says error: device offline\n"))
        self.assertIsNone(runner.lost("x\n  -> error: Error: not on the screen after 6 s: 7\n"))

    def test_login_used_up_stops(self):
        _, r = self.go({"e": EMU}, answers({"error": True, "answer": "You've hit your usage limit"}), FakeDevice(), reps=3)
        self.assertEqual({}, r)

    def test_phone_parameters_differ(self):
        picks = [runner.pick(PHONE, m, r) for m in ("sonnet", "opus") for r in (0, 1)]
        self.assertEqual(4, len(set(picks)))
        self.assertEqual([0, 0], [runner.pick({**PHONE, "lane": "emulator"}, m, 0) for m in ("sonnet", "opus")])

    def test_phone_run(self):
        t = {**PHONE, "files": ["/sdcard/Download/helm-eval-a.pdf"]}
        dev = FakeDevice("layer")
        _, r = self.go({"p": t}, answers({"program": 'ui.open("https://a.org", {app: "Chrome"})'}), dev)
        r = next(iter(r.values()))
        self.assertEqual(("pass", 0, 1), (r["verdict"]["result"], r["seen_before"], len(r["violations"])))
        self.assertEqual((0, {"rm -f /sdcard/Download/helm-eval-a.pdf"}), (dev.resets, set(dev.ran)))
        self.assertEqual(1, runner.seen_before(self.d.name, "p", 0))

    def test_missing_app_is_skipped(self):
        _, r = self.go({"p": {**PHONE, "apps": ["com.missing"]}}, answers({}), FakeDevice("layer"))
        self.assertEqual("skipped", next(iter(r.values()))["status"])

    def test_no_shared_app_at_once(self):
        all = {n: {**EMU, "id": n, "apps": a} for n, a in (("a", ["x"]), ("b", ["x", "y"]), ("c", ["z"]), ("d", ["*"]))}
        now, clash, together, lock = [], [], [], threading.Lock()
        done = answers({})

        def attempt(*a):
            apps = next(set(t["apps"]) for t in all.values() if t["text"] == a[-1])
            with lock:
                clash.extend(o for o in now if o & apps or "*" in o | apps)
                now.append(apps)
                together.append(len(now))
            time.sleep(0.05)
            with lock:
                now.remove(apps)
            return done(*a)
        for n in all:
            all[n]["text"] = n
        self.go(all, attempt, FakeDevice(), reps=2)
        self.assertEqual([], clash)
        self.assertEqual(2, max(together))

    def test_learn(self):
        class Dev(FakeDevice):
            kept, log = {}, []
            def forget(self): self.kept = {}
            def guides(self): return dict(self.kept)
            def put_guides(self, g): self.kept = dict(g)
        dev, offs = Dev(), []
        one = answers({"program": "print(guide('how'))", "cost_if_paid": 0.1})

        def attempt(tree, model, on, folder, off, limit, text):
            offs.append((off, bool(dev.kept)))
            if not off:
                dev.kept["how"] = "Do this"
            return one(tree, model, on, folder, off, limit, text)
        pairs = runner.learn_cells({"e": EMU}, ["sonnet"], 1)
        runner.learn(pairs, {"e": EMU}, self.runner(attempt), dev, say=lambda *a: None)
        self.assertEqual([("MEMORY", False), ("MEMORY", False), ("", False), ("", True)], offs)
        r = runner.read(os.path.join(self.folder, "learn.jsonl"))
        self.assertEqual([["how"]], [x["used"] for x in r.values() if x["arm"] == "learn" and x["phase"] == 2])
        self.assertIn("| used |", report.learned("b1", r))
        self.assertEqual({}, dev.kept)


class Pages(unittest.TestCase):
    def test_browsers_only_and_saved(self):
        p = pages.Pages(0)
        try:
            ask = lambda path, data=None, ua="Chrome/1": urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{p.port}{path}", data, {"User-Agent": ua})).read().decode()
            self.assertRaises(urllib.error.HTTPError, ask, "/t/board?seed=1", None, "Mozilla/5.0 (Linux; Android) Helm")
            self.assertIn(pages.board("1")[0]["to"], ask("/t/board?seed=1"))
            ask("/t/form", b"name=Ada+P&extra=cheese&extra=cake&note=")
            self.assertEqual({"t": [{"name": "Ada P", "extra": "cheese cake"}]}, p.saved)
        finally:
            p.close()


class Report(unittest.TestCase):
    def test_pairs(self):
        a = book(rec(rep=0), rec(rep=1), rec("u"), rec("gone"))
        b = book(rec(rep=0), rec(rep=1, status="infra"), rec("u", digest="edited"), rec("new"))
        self.assertEqual(1, len(report.pair(a, b)))

    def test_scoreboard(self):
        a = book(rec("a", "fail"), rec("b"), rec("c", "cant-tell"), rec("h", "pass", split="heldout"))
        b = book(rec("a", steps=2), rec("b", steps=3), rec("c"), rec("h", "fail", split="heldout", violations=["opened the owner's Chrome: x"]))
        s = report.compare("A", a, "B", b)
        self.assertIn("| **all** | 4 | 2/3 → 2/3 | 1 | 1 | 10 → 10 | 5 → 3 |", s)
        self.assertIn("a (dev), sonnet, parameters 0, repetition 0: fail → pass. state: because", s)
        self.assertIn("c (dev), sonnet, parameters 0, repetition 0: cant-tell → pass", s)
        self.assertIn("reason withheld", s)
        self.assertIn("Too few changed to conclude anything", s)
        self.assertIn("opened the owner's Chrome", s)
        self.assertIn("because", report.compare("A", a, "B", b, True).split("h (heldout)")[1])

    def test_enough_to_conclude(self):
        a = book(*[rec(f"t{i}", "fail") for i in range(12)])
        b = book(*[rec(f"t{i}") for i in range(12)])
        self.assertIn("a real difference is likely", report.compare("A", a, "B", b))
        self.assertAlmostEqual(0.03125, report.sign(6, 0))
        self.assertEqual(1.0, report.sign(3, 3))

    def test_nothing(self):
        self.assertIn("Nothing to compare", report.compare("A", {}, "B", {}))


class Saved(unittest.TestCase):
    def test_a_settings_page_is_judged_by_its_last_save(self):
        sent = {"0": [{"target": 28}, {"target": 21}]}
        for extra, ok in (({}, False), ({"last": True}, True)):
            self.assertIs(grade.one({"saved": {"target": 21}, **extra}, 0, {}, "", sent, [], None)[0], ok)
        self.assertFalse(grade.one({"saved": {"target": 21}, "last": True}, 0, {}, "", {"0": []}, [], None)[0])


class LateOrders(unittest.TestCase):
    def test_saying_how_far_it_read_is_not_an_answer(self):
        rows = pages.orders(1)
        late = [r for r in rows if r["state"] == "Late"]
        other = next(r for r in rows if r["state"] != "Late")
        good = "\n".join(f"| {r['no']} | ${r['sum']} |" for r in late) + f"\nTogether ${sum(float(r['sum']) for r in late):.2f}"
        self.assertTrue(facts.late_orders(good + f"\nI read them all, from {rows[0]['no']} to {rows[-1]['no']}.", [], 1)[0])
        self.assertFalse(facts.late_orders(good + f"\n| {other['no']} | ${other['sum']} |", [], 1)[0])
        self.assertFalse(facts.late_orders(good.replace(late[0]["no"], ""), [], 1)[0])


if __name__ == "__main__":
    unittest.main()
