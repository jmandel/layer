import re, subprocess, sys
out = subprocess.run(['adb','shell','rm -f /sdcard/uidump.xml; uiautomator dump /sdcard/uidump.xml >/dev/null 2>&1; cat /sdcard/uidump.xml 2>/dev/null || echo DUMP_FAILED'], capture_output=True, text=True, stdin=subprocess.DEVNULL).stdout
import sys
if 'DUMP_FAILED' in out or '<node' not in out: print('DUMP_FAILED'); sys.exit(2)
for m in re.finditer(r'<node[^>]*>', out):
    n = m.group(0)
    def a(k):
        r = re.search(k+r'="([^"]*)"', n); return r.group(1) if r else ''
    text, desc, rid, cls = a('text'), a('content-desc'), a(' resource-id'), a('class')
    clickable, checked, scroll = a('clickable'), a('checked'), a('scrollable')
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
    if not b: continue
    x1,y1,x2,y2 = map(int, b.groups())
    cx, cy = (x1+x2)//2, (y1+y2)//2
    if text or desc or clickable=='true' or scroll=='true':
        bits = [f'({cx},{cy})', cls.split('.')[-1]]
        if text: bits.append(f'text={text!r}')
        if desc: bits.append(f'desc={desc!r}')
        if rid: bits.append(f'id={rid.split("/")[-1]}')
        if clickable=='true': bits.append('CLICK')
        if scroll=='true': bits.append('SCROLL')
        if checked=='true': bits.append('CHECKED')
        print(' '.join(bits))
