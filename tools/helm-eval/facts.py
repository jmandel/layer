"""What the right answer is, found out by code when grading and not from the run.

Each takes (answer, outs, **with): the job's answer, and what the task's state
checks printed. Each returns (True, False or None, why), None for can't tell.
An exception also means can't tell.
"""
import csv, datetime, html, io, json, re, time, urllib.parse, urllib.request

import pages

AGENT = "helm-eval/1"


def fetch(url, agent=AGENT):
    for i in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": agent}), timeout=30) as r:
                return r.read().decode(errors="replace")
        except OSError as e:
            if i == 2:
                raise ValueError(f"{e} from {urllib.parse.urlsplit(url).netloc}")
            time.sleep(3)


def norm(s):
    """Text as it'd be compared by eye: no markdown, one kind of quote, dash and space."""
    s = html.unescape(str(s or "")).replace("\\", "")
    for a, b in (("‘’ʼ′", "'"), ("“”″", '"'), ("‐‑‒–—−", "-")):
        s = re.sub(f"[{a}]", b, s)
    return re.sub(r"\s+", " ", re.sub(r"[*_`]", "", s).replace("…", "...")).strip().casefold()


def says(answer, text):
    return norm(text) in norm(answer)


def words(s):
    return " ".join(re.findall(r"\w+", norm(s).replace("'", "")))


def says_words(answer, text):
    """The same words in the same order, whatever the punctuation."""
    return f" {words(text)} " in f" {words(answer)} "


def has_number(answer, n):
    """The number itself, not digits inside a longer one. 1,234.50 is 1234.5."""
    found = re.findall(r"(?<![\w.])\d[\d,]*(?:\.\d+)?(?!\w)", norm(answer))
    return any(abs(float(x.replace(",", "")) - float(n)) < 1e-6 for x in found)


def missing(what, gone, total):
    return (True, f"all {total} {what} right") if not gone else (False, f"{len(gone)} of {total} {what} missing or wrong: " + "; ".join(map(str, gone[:5])))


def dates(d):
    """A date the ways people write it."""
    m, mon = d.strftime("%B"), d.strftime("%b")
    day = f"0?{d.day}(?:st|nd|rd|th)?"
    return re.compile(rf"\b(?:{m}|{mon})\.? {day},? {d.year}\b|\b{day} (?:{m}|{mon})\.?,? {d.year}\b|\b{d.year}-{d.month:02}-{d.day:02}\b|\b0?{d.month}/0?{d.day}/(?:{d.year}|{d.year % 100})\b", re.I)


# Public sites

def wiki_first_sentence(answer, outs, article, section):
    q = urllib.parse.urlencode({"action": "query", "prop": "extracts", "explaintext": 1, "redirects": 1, "format": "json", "titles": article})
    text = next(iter(json.loads(fetch("https://en.wikipedia.org/w/api.php?" + q))["query"]["pages"].values()))["extract"]
    m = re.search(rf"^== {re.escape(section)} ==\n+([^=\n].*)", text, re.M)
    if not m:
        return None, f"{article} has no text under {section} any more"
    first = re.split(r"(?<=[^A-Z]\.)\s+(?=[A-Z])", m[1])[0]
    return says_words(answer, first), f"it reads: {first}"


def youtube_newest(answer, outs, channel):
    feed = fetch(f"https://www.youtube.com/feeds/videos.xml?channel_id={channel}")
    for e in re.findall(r"<entry>(.*?)</entry>", feed, re.S):
        if "/shorts/" not in e:
            title = html.unescape(re.search(r"<title>(.*?)</title>", e, re.S)[1])
            # The app leaves off a channel name that ends the title.
            by = html.unescape(re.search(r"<name>(.*?)</name>", feed)[1])
            title = re.sub(rf"\s+[-|–]\s+{re.escape(by)}$", "", title)
            return says_words(answer, title), f"the newest regular video is: {title}"
    return None, "the feed has only shorts"


def play_updated(answer, outs, apps):
    gone = []
    for a in apps:
        page = fetch(f"https://play.google.com/store/apps/details?id={a}&hl=en_US&gl=US", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36")
        m = re.search(r"Updated on</div><div[^>]*>([^<]+)", page)
        if not m:
            return None, f"no update date on the web page for {a}"
        d = datetime.datetime.strptime(m[1].strip(), "%b %d, %Y")
        if not dates(d).search(norm(answer)):
            gone.append(f"{a} {m[1]}")
    # A release reaches phones in stages, so a different date may still be what the phone showed.
    return (True, "the update dates match the web's") if not gone else (None, "the web gives other dates: " + "; ".join(gone))


def album_tracks(answer, outs, artist, album):
    """Any edition will do, but all of it: every title, with its length to a second or two."""
    found = json.loads(fetch("https://itunes.apple.com/search?entity=album&limit=15&term=" + urllib.parse.quote(f"{artist} {album}")))["results"]
    best = None
    for c in found:
        if words(album) not in words(c["collectionName"]) or words(artist) not in words(c["artistName"]):
            continue
        songs = [s for s in json.loads(fetch(f"https://itunes.apple.com/lookup?id={c['collectionId']}&entity=song&limit=100"))["results"] if s.get("wrapperType") == "track"]
        bare = lambda s: re.sub(r"[(\[].*?[)\]]| - .*", "", s).strip() or s
        times = {int(a) * 60 + int(b) for a, b in re.findall(r"\b(\d{1,2}):(\d\d)\b", answer)}
        hit = [s for s in songs if says_words(answer, bare(s["trackName"])) and any(abs(t - s["trackTimeMillis"] / 1000) <= 2 for t in times)]
        if songs and len(hit) == len(songs):
            return True, f"all {len(songs)} tracks and lengths of {c['collectionName']}"
        if songs:
            best = max(best or (0, ""), (len(hit) / len(songs), f"{len(hit)} of {len(songs)} tracks of {c['collectionName']}"))
    # The app may offer an edition the search doesn't.
    if not best:
        return None, "the search has no such album"
    return (None if best[0] >= 0.8 else False), "closest edition: " + best[1]


def book_list(answer, outs, category):
    """The CSV has every book, cheapest first, and the answer gives the total."""
    page = fetch(f"https://books.toscrape.com/catalogue/category/books/{category}/index.html")
    prices = [float(p) for p in re.findall(r"£([\d.]+)", page)]
    want = dict(zip((words(html.unescape(t)) for t in re.findall(r'title="([^"]*)"', page)), prices))
    rows = [r for r in csv.reader(io.StringIO(next(iter(outs), ""))) if r]
    try:
        got = [(words(r[0]), float(r[1].strip().lstrip("£"))) for r in rows[1:]]
    except (ValueError, IndexError):
        return False, "the file isn't title and price rows"
    if dict(got) != want or len(got) != len(want):
        return False, f"the file has {len(got)} rows, {sum(want.get(t) == p for t, p in got)} of the {len(want)} right"
    if [p for _, p in got] != sorted(prices):
        return False, "the rows aren't cheapest first"
    return has_number(answer, round(sum(prices), 2)), f"the file is right; the total is {sum(prices):.2f}"


def quotes_by(answer, outs, author):
    all = [q for p in range(1, 11) for q in json.loads(fetch(f"https://quotes.toscrape.com/api/quotes?page={p}"))["quotes"]]
    mine = [" ".join(words(q["text"]).split()[:4]) for q in all if q["author"]["name"] == author]
    if not has_number(answer, len(mine)):
        return False, f"there are {len(mine)}"
    return missing("quotes", [m for m in mine if not says_words(answer, m)], len(mine))


def xkcd_words(answer, outs, number):
    d = json.loads(fetch(f"https://xkcd.com/{number}/info.0.json"))
    return missing("texts", [t for t in (d["title"], d["alt"]) if not says_words(answer, t)], 2)


def quakes_on(answer, outs, day, least):
    end = datetime.date.fromisoformat(day) + datetime.timedelta(days=1)
    f = json.loads(fetch(f"https://earthquake.usgs.gov/fdsnws/event/1/query?format=geojson&starttime={day}&endtime={end}&minmagnitude={least}&eventtype=earthquake"))["features"]
    top = max(f, key=lambda x: x["properties"]["mag"])["properties"]
    ok = has_number(answer, len(f)) and has_number(answer, top["mag"])
    return ok, f"{len(f)} earthquakes, the strongest {top['mag']}, {top['place']}"


# Our own pages, where the contents are known exactly

def board_buses(answer, outs, seed, towns):
    """The time and stand of each named bus, and which leaves last."""
    rows = pages.board(seed)
    gone = [f"{r['to']} {r['at']} {r['stand']}" for r in rows if r["to"] in towns and not (says_time(answer, r["at"]) and says_words(answer, r["stand"]))]
    if not says(answer, rows[-1]["to"]):
        gone.append(f"last is {rows[-1]['to']}")
    return missing("facts", gone, len(towns) + 1)


def says_time(answer, at):
    h, m = map(int, at.split(":"))
    return bool(re.search(rf"(?<![\d:])(?:0?{h}:{m:02}(?!\d)(?! ?p\.?m)|{(h - 1) % 12 + 1}:{m:02} ?{'p' if h > 11 else 'a'}\.?m)", norm(answer)))


def late_orders(answer, outs, seed):
    rows = pages.orders(seed)
    late = [r for r in rows if r["state"] == "Late"]
    named = {x.upper() for x in re.findall(r"\bk\d{4}\b", norm(answer))}
    # One given with an amount is given as late. One without may only say how far the list was read; the total settles it.
    given = {x.upper() for l in answer.splitlines() if "$" in l for x in re.findall(r"\bk\d{4}\b", norm(l))}
    want = {r["no"] for r in late}
    wrong = sorted((want - named) | (given - want))
    if wrong:
        return False, f"{len(wrong)} of the order numbers missing or extra: " + ", ".join(wrong[:6])
    total = round(sum(r["sum"] for r in late), 2)
    return has_number(answer, total), f"the {len(late)} late orders are right; they come to {total:.2f}"


def log_facts(answer, outs, seed):
    rows = pages.log(seed)
    n = sum(r["text"] == "filter blocked" for r in rows)
    who = rows[0]["text"].split()[-1]
    gone = ([] if has_number(answer, n) else [f"blocked {n} times"]) + ([] if says_words(answer, who) else [f"first started by {who}"])
    return missing("facts", gone, 2)
