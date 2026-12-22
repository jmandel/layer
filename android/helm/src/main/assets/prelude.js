// What the agent's programs can call. Loaded once into each chat's session.
globalThis.keep = {};
const _str = v => {
  if (typeof v === 'string') return v;
  if (v instanceof Error) return String(v);
  const s = JSON.stringify(v) ?? String(v);
  return s.length < 200 ? s : Array.isArray(v) ? v.map(_str).join('\n') : JSON.stringify(v, null, 1);
};
const _op = (what, a = {}) => {
  const r = _call(what, JSON.stringify(a));
  if (r.startsWith('\u0000')) throw new Error(r.slice(1));
  return r;
};
const print = (...a) => { _print(a.map(_str).join(' ')); };
globalThis.console = { log: print, info: print, warn: print, error: print };
const sleep = s => _nap(Math.round(s * 1000));

const sh = c => Array.isArray(c) ? JSON.parse(_op('shs', { commands: c.map(String) })) : _op('sh', { command: String(c) });
const read = path => _op('read', { path });
const write = (path, text) => { _op('write', { path, text: _str(text) }); };
const http = (url, more = {}) => _op('http', { url, ...more, body: more.body == null ? undefined : _str(more.body) });
const apps = (query = '') => _op('apps', { query });
const guide = name => _op('guide', { name });
const learn = (name, text) => { _op('learn', { name, text }); };
const note = text => { _op('note', { text }); };
const linux = (command, seconds = 60) => _op('linux', { command, seconds });
const copy = (from, to) => { _op('copy', { from, to }); };
const look = (path, page = 1) => { _op('lookAt', { path, page }); };

const ui = (() => {
  const clean = s => String(s ?? '').replace(/\s+/g, ' ').trim();
  const low = s => clean(s).toLowerCase();

  // One element: what the app says about it, and what can be done with it.
  class El {
    constructor(d) { Object.assign(this, d); this.kids = []; }
    get label() { return clean(this.name || this.text || this.desc || this.more || this.drawn || this.hint); }
    get all() { return this.kids.flatMap(k => [k, ...k.all]); }
    get words() {
      const own = clean(this.text || this.desc || this.more || this.drawn);
      const inside = this.kids.map(k => k.words).filter(w => w && !own.includes(w));
      return [own, ...inside].filter(Boolean).join(' · ');
    }
    get usable() { return !!(this.can || this.edit || 'checked' in this); }
    do(action, arg = '') { return _op('act', { ref: this.ref, action, arg: String(arg) }); }
    tap() { this.do('tap'); }
    hold() { this.do('hold'); }
    type(text, enter = false) { this.do(enter ? 'enter' : 'type', text); }
    scroll(way = 'down') { return this.do(way) !== 'end'; }
    set(on = true) {
      if (this.checked === on) return;
      this.do('tap');
      if (this.now().checked !== on) throw new Error('tapped, but it still reads ' + (on ? 'off' : 'on') + ': ' + this.label);
    }
    now() { return new El(JSON.parse(_op('again', { ref: this.ref }))); }
    toJSON() {
      const { ref, label, can, edit, checked, selected, off, id, at } = this;
      return { ref, label, class: this.class, can, edit, checked, selected, off, id, at };
    }
  }

  const all = () => {
    const by = {}, top = [];
    for (const d of JSON.parse(_op('nodes'))) {
      const e = by[d.ref] = new El(d);
      if (e.hidden) continue;
      e.up = by[d.in];
      (e.up ? e.up.kids : top).push(e);
    }
    return top.flatMap(e => [e, ...e.all]);
  };
  const test = q => typeof q === 'function' ? q : q instanceof RegExp ? e => q.test(e.label) || q.test(clean(e.text)) : e => low(e.label).includes(low(q));
  const findAll = q => { const t = test(q); return all().filter(e => t(e)); };
  // The likeliest one: an exact match before a partial one, then what can be used, then what's on the screen.
  const find = q => {
    const rank = e => (typeof q === 'string' && low(e.label) === low(q) ? 0 : 4) + (e.usable ? 0 : 2) + (e.place ? 1 : 0);
    return findAll(q).sort((a, b) => rank(a) - rank(b))[0] ?? null;
  };
  const wait = (q, seconds = 10) => {
    const end = Date.now() + seconds * 1000;
    for (;;) {
      const e = find(q);
      if (e) return e;
      if (Date.now() > end) throw new Error('not on the screen after ' + seconds + ' s: ' + q);
      _nap(300);
    }
  };
  const el = q => q instanceof El ? q : typeof q === 'number' ? new El(JSON.parse(_op('item', { item: q }))) : wait(q, 6);
  const area = e => (e.at[2] - e.at[0]) * (e.at[3] - e.at[1]);
  const lists = q => {
    const t = q == null ? () => true : test(q);
    return all().filter(e => e.scrolls && !e.place && (t(e) || e.id === q)).sort((a, b) => area(b) - area(a));
  };

  return {
    open: (target, more = {}) => { _op('open', { target, ...more }); },
    see: () => _op('see'),
    look: q => { _op('look', q == null ? {} : { at: el(q).at }); },
    all, find, findAll, wait,
    tap: (q, y) => { if (y != null) _op('tapAt', { x: q, y }); else el(q).tap(); },
    hold: q => { el(q).hold(); },
    type: (q, text, enter = false) => { el(q).type(text, enter); },
    set: (q, on = true) => { el(q).set(on); },
    back: () => { _op('back'); },
    scroll: (way = 'down') => { _op('scroll', { direction: way }); },
    // Every row of a list, top to bottom, scrolling as it goes: the largest list, or the one named.
    rows: (q, most = 60) => {
      const got = [];
      for (let page = 0, still = 0; page < 50 && still < 2 && got.length < most; page++) {
        const list = lists(q)[0];
        if (!list) throw new Error('no list to read on this screen; a pop-up may be covering it');
        let box = list;
        while (box.kids.length === 1 && box.kids[0].kids.length) box = box.kids[0];
        let added = 0;
        for (const w of box.kids.map(k => k.words).filter(Boolean)) {
          // A row cut off by the edge comes again whole.
          const i = got.findIndex(g => g.includes(w) || w.includes(g));
          if (i < 0) { got.push(w); added++; } else if (w.length > got[i].length) got[i] = w;
        }
        still = added ? 0 : still + 1;
        if (!list.scroll('down')) break;
      }
      return got.slice(0, most);
    },
  };
})();

const _Async = (async () => {}).constructor;
const _run = code => {
  const bad = e => _done('error: ' + e + (e && e.stack ? '\n' + String(e.stack).split('\n').filter(l => /<input>|eval|anonymous/.test(l)).slice(0, 2).map(l => l.trim()).join('\n') : ''));
  try { new _Async(code)().then(v => { if (v !== undefined) print(v); _done(''); }, bad); } catch (e) { bad(e); }
};
