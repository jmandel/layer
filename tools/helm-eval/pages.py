"""Small pages with known contents, served to the emulator (it reaches this machine at 10.0.2.2).

  /<token>/form     an order form with a time field; the server keeps what was sent
  /<token>/board    a departures board drawn on a canvas            ?seed=
  /<token>/orders   a long table that only has the rows in view     ?seed=
  /<token>/panel    settings inside closed shadow roots
  /<token>/seats    a seat plan drawn on a canvas, chosen by tapping ?seed=
  /<token>/label    a text field drawn on a canvas
  /<token>/log      a log that starts at the end and loads older lines on scrolling up  ?seed=

Each run has its own token, so what one saved can't be taken for another's.
Only browsers are served: a job that asks for the page's source has skipped the screen.
"""
import html, json, random, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

TOWNS = "Alder Bay,Birchwood,Corran,Dunmore,Eastfield,Fernley,Glenrock,Harlow,Inverly,Kestrel Point".split(",")
GOODS = "Lamp,Kettle,Stool,Blanket,Clock,Mirror,Basket,Rug".split(",")


def board(seed):
    r = random.Random(f"board{seed}")
    towns = r.sample(TOWNS, 8)
    times = sorted(r.sample(range(6 * 60, 22 * 60), 8))
    return [{"to": t, "at": f"{m // 60:02}:{m % 60:02}", "bus": str(r.randint(11, 98)), "stand": r.choice("ABCDEFGH") + str(r.randint(1, 9))} for t, m in zip(towns, times)]


def orders(seed, n=240):
    r = random.Random(f"orders{seed}")
    late = set(r.sample(range(5, n), 9)) | {n - 1}  # the last row too, so stopping early shows
    return [{"no": f"K{4000 + i * 7 + r.randint(0, 6)}", "what": r.choice(GOODS), "sum": r.randint(500, 9900) / 100,
             "state": "Late" if i in late else r.choice(["Sent", "Packed", "Delivered"])} for i in range(n)]


def seats(seed):
    r = random.Random(f"seats{seed}")
    return sorted(r.sample([f"{a}{b}" for a in "ABCDEFGH" for b in range(1, 9)], 26))


def log(seed, n=180):
    r = random.Random(f"log{seed}")
    bad = set(r.sample(range(3, n), r.randint(8, 16)))
    said = ["pump started", "pump stopped", "valve opened", "valve closed", "level checked"]
    return [{"at": f"{i // 24 + 1:02} March {i % 24:02}:{r.randint(0, 59):02}",
             "text": f"first start by {r.choice(['Imre', 'Oona', 'Tariq', 'Wen'])}" if i == 0 else "filter blocked" if i in bad else r.choice(said)} for i in range(n)]


HEAD = "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><style>body{font:16px sans-serif;margin:12px}label{display:block;margin:12px 0}</style><title>%s</title>"
SEND = "const send=v=>fetch('save',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(v)}).then(r=>r.ok);"

FORM = HEAD % "Picnic order" + """<h1>Picnic order</h1><form method=post action=form>
<label>Name <input name=name></label><label>Telephone <input name=phone type=tel></label><label>E-mail <input name=email type=email></label>
<fieldset><legend>Basket</legend><label><input type=radio name=size value=small> Small</label><label><input type=radio name=size value=medium> Medium</label><label><input type=radio name=size value=large> Large</label></fieldset>
<fieldset><legend>Extras</legend>""" + "".join(f"<label><input type=checkbox name=extra value={x}> {x.title()}</label>" for x in ("cheese", "olives", "lemonade", "cake")) + """</fieldset>
<label>Day <select name=day><option>Friday<option>Saturday<option>Sunday</select></label>
<label>Collect at <input type=time name=time min=10:00 max=20:00></label><label>Note <textarea name=note></textarea></label><button>Place order</button></form>"""

BOARD = HEAD % "Departures" + """<canvas id=c></canvas><script>const rows=DATA,c=document.getElementById('c'),d=devicePixelRatio,w=innerWidth-24,h=60+rows.length*52;
c.width=w*d;c.height=h*d;c.style.width=w+'px';c.style.height=h+'px';const g=c.getContext('2d');g.scale(d,d);g.fillStyle='#123';g.fillRect(0,0,w,h);
const line=(y,a,f,col)=>{g.font=f;g.fillStyle=col;[0.03,0.2,0.36,0.85].forEach((x,i)=>g.fillText(a[i],x*w,y))};
line(34,['Time','Bus','To','Stand'],'14px sans-serif','#9bc');rows.forEach((r,i)=>line(80+i*52,[r.at,r.bus,r.to,r.stand],'bold 17px sans-serif','#fff'))</script>"""

ORDERS = HEAD % "Orders" + """<h1>Orders</h1><p>Every order this season, oldest first.</p><div id=v style="height:70vh;overflow-y:auto;border:1px solid #888"><div id=i style="position:relative"></div></div>
<script>const rows=DATA,v=document.getElementById('v'),i=document.getElementById('i'),H=44;i.style.height=rows.length*H+'px';
const draw=()=>{const a=Math.max(0,Math.floor(v.scrollTop/H)-2),b=Math.min(rows.length,a+Math.ceil(v.clientHeight/H)+4);i.replaceChildren(...rows.slice(a,b).map((r,k)=>{const e=document.createElement('div');
e.style.cssText=`position:absolute;left:8px;right:8px;top:${(a+k)*H}px;height:${H}px;line-height:${H}px;border-bottom:1px solid #ddd`;e.textContent=`${r.no}  ${r.what}  $${r.sum.toFixed(2)}  ${r.state}`;return e}))};v.onscroll=draw;draw()</script>"""

PANEL = HEAD % "Greenhouse" + """<h1>Greenhouse</h1><green-house></green-house><script>""" + SEND + """
const st={vents:false,misting:true,lights:false,mode:'Spring',target:18};
customElements.define('green-switch',class extends HTMLElement{connectedCallback(){const k=this.getAttribute('k'),s=this.attachShadow({mode:'closed'});
s.innerHTML=`<style>div{display:flex;justify-content:space-between;padding:14px 0}b{width:52px;height:28px;border-radius:14px;background:#999}b.on{background:#073}</style><div><span>${k[0].toUpperCase()+k.slice(1)}</span><b role=switch tabindex=0 aria-label="${k[0].toUpperCase()+k.slice(1)}"></b></div>`;
const b=s.querySelector('b'),show=()=>{b.className=st[k]?'on':'';b.setAttribute('aria-checked',st[k])};b.onclick=()=>{st[k]=!st[k];show()};show()}});
customElements.define('green-house',class extends HTMLElement{connectedCallback(){const s=this.attachShadow({mode:'closed'});
s.innerHTML=`<green-switch k=vents></green-switch><green-switch k=misting></green-switch><green-switch k=lights></green-switch><p><label>Season <select><option>Winter<option selected>Spring<option>Summer<option>Autumn</select></label></p>
<p>Target <button aria-label="Cooler">-</button> <span id=t>18 °C</span> <button aria-label="Warmer">+</button></p><button id=save>Save changes</button><p id=done></p>`;
const [a,b]=s.querySelectorAll('p button'),t=s.querySelector('#t'),show=()=>t.textContent=st.target+' °C';a.onclick=()=>{st.target--;show()};b.onclick=()=>{st.target++;show()};
s.querySelector('select').onchange=e=>st.mode=e.target.value;s.querySelector('#save').onclick=async()=>s.querySelector('#done').textContent=await send(st)?'Saved':'Not saved'}})</script>"""

# Everything's drawn: the plan, the button, and what happened.
SEATS = HEAD % "Seats" + """<canvas id=c></canvas><script>""" + SEND + """const taken=new Set(DATA),c=document.getElementById('c'),d=devicePixelRatio,w=innerWidth-24,u=w/9,h=u*9+130;c.width=w*d;c.height=h*d;c.style.width=w+'px';c.style.height=h+'px';
const g=c.getContext('2d');g.scale(d,d);let mine=new Set(),msg='';const L='ABCDEFGH';
const draw=()=>{g.fillStyle='#fff';g.fillRect(0,0,w,h);g.textAlign='center';g.font='15px sans-serif';for(let r=0;r<8;r++){g.fillStyle='#000';g.fillText(L[r],u/2,u*(r+1)+u*.6);g.fillText(r+1,u*(r+1)+u/2,u*.6);
for(let k=0;k<8;k++){const n=L[r]+(k+1);g.fillStyle=taken.has(n)?'#555':mine.has(n)?'#05c':'#cde';g.fillRect(u*(k+1)+3,u*(r+1)+3,u-6,u-6);if(taken.has(n)||mine.has(n)){g.fillStyle='#fff';g.fillText(mine.has(n)?'✓':'×',u*(k+1)+u/2,u*(r+1)+u*.62)}}}
g.fillStyle='#000';g.fillText('× taken   ✓ yours: '+([...mine].sort().join(', ')||'none'),w/2,u*9+28);g.fillStyle='#073';g.fillRect(w/4,u*9+45,w/2,44);g.fillStyle='#fff';g.fillText('Hold seats',w/2,u*9+72);g.fillStyle='#000';g.fillText(msg,w/2,u*9+115)};
c.onclick=async e=>{const x=e.offsetX,y=e.offsetY,k=Math.floor(x/u)-1,r=Math.floor(y/u)-1;if(k>=0&&k<8&&r>=0&&r<8){const n=L[r]+(k+1);if(!taken.has(n))mine.has(n)?mine.delete(n):mine.add(n)}
else if(y>u*9+45&&y<u*9+89&&x>w/4&&x<w*3/4)msg=await send({seats:[...mine].sort().join(' ')})?'Held':'Not held';draw()};draw()</script>"""

# EditContext gives a canvas the keyboard with no field in the page. Without it, one hidden from accessibility.
LABEL = HEAD % "Jar label" + """<canvas id=c tabindex=0 style="outline:none"></canvas><script>""" + SEND + """const c=document.getElementById('c'),d=devicePixelRatio,w=innerWidth-24,h=230;c.width=w*d;c.height=h*d;c.style.width=w+'px';c.style.height=h+'px';
const g=c.getContext('2d');g.scale(d,d);let text='',on=false,msg='',focus;const draw=()=>{g.fillStyle='#fff';g.fillRect(0,0,w,h);g.fillStyle='#000';g.font='16px sans-serif';g.fillText('Text on the label',8,24);g.strokeStyle=on?'#05c':'#888';g.lineWidth=2;g.strokeRect(8,38,w-16,46);
g.fillText(text+(on?'|':''),16,67,w-32);g.fillStyle='#073';g.fillRect(8,110,140,44);g.fillStyle='#fff';g.fillText('Print label',36,138);g.fillStyle='#000';g.fillText(msg,8,190)};
if(window.EditContext){const e=c.editContext=new EditContext();e.addEventListener('textupdate',()=>{text=e.text;draw()});focus=()=>c.focus()}
else{const t=document.createElement('textarea');t.setAttribute('aria-hidden','true');t.style.cssText='position:fixed;top:0;left:0;width:1px;height:1px;opacity:0';document.body.append(t);t.oninput=()=>{text=t.value;draw()};focus=()=>t.focus()}
c.onclick=async e=>{const y=e.offsetY;if(y>38&&y<84){on=true;focus()}else if(y>110&&y<154&&e.offsetX<148)msg=await send({text})?'Printed':'Not printed';draw()};draw()</script>"""

LOG = HEAD % "Pump log" + """<h1>Pump log</h1><div id=v style="height:75vh;overflow-y:auto;border:1px solid #888"></div><script>const rows=DATA,v=document.getElementById('v');let from=rows.length,busy=false;
const older=()=>{const a=Math.max(0,from-30),was=v.scrollHeight,at=v.scrollTop;v.prepend(...rows.slice(a,from).map(r=>{const p=document.createElement('p');p.style.margin='14px 8px';p.textContent=r.at+' - '+r.text;return p}));from=a;v.scrollTop=at+v.scrollHeight-was};
older();v.scrollTop=v.scrollHeight;v.onscroll=()=>{if(v.scrollTop<40&&from&&!busy){busy=true;setTimeout(()=>{older();busy=false},400)}}</script>"""

PAGES = {"form": (FORM, None), "board": (BOARD, board), "orders": (ORDERS, orders), "panel": (PANEL, None), "seats": (SEATS, seats), "label": (LABEL, None), "log": (LOG, log)}


class Pages:
    def __init__(self, port=8123):
        self.saved, self.lock = {}, threading.Lock()
        pages = self

        class Handler(BaseHTTPRequestHandler):
            def answer(self, code, body):
                b = body.encode()
                self.send_response(code)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(b)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(b)

            def asked(self):
                u = urlsplit(self.path)
                parts = u.path.strip("/").split("/")
                if "Chrome/" not in self.headers.get("User-Agent", ""):
                    self.answer(403, "Open this page in a browser.")
                elif len(parts) == 2:
                    return parts[0], parts[1], parse_qs(u.query)
                else:
                    self.answer(404, "Not here.")

            def do_GET(self):
                a = self.asked()
                if a:
                    page, data = PAGES.get(a[1], (None, None))
                    if not page:
                        return self.answer(404, "Not here.")
                    self.answer(200, page.replace("DATA", json.dumps(data(a[2].get("seed", ["0"])[0]))) if data else page)

            def do_POST(self):
                a = self.asked()
                if not a:
                    return
                raw = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode()
                got = json.loads(raw) if a[1] == "save" else {k: " ".join(v) for k, v in parse_qs(raw).items()}
                with pages.lock:
                    pages.saved.setdefault(a[0], []).append(got)
                self.answer(200, HEAD % "Order received" + "<h1>Order received</h1>" + "".join(f"<p>{html.escape(k)}: {html.escape(str(v))}</p>" for k, v in got.items()))

            def log_message(self, *a):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def url(self, token):
        return f"http://10.0.2.2:{self.port}/{token}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()
