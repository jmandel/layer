"""Scoreboards in markdown: two builds side by side, and what learning was worth."""
import math
from statistics import median


def sign(better, worse):
    """How likely a split at least this uneven is if nothing changed (two-sided sign test)."""
    n, k = better + worse, max(better, worse)
    return 1.0 if n == 0 else min(1.0, 2 * sum(math.comb(n, i) for i in range(k, n + 1)) / 2 ** n)


def pair(a, b):
    """Cells both builds finished, matched on task, wording, parameters, model and repetition."""
    both = sorted(k for k in a.keys() & b.keys() if a[k]["status"] == b[k]["status"] == "done")
    return [(a[k], b[k]) for k in both]


def result(r):
    return r["verdict"]["result"]


def num(x):
    return "-" if x is None else f"{x:.3f}".rstrip("0").rstrip(".") if isinstance(x, float) else str(x)


def mid(pairs, field):
    vals = [(a.get(field), b.get(field)) for a, b in pairs]
    vals = [(x, y) for x, y in vals if x is not None and y is not None]
    return f"{num(median(x for x, _ in vals))} → {num(median(y for _, y in vals))}" if vals else "-"


def row(name, pairs):
    n = len(pairs)
    known = [(a, b) for a, b in pairs if "cant-tell" not in (result(a), result(b))]
    good = [(a, b) for a, b in known if result(a) == result(b) == "pass"]
    p = [sum(result(r) == "pass" for r in side) for side in zip(*known)] if known else [0, 0]
    return f"| {name} | {n} | {p[0]}/{len(known)} → {p[1]}/{len(known)} | {n - len(known)} | {len(good)} | " + " | ".join(mid(good, f) for f in ("seconds", "steps", "looks", "failed", "cost")) + " |"


def verdict_on(pairs):
    """What the numbers can and can't bear, in words."""
    known = [(a, b) for a, b in pairs if "cant-tell" not in (result(a), result(b))]
    up = sum(result(a) == "fail" and result(b) == "pass" for a, b in known)
    down = sum(result(a) == "pass" and result(b) == "fail" for a, b in known)
    p = sign(up, down)
    out = []
    if up + down < 6:
        out.append(f"- Pass rate: {up} better, {down} worse. **Too few changed to conclude anything**: with under 6 changes, even all one way could be chance.")
    else:
        out.append(f"- Pass rate: {up} better, {down} worse, p = {p:.2f}: " + ("a real difference is likely." if p < 0.05 else "**could be chance**."))
    good = [(a, b) for a, b in known if result(a) == result(b) == "pass"]
    for f, name in (("seconds", "Time"), ("steps", "Steps"), ("cost", "Cost")):
        diffs = [b[f] - a[f] for a, b in good if a.get(f) is not None and b.get(f) is not None]
        less, more = sum(d < 0 for d in diffs), sum(d > 0 for d in diffs)
        p = sign(less, more)
        out.append(f"- {name}: lower in {less}, higher in {more} of {len(diffs)} pairs that both passed" + (". **Too few to conclude anything**." if less + more < 6 else f", p = {p:.2f}: " + ("a real difference is likely." if p < 0.05 else "**could be chance**.")))
    tasks = len({a["task"] for a, _ in known})
    out.append(f"- {len(known)} graded pairs over {tasks} tasks. Repetitions of one task aren't independent, so the real uncertainty is larger than p says." + (" **Under 10 tasks: this describes those tasks, not Helm.**" if tasks < 10 else ""))
    return out


def compare(name_a, a, name_b, b, show_heldout=False):
    pairs = pair(a, b)
    out = [f"# {name_a} → {name_b}", ""]
    for n, side in ((name_a, a), (name_b, b)):
        s = [r["status"] for r in side.values()]
        tries = sum(len(r.get("infra") or []) for r in side.values())
        info = next(iter(side.values()), {})
        out.append(f"- {n}: {s.count('done')} runs finished, {s.count('infra')} never got a fair try, {s.count('skipped')} skipped; {tries} tries lost to the phone or Claude. Commit {info.get('sha')}{', dirty' if info.get('dirty') else ''}, HelmServer {info.get('version')}.")
    apps = [{str(sorted((r.get("apks") or {}).items())) for r in side.values()} for side in (a, b)]
    if apps[0] and apps[0] == apps[1] != {"[]"}:
        out.append("- **The same Helm app was installed for both.** Any difference is chance, helm-try or the harness.")
    alone = sum(r["status"] == "done" for s in (a, b) for r in s.values()) - 2 * len(pairs)
    out.append(f"- {len(pairs)} pairs compared; {alone} finished runs have no partner (not run in the other build, or the task was edited since) and are left out.")
    phone = [(x, y) for x, y in pairs if x["lane"] == "phone"]
    if phone:
        out.append(f"- On the phone, apps may still have shown an earlier run's work in {sum(x.get('seen_before', 0) > 0 for x, _ in phone)} runs of {name_a} and {sum(y.get('seen_before', 0) > 0 for _, y in phone)} of {name_b}, of {len(phone)} each. That favours whichever has more.")
    if not pairs:
        return "\n".join(out + ["", "**Nothing to compare.**"])
    head = ["| | pairs | passed | can't tell | both passed | seconds | steps | pictures | failed calls | cost if paid, $ |", "|---|---|---|---|---|---|---|---|---|---|"]
    out += ["", "Passed counts pairs where both could be graded. The medians after it are over pairs where both passed.", "", *head, row("**all**", pairs)]
    for title, of in (("model", lambda r: [r["model"]]), ("split", lambda r: [r["split"]]), ("lane", lambda r: [r["lane"]]), ("tag", lambda r: r["tags"])):
        for v in sorted({v for x, _ in pairs for v in of(x)}):
            out.append(row(f"{title}: {v}", [p for p in pairs if v in of(p[0])]))
    out += ["", "## What can be concluded", "", *verdict_on(pairs), "", "## Flipped", ""]
    flips = [(x, y) for x, y in pairs if result(x) != result(y)]
    for x, y in flips:
        hidden = y["split"] == "heldout" and not show_heldout
        worst = y if result(y) != "pass" else x
        why = "reason withheld, held out" if hidden else f"{worst['verdict']['grader']}: {worst['verdict']['reason'][:200]}"
        out.append(f"- {x['task']} ({x['split']}), {x['model']}, parameters {x['param']}, repetition {x['rep']}: {result(x)} → {result(y)}. {why}".replace("\n", " "))
    out += [] if flips else ["None."]
    bad = [(n, r, v) for n, s in ((name_a, a), (name_b, b)) for r in s.values() for v in r.get("violations") or []]
    out += ["", "## Side effects on the owner's phone", ""] + ([f"- {n}, {r['task']}, {r['model']}: {v}" for n, r, v in bad] or ["None seen."])
    return "\n".join(out)


def learned(name, runs):
    """Change from a first to a second run, with learning and without it. Only the difference between those is learn()'s doing."""
    arms = {}
    for r in runs.values():
        if r["status"] == "done":
            arms.setdefault((r["task"], r["digest"], r["model"], r["rep"]), {}).setdefault(r["arm"], {})[r["phase"]] = r
    full = {k: v for k, v in sorted(arms.items()) if all(len(v.get(a, {})) == 2 for a in ("learn", "off"))}
    kept = sum(bool(v["learn"][1].get("guides")) for v in full.values())
    used = sum(bool(v["learn"][2].get("used")) for v in full.values())
    out = [f"# learn() on {name}", "", f"{len(full)} complete sets of four runs. The first run kept a guide in {kept}, and the second opened it in {used}.", "",
           "| task | model | rep | results (off, learn) | steps, off | steps, learn | cost, off | cost, learn | guide |", "|---|---|---|---|---|---|---|---|---|"]
    gain = {"steps": [], "cost": []}
    for (task, _, model, rep), v in full.items():
        cell = lambda a, f: f"{num(v[a][1].get(f))} → {num(v[a][2].get(f))}"
        res = ", ".join(result(v[a][1]) + "→" + result(v[a][2]) for a in ("off", "learn"))
        guide = "used" if v["learn"][2].get("used") else "kept, not opened" if v["learn"][1].get("guides") else "none"
        out.append(f"| {task} | {model} | {rep} | {res} | {cell('off', 'steps')} | {cell('learn', 'steps')} | {cell('off', 'cost')} | {cell('learn', 'cost')} | {guide} |")
        if all(result(v[a][p]) == "pass" for a in v for p in (1, 2)):
            for f in gain:
                gain[f].append((v["off"][2][f] - v["off"][1][f], v["learn"][2][f] - v["learn"][1][f]))
    out += [""]
    for f, g in gain.items():
        if g:
            d = [l - o for o, l in g]
            less, more = sum(x < 0 for x in d), sum(x > 0 for x in d)
            out.append(f"- {f.title()}: a repeat changed by a median of {num(float(median(o for o, _ in g)))} without learning and {num(float(median(l for _, l in g)))} with it. Learning did better in {less} and worse in {more} of {len(g)} sets where all four passed. " + ("**Too few to conclude anything.**" if less + more < 6 else f"p = {sign(less, more):.2f}."))
    if not gain["steps"]:
        out.append("**No set had all four runs pass, so there's nothing to conclude.**")
    return "\n".join(out)
