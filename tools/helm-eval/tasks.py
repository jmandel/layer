"""Tasks: one JSON file each in tasks/, checked as they load, and filled in with a parameter set."""
import glob, hashlib, json, os, re

HERE = os.path.dirname(os.path.abspath(__file__))
# The owner's own browser, and the one they sign in for Helm.
SIGNED_IN = {"com.android.chrome", "com.chrome.canary"}
KINDS = {"state", "screen", "saved", "answer", "program", "fact", "judge"}
FIELDS = {"id", "text", "lane", "apps", "tags", "split", "params", "setup", "teardown", "restore", "files", "check", "limit"}
OURS = r"/sdcard/Download/helm-eval-[\w.-]+"
# All a check may run on the owner's phone: reading a file the job was told to make.
READS = re.compile(rf"(cat|head -c \d+|stat -c %s) {OURS}")


def problems(t):
    """What's wrong with a task, as a list."""
    bad = [f"no {k}" for k in ("id", "text", "lane", "apps", "tags", "split", "check") if not t.get(k)]
    if bad:
        return bad
    bad += [f"unknown field {k}" for k in t if k not in FIELDS]
    if t["lane"] not in ("phone", "emulator"):
        bad.append("lane is phone or emulator")
    if t["split"] not in ("dev", "heldout"):
        bad.append("split is dev or heldout")
    for c in t["check"]:
        if len(KINDS & set(c)) != 1:
            bad.append(f"a check needs exactly one of {sorted(KINDS)}: {c}")
    if t["lane"] == "phone":
        if SIGNED_IN & set(t["apps"]):
            bad.append("phone tasks never use a browser with the owner's sign-ins; use com.kiwibrowser.browser")
        if "{page}" in json.dumps(t) or "10.0.2.2" in json.dumps(t):
            bad.append("local pages are for the emulator only")
        for k in ("setup", "teardown", "restore"):
            if t.get(k):
                bad.append(f"no {k} on the owner's phone")
        if any("screen" in c for c in t["check"]):
            bad.append("no screen checks on the owner's phone")
        for p in t.get("params") or [{}]:
            for c in fill(t, p)["check"]:
                if "state" in c and not READS.fullmatch(c["state"]):
                    bad.append(f"not a read of a helm-eval file: {c['state']}")
            for f in fill(t, p).get("files", []):
                if not re.fullmatch(OURS, f):
                    bad.append(f"files the phone may be left with are named helm-eval-*: {f}")
    elif t.get("files"):
        bad.append("files is for the phone; use teardown")
    return bad


def digest(t):
    """Changes with what a task asks or how it's graded, so results from before an edit aren't mixed with those after."""
    said = json.dumps({k: t.get(k) for k in sorted(FIELDS - {"tags", "split"})}, sort_keys=True)
    if "{page}" in said:
        with open(os.path.join(HERE, "pages.py")) as f:
            said += f.read()
    return hashlib.sha1(said.encode()).hexdigest()[:8]


def load(where=None):
    all = {}
    for f in sorted(glob.glob(os.path.join(where or os.path.join(HERE, "tasks"), "*.json"))):
        with open(f) as h:
            t = json.load(h)
        bad = problems(t)
        if t.get("id") != os.path.basename(f)[:-5]:
            bad.append("id isn't the file's name")
        if bad:
            raise SystemExit(f"{f}: " + "; ".join(bad))
        all[t["id"]] = t
    return all


def fill(v, values):
    """Puts {name} in place, everywhere in a task. Other braces are left alone."""
    if isinstance(v, str):
        for k, x in values.items():
            if v == "{" + k + "}":
                return x
            v = v.replace("{" + k + "}", str(x))
        return v
    if isinstance(v, list):
        return [fill(x, values) for x in v]
    if isinstance(v, dict):
        return {k: fill(x, values) for k, x in v.items() if k != "params"}
    return v
