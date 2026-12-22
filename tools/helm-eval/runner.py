"""Runs cells: (build, task, parameter set, model, repetition). Finished ones are skipped, so a stopped run picks up where it was."""
import concurrent.futures, glob, hashlib, json, os, re, signal, subprocess, threading, time

import grade, tasks
from device import Gone, GONE

MODELS = ["sonnet", "opus", "fable", "haiku"]
LIMIT = 600
TRIES = 3
OUT_OF_USE = re.compile(r"(hit|reached) your .{0,30}limit|usage limit|credit balance|please run /login|invalid api key|not logged in", re.I)


# Builds

def git(tree, *a):
    return subprocess.run(["git", "-C", tree, *a], capture_output=True, text=True).stdout.strip()


def build(tree):
    """What's being tested. The sha is of the last commit to Helm or helm-try, so other commits don't start a run over."""
    what = ["android", "tools/helm-try"]
    diff = git(tree, "diff", "HEAD", "--", *what) + git(tree, "ls-files", "-o", "--exclude-standard", "--", *what)
    with open(os.path.join(tree, "android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java")) as f:
        version = int(re.search(r"int VERSION = (\d+)", f.read())[1])
    sha = git(tree, "log", "-1", "--format=%h", "--", *what)
    label = f"{sha}-v{version}" + ("-dirty-" + hashlib.sha1(diff.encode()).hexdigest()[:6] if diff else "")
    return {"code": label, "sha": sha, "head": git(tree, "rev-parse", "--short", "HEAD"), "dirty": bool(diff), "version": version}


def check_apk(folder, b, devices):
    """A build's results come from one installed app per device, however the build is named."""
    f = os.path.join(folder, "build.json")
    was = json.load(open(f)) if os.path.exists(f) else {**b, "apk": {}}
    if was["code"] != b["code"]:
        print(f"note: {os.path.basename(folder)} was started from {was['code']}; the source is now {b['code']}")
    for d in devices:
        apk = d.apk()
        if not apk:
            raise SystemExit(f"Helm isn't installed on {d.on}, or it can't be reached")
        if was["apk"].setdefault(d.on, apk) != apk:
            raise SystemExit(f"Helm on {d.on} isn't the app the build {os.path.basename(folder)} was tested with; give this one another --build name")
    with open(f, "w") as h:
        json.dump(was, h, indent=1)
    return was["apk"]


# Cells

def pick(task, model, rep):
    """Which parameter set. On the phone nothing can be cleared, so models and repetitions each get their own while they last."""
    n = len(task.get("params") or [{}])
    return ((MODELS.index(model) if model in MODELS else 0) + rep * 2) % n if task["lane"] == "phone" else rep % n


def cells(all, models, reps):
    return [{"task": t["id"], "digest": tasks.digest(t), "param": pick(t, m, r), "model": m, "rep": r, "lane": t["lane"], "split": t["split"], "tags": t["tags"]}
            for r in range(reps) for t in all.values() for m in models]


def key(c):
    return (c["task"], c["digest"], c["param"], c["model"], c["rep"], c.get("arm", ""), c.get("phase", 0))


def read(path):
    """The last word on each cell. A line cut off by a crash is dropped."""
    last = {}
    if os.path.exists(path):
        with open(path) as f:
            for line in f:
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                last[key(r)] = r
    return last


def finished(r):
    return r is not None and r["status"] == "done"


def seen_before(out, task, param):
    """How often the phone has done this very job already, in any build: its apps may still show the answer."""
    n = 0
    for f in glob.glob(os.path.join(out, "*", "results.jsonl")):
        with open(f) as h:
            n += sum(r.get("task") == task and r.get("param") == param and r.get("status") == "done" for r in map(safe, h))
    return n


def safe(line):
    try:
        return json.loads(line)
    except ValueError:
        return {}


# One run

def judge_run(code, out, err, limit):
    """(record, why it wasn't a fair try or None). A run nobody could have finished isn't a failure of the agent's."""
    if code == "stuck":
        return {}, "helm-try didn't stop"
    try:
        r = json.loads(out)
    except ValueError:
        return {}, (err or out).strip()[-400:] or "helm-try gave no record"
    e = r.get("error")
    if isinstance(e, str) and (e.startswith("stopped after") or r.get("seconds", 0) >= limit):
        return {**r, "timed_out": True}, None
    if e:
        return r, f"Claude: {e if isinstance(e, str) else (r.get('answer') or '')[:300]}"
    return r, None


def lost(transcript):
    """The connection went during the job: only an error a tool returned counts, not words on a page."""
    for m in re.finditer(r"\n  -> error: ([^\n]*)", transcript):
        if GONE.search(m[1]) or GONE.search("error: " + m[1]):
            return m[1][:200]


STOP, RUNNING = threading.Event(), set()


def stop_all():
    """Ends what's running, so that each job still closes its chat and tidies up."""
    STOP.set()
    for p in list(RUNNING):
        try:
            os.killpg(p.pid, signal.SIGINT)
        except ProcessLookupError:
            pass


def helm_try(tree, model, on, folder, off, limit, text):
    c = [os.path.join(tree, "tools/helm-try"), "--model", model, "--on", on, "--out", folder, "--limit", str(limit), "--no-debrief"]
    p = subprocess.Popen(c + (["--off", off] if off else []) + [text], stdout=subprocess.PIPE, stderr=subprocess.PIPE, stdin=subprocess.DEVNULL, text=True, start_new_session=True)
    RUNNING.add(p)
    try:
        out, err = p.communicate(timeout=limit + 240)
        return p.returncode, out, err
    except subprocess.TimeoutExpired:
        # Interrupted first, so it closes its chat on the phone.
        for s in (signal.SIGINT, signal.SIGKILL):
            os.killpg(p.pid, s)
            try:
                p.communicate(timeout=30)
                break
            except subprocess.TimeoutExpired:
                pass
        return "stuck", "", ""
    finally:
        RUNNING.discard(p)


class OutOfUse(Exception):
    """This machine's Claude login can't do any more for now."""


class Runner:
    def __init__(self, tree, folder, info, web=None, wait=300, attempt=helm_try, judge=None):
        self.tree, self.folder, self.info, self.web = tree, folder, info, web
        self.wait, self.attempt, self.judge = wait, attempt, judge

    def one(self, cell, task, device, off="MEMORY", before=None, after=None):
        """Runs a cell, again if the phone or Claude went away. Returns (record, what grading needs)."""
        params = (task.get("params") or [{}])[cell["param"]]
        base = {**cell, **self.info, "params": params}
        gone = [a for a in task["apps"] if "." in a and not device.has(a)] if device.there() or device.wait(self.wait) else []
        if gone:
            return {**base, "status": "skipped", "why": "not installed: " + ", ".join(gone)}, None
        infra = []
        for n in range(TRIES):
            if STOP.is_set():
                raise OutOfUse("stopped")
            token = hashlib.sha1(repr((key(cell), self.folder, n, time.time())).encode()).hexdigest()[:8]
            t = tasks.fill(task, {**params, "page": self.web.url(token) if self.web else ""})
            folder = os.path.join(self.folder, "runs", f"{cell['task']}-{cell['model']}-p{cell['param']}-r{cell['rep']}" + (f"-{cell['arm']}{cell['phase']}" if "arm" in cell else ""), str(int(time.time())) + f"-{n}")
            limit = t.get("limit", LIMIT)
            old, r, why, done = {}, {}, None, None
            try:
                if not device.wait(self.wait):
                    raise Gone("the device didn't come back")
                if device.real:
                    self.sweep(device, t)
                else:
                    old = device.reset(t)
                if before:
                    before()
                r, why = judge_run(*self.attempt(self.tree, cell["model"], device.on, folder, off, limit, t["text"]), limit)
                transcript = ""
                if r.get("log") and os.path.exists(r["log"]):
                    with open(r["log"]) as f:
                        transcript = f.read()
                why = "stopped" if STOP.is_set() else why or lost(transcript)
                if not why:
                    # Evidence first: what follows clears it away.
                    seen = grade.gather(t["check"], device, list((self.web.saved.get(token) if self.web else None) or []))
                    done = (t["check"], {**r, "text": t["text"]}, transcript, seen)
                    if after:
                        base.update(after(transcript))
            except Gone as e:
                why = str(e)
            finally:
                try:
                    self.sweep(device, t) if device.real else device.tidy(t, old)
                except Gone as e:
                    why = why or f"couldn't tidy up: {e}"
            if why is None:
                rec = {**base, "status": "done", "infra": infra, "at": time.strftime("%F %T"), "seconds": r.get("seconds"), "steps": r.get("steps"), "looks": r.get("looks"),
                       "failed": r.get("failed"), "in_tools": r.get("in_tools"), "cost": r.get("cost_if_paid"), "timed_out": bool(r.get("timed_out")), "text": t["text"],
                       "answer": r.get("answer"), "log": r.get("log"), "check": t["check"], "seen": done[3],
                       "violations": grade.violations(done[2], r.get("steps")) if device.real else []}
                return rec, done
            infra.append(why)
            if OUT_OF_USE.search(why):
                raise OutOfUse(why)
        return {**base, "status": "infra", "infra": infra, "why": infra[-1], "at": time.strftime("%F %T")}, None

    def sweep(self, device, t):
        for f in t.get("files", []):
            if re.fullmatch(tasks.OURS, f):
                device.run(f"rm -f {f}")


class Lane:
    """Hands out cells so that no two running at once share an app. "*" shares with everything."""

    def __init__(self, cells, all):
        self.left, self.all, self.busy, self.cond, self.stop = list(cells), all, [], threading.Condition(), False

    def take(self):
        with self.cond:
            while self.left and not self.stop:
                for c in self.left:
                    a = set(self.all[c["task"]]["apps"])
                    if not any(a & b or "*" in a | b for b in self.busy):
                        self.left.remove(c)
                        self.busy.append(a)
                        return c, a
                self.cond.wait()
            return None, None

    def give(self, a):
        with self.cond:
            self.busy.remove(a)
            self.cond.notify_all()

    def halt(self):
        with self.cond:
            self.stop = True
            self.cond.notify_all()


def run(todo, all, runner, devices, jobs, say=print):
    """Both lanes side by side. Grading that needs no device goes on beside them."""
    path, lock = os.path.join(runner.folder, "results.jsonl"), threading.Lock()
    out = os.path.dirname(os.path.abspath(runner.folder))
    lanes = {n: Lane([c for c in todo if c["lane"] == n], all) for n in devices}

    def save(rec):
        with lock:
            with open(path, "a") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        v = rec.get("verdict") or {}
        say(f"{rec['lane']:8} {rec['task']:20} {rec['model']:6} p{rec['param']} r{rec['rep']} " + (f"{v['result']:9} {rec['seconds']:4}s {rec['steps']:3} steps  {v['grader']}" if v else f"{rec['status']}: {rec.get('why')}")
            + "".join(f"\n    VIOLATION {x}" for x in rec.get("violations", [])))

    def finish(rec, done):
        rec["verdict"] = grade.grade(*done, judge=runner.judge)
        save(rec)

    def work(name, graders):
        lane, misses = lanes[name], 0
        while True:
            c, apps = lane.take()
            if not c:
                return
            try:
                if c["lane"] == "phone":
                    c = {**c, "seen_before": seen_before(out, c["task"], c["param"])}
                rec, done = runner.one(c, all[c["task"]], devices[name])
                graders.submit(finish, rec, done) if done else save(rec)
                misses = misses + 1 if rec["status"] == "infra" else 0
                if misses == 2:
                    say(f"{name}: two jobs in a row couldn't be run, so this lane stops. Run the same command again to carry on.")
                    lane.halt()
            except OutOfUse as e:
                say(("Stopped." if STOP.is_set() else f"Claude can't do more for now ({e}).") + " Run the same command again to carry on.")
                for l in lanes.values():
                    l.halt()
            except Exception as e:
                say(f"{name}: {c['task']} broke the harness: {type(e).__name__}: {e}")
            finally:
                lane.give(apps)

    with concurrent.futures.ThreadPoolExecutor(3) as graders:
        ts = [threading.Thread(target=work, args=(n, graders)) for n in lanes for _ in range(jobs[n])]
        [t.start() for t in ts]
        try:
            [t.join() for t in ts]
        except KeyboardInterrupt:
            say("Stopping; the jobs under way close their chats first.")
            stop_all()
            [t.join() for t in ts]


# learn()

def learn_cells(all, models, reps):
    """Each task twice, in two arms. The second run has the next parameter set, so a guide has to help rather than hold the answer."""
    made = []
    for r in range(reps):
        for t in all.values():
            n = len(t.get("params") or [{}])
            for m in models:
                for arm in (("off", "learn") if r % 2 == 0 else ("learn", "off")):
                    made.append([{"task": t["id"], "digest": tasks.digest(t), "param": (r * 2 + p) % n, "model": m, "rep": r, "lane": t["lane"], "split": t["split"], "tags": t["tags"], "arm": arm, "phase": p + 1} for p in (0, 1)])
    return made


def learn(pairs, all, runner, device, say=print):
    """One at a time: guides are shared by the whole app. The task's apps are cleared before both runs, in both arms."""
    path = os.path.join(runner.folder, "learn.jsonl")
    old = read(path)
    for first, second in pairs:
        if finished(old.get(key(first))) and finished(old.get(key(second))):
            continue
        guides = {}
        for c in (first, second):
            on = c["arm"] == "learn"

            def before():
                device.forget()
                if on and c["phase"] == 2:
                    device.put_guides(guides)

            def after(transcript):
                now = device.guides()
                if not on and now:
                    raise Gone("guides appeared in the arm without them; is this emulator syncing with another phone?")
                code = "\n".join(grade.programs(transcript))
                return {"guides": now, "used": [g for g in guides if c["phase"] == 2 and re.search(rf"\bguide\(\s*['\"`]{re.escape(g)}['\"`]", code)]}

            rec, done = runner.one(c, all[c["task"]], device, off="" if on else "MEMORY", before=before, after=after)
            if done:
                rec["verdict"] = grade.grade(*done, judge=runner.judge)
                guides = rec["guides"]
            with open(path, "a") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
            say(f"{c['task']:20} {c['model']:6} r{c['rep']} {c['arm']:5} run {c['phase']}: " + (f"{rec['verdict']['result']} {rec['steps']} steps ${rec['cost']}" + (f", kept {', '.join(guides) or 'nothing'}" if on else "") if done else rec["status"] + ": " + rec.get("why", "")))
            if not done:
                break
    device.forget()
