import re, subprocess, sys
raw = subprocess.run(['adb','shell','dumpsys activity top'], capture_output=True, text=True, stdin=subprocess.DEVNULL).stdout
lines = raw.splitlines()
try: start = next(i for i,l in enumerate(lines) if 'View Hierarchy' in l)
except StopIteration: print('no view hierarchy found'); sys.exit(1)
pat = re.compile(r'^(\s*)([\w.$]+)\{(\S+) (\S+) (\S+) (-?\d+),(-?\d+)-(-?\d+),(-?\d+)(?: #\w+)?(?: (\S+))?')
stack = []  # (indent, absx, absy)
for l in lines[start+1:]:
    if not l.strip(): continue
    m = pat.match(l)
    if not m:
        if not l.startswith(' '): break
        continue
    ind = len(m.group(1)); cls = m.group(2).split('.')[-1]
    x1,y1,x2,y2 = int(m.group(6)),int(m.group(7)),int(m.group(8)),int(m.group(9))
    rid = m.group(10) or ''
    while stack and stack[-1][0] >= ind: stack.pop()
    ox = stack[-1][1] if stack else 0; oy = stack[-1][2] if stack else 0
    ax1,ay1,ax2,ay2 = x1+ox, y1+oy, x2+ox, y2+oy
    stack.append((ind, ax1, ay1))
    flags = m.group(4)
    vis = m.group(4)[0] if m.group(4) else '?'
    if rid or 'Button' in cls or 'Text' in cls or 'Menu' in cls:
        print(f'({(ax1+ax2)//2},{(ay1+ay2)//2}) [{ax1},{ay1}-{ax2},{ay2}] {vis} {cls} {rid}')
