import re, subprocess, time, sys
import os
SER = (sys.argv[1] if len(sys.argv)>1 else os.environ.get("ANDROID_SERIAL",""))
def sh(cmd): return subprocess.run(['adb','-s',SER,'shell',cmd], capture_output=True, text=True, stdin=subprocess.DEVNULL).stdout
def dump():
    out = sh('rm -f /sdcard/uidump.xml; uiautomator dump /sdcard/uidump.xml >/dev/null 2>&1; cat /sdcard/uidump.xml 2>/dev/null')
    nodes = []
    for m in re.finditer(r'<node[^>]*>', out):
        n = m.group(0)
        t = re.search(r' text="([^"]*)"', n); b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        c = re.search(r'class="([^"]*)"', n)
        if t and b and t.group(1) and 'TextView' in (c.group(1) if c else ''):
            import html
            y = (int(b.group(2))+int(b.group(4)))//2
            nodes.append((y, html.unescape(t.group(1))))
    return sorted(nodes)
HEADERS = {'Current','Not started Yet','Completed'}
DUR = re.compile(r'^\d+:\d\d(:\d\d)?$')
PCT = re.compile(r'^\d+%$')
# scroll to top
for _ in range(10): sh('input swipe 540 700 540 1900 200')
time.sleep(1)
section = None
books = {}   # title -> (section, dur, pct)
order = []
stale = 0
for it in range(30):
    nodes = dump()
    if not nodes: continue
    # walk in y order; headers switch section. Sticky header is the first node if it's a header at top.
    new = 0
    i = 0
    cur = None
    # determine sticky: any header present sets section when passed
    for idx,(y,txt) in enumerate(nodes):
        if txt in HEADERS:
            cur = txt; section = txt; continue
        if DUR.match(txt):
            # find title: nearest text above within 80px that's not header/dur/pct
            title=None; author=None
            for (y2,t2) in reversed(nodes[:idx]):
                if y-100 < y2 < y and not DUR.match(t2) and not PCT.match(t2) and t2 not in HEADERS:
                    title=t2; break
            pct=None
            for (y3,t3) in nodes[idx:]:
                if abs(y3-y)<30 and PCT.match(t3): pct=t3; break
            sec = cur if cur else section
            if title and title not in books:
                books[title]=(sec, txt, pct); order.append(title); new+=1
            elif title and books[title][0] is None and sec:
                books[title]=(sec, books[title][1], books[title][2])
    stale = stale+1 if new==0 else 0
    if stale>=3: break
    sh('input swipe 540 1750 540 950 300')  # small scroll keeps overlap
    time.sleep(0.8)
for t in order:
    s,d,p = books[t]
    print(f"{s or '?'}|{t}|{d}|{p or ''}")
