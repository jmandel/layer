// node --test tools/test/prelude.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

const src = fs.readFileSync(process.env.PRELUDE ?? new URL('../../android/helm/src/main/assets/prelude.js', import.meta.url), 'utf8');
const GAP = '(some rows may be missing here)';

const load = (call, nap = () => {}) => {
  const calls = [], printed = [], log = globalThis.console;
  const ui = new Function('_call', '_print', '_nap', '_done', src + '\n;return ui')((op, a) => {
    a = JSON.parse(a);
    calls.push([op, a]);
    return call(op, a) ?? '';
  }, s => printed.push(s), nap, () => {});
  globalThis.console = log;
  return { ui, calls, printed };
};
const page = (...nodes) => load(op => op === 'nodes' ? JSON.stringify(nodes) : '');

// A phone showing cards, each {h, t: [texts]}, in a window from TOP down, view high.
// drawn: the texts are only in the picture. short, over: how far a drag misses.
const TOP = 173;
const phone = (cards, { view = 2000, list = true, drawn = false, short = 21, over = 0, bar, sideways } = {}) => {
  let off = 0;
  const turn = at => sideways ? [at[1], at[0], at[3], at[2]] : at;
  const move = by => {
    const max = Math.max(0, cards.reduce((n, c) => n + c.h, 0) - view), to = Math.min(max, off + by);
    if (to <= off) return 'end';
    off = to;
    return '';
  };
  return load((op, a) => {
    if (op === 'act') return a.action === (sideways ? 'right' : 'down') ? move(a.arg ? Math.max(0, a.arg - short + over) : view) : 'end';
    if (op === 'scroll') return move(Math.round(view * 0.47) + over);
    if (op !== 'nodes' && op !== 'ocr') return '';
    const out = [{ ref: 1, in: 0, class: 'Frame', at: [0, 0, 1080, 2400] }], picture = [];
    if (list) out.push({ ref: 2, in: 1, class: 'RecyclerView', id: 'results', scrolls: true, sideways, at: turn([0, TOP, 1080, TOP + view]) });
    let y = -off, ref = 3;
    for (const c of cards) {
      if (y < view && y + c.h > 0) {
        const row = ref++;
        if (list) out.push({ ref: row, in: 2, class: 'Group', at: turn([0, TOP + Math.max(0, y), 1080, TOP + Math.min(view, y + c.h)]) });
        c.t.forEach((text, i) => {
          const at = y + 10 + i * c.h / c.t.length;
          if (at < 0 || at + 30 > view) return;
          const seen = { text, at: turn([40, TOP + at, 500, TOP + at + 30]) };
          picture.push(seen);
          if (!drawn) out.push({ ref: ref++, in: list ? row : 1, class: 'TextView', ...seen });
        });
      }
      y += c.h;
    }
    if (bar) out.push({ ref: ref++, in: 1, class: 'TextView', at: [40, 2300, 500, 2330], text: bar });
    return JSON.stringify(op === 'ocr' ? picture : out);
  }, ms => {});
};

const names = ['Ada', 'Birch', 'Cedar', 'Dune', 'Elm', 'Fern', 'Gale', 'Hazel', 'Iris', 'Juno', 'Kite', 'Lark'];
const card = (n, i) => ({ h: 870, t: [n + ' Coffee', '4.' + i, 'quote from ' + n, 'Directions · Menu'] });
const whole = names.map(card).map(c => c.t.join(' · '));
const short = [...names, ...names.map(n => n + ' 2')].map(n => ({ h: 150, t: [n] }));
const flat = cards => cards.flatMap(c => c.t);

for (const by of [0, 21, 60]) test('tall cards come whole when a drag falls ' + by + ' short', () => {
  assert.deepEqual(phone(names.map(card), { short: by }).ui.rows(), whole);
});

test('a drag that falls far short still gives each once', () => {
  assert.deepEqual(phone(names.map(card), { short: 300 }).ui.rows(), whole);
});

test('short rows', () => assert.deepEqual(phone(short).ui.rows(), flat(short)));

// Where the list ends short of the drag, nothing tells how far it went, and some may come twice.
for (const h of [150, 870]) test('no identical row ' + h + ' high is lost', () => {
  const rows = phone(Array.from({ length: 24 }, () => ({ h, t: ['Directions · Menu'] }))).ui.rows();
  assert.ok(rows.length >= 24 && rows.length < 40, rows.length + ' of 24');
});

test('rows alike but for a digit are each a row', () => {
  const cards = names.map((n, i) => ({ h: 300, t: ['Alaska Airlines Milwaukee to San Diego one stop $20' + i % 3] }));
  assert.deepEqual(phone(cards).ui.rows(), flat(cards));
});

// What was read must be all there: a row may come twice or a gap be marked, but none may go without a word.
const lost = (want, rows) => rows.includes(GAP) ? [] : want.filter(w => !rows.includes(w));

test('a row with no words keeps its place', () => {
  const rows = phone(short.map((c, i) => i % 5 === 2 ? { h: 150, t: [] } : c)).ui.rows();
  assert.deepEqual(rows.slice(0, 4), ['Ada', 'Birch', '(no words)', 'Dune']);
  assert.deepEqual(lost(flat(short).filter((_, i) => i % 5 !== 2), rows), []);
});

test('a row taller than the list is marked, not lost in silence', () => {
  const tall = { h: 5000, t: ['a1', 'b2', 'c3', 'd4', 'e5', 'f6', 'g7', 'h8'] };
  const rows = phone([{ h: 300, t: ['first'] }, tall, { h: 300, t: ['last'] }]).ui.rows();
  assert.equal(rows[0], 'first');
  assert.ok(rows.includes(GAP) || rows.includes(tall.t.join(' · ')));
});

test('stopping early is said', () => {
  const rows = phone(short).ui.rows(null, 5);
  assert.deepEqual(rows.slice(0, 5), flat(short).slice(0, 5));
  assert.match(rows.at(-1), /there are more/);
  assert.equal(rows.length, 6);
});

test('no list: says how to read the page instead', () => assert.throws(() => phone(short, { list: false }).ui.rows(), /ui\.ocr\(\) with ui\.scroll/));

test('drawn text, read page by page', () => {
  const { ui } = phone(short, { drawn: true, list: false }), seen = new Set();
  do for (const l of ui.ocr()) seen.add(l.text); while (ui.scroll());
  assert.deepEqual([...seen], flat(short));
});

test('random lists lose nothing in silence', () => {
  let x = 7; const r = n => (x = (x * 48271) % 2147483647) % n;
  for (let k = 0; k < 400; k++) {
    const cards = Array.from({ length: 1 + r(40) }, (_, i) => ({ h: 60 + r(1500), t: Array.from({ length: 1 + r(4) }, (_, j) => r(3) ? `n${i} t${j}` : 'Directions') }));
    const rows = phone(cards, { short: r(120), over: r(40) }).ui.rows();
    assert.deepEqual(lost(cards.map(c => c.t.join(' · ')), rows).filter(w => !rows.some(g => g.split(' · ').some(t => w.includes(t)))), [], 'list ' + k);
  }
});

test('a list that is named but missing', () => {
  assert.throws(() => phone(short).ui.rows('id:nowhere'), /no such list/);
  assert.throws(() => phone(short).ui.rows('nowhere'), /no such list/);
});

test('a list by id, either way', () => {
  assert.deepEqual(phone(short).ui.rows('id:results'), flat(short));
  assert.deepEqual(phone(short).ui.rows('results'), flat(short));
});

test('a sideways list only when named', () => {
  assert.throws(() => phone(short, { sideways: true }).ui.rows(), /no such list/);
  assert.deepEqual(phone(short, { sideways: true }).ui.rows('id:results'), flat(short));
});

test('a gap is marked', () => {
  const many = Array.from({ length: 50 }, (_, i) => ({ h: 150, t: ['Row ' + i] }));
  assert.ok(phone(many, { over: 700 }).ui.rows().includes(GAP));
  // Words every card has don't make up for it.
  const cards = [...names, ...names].map((n, i) => ({ h: 870, t: [n + i, 'Directions', 'Menu'] }));
  assert.ok(phone(cards, { over: 870 }).ui.rows().includes(GAP));
});

test('scroll says when there is no more', () => {
  const { ui } = phone(short.slice(0, 15));
  assert.equal(ui.scroll('down'), true);
  assert.equal(ui.scroll('down'), false);
  const list = phone(short.slice(0, 15)).ui.find('id:results');
  assert.equal(list.scroll('down'), true);
  assert.equal(list.scroll('down'), false);
});

const B = [0, 0, 100, 100];
test('words leave out only what the label says in full', () => {
  const { ui } = page({ ref: 1, in: 0, desc: 'Ada Coffee, 15 min, open', at: B }, ...['Ada Coffee', 'open', '5', 'Ada Coffee and Tea', '$4'].map((text, i) => ({ ref: i + 2, in: 1, text, at: B })));
  assert.equal(ui.all()[0].words, 'Ada Coffee, 15 min, open · 5 · Ada Coffee and Tea · $4');
});

test('what a hidden element holds goes to the nearest shown one', () => {
  const { ui } = page({ ref: 1, in: 0, at: B }, { ref: 2, in: 1, hidden: true, at: B }, { ref: 3, in: 2, hidden: true, at: B }, { ref: 4, in: 3, edit: true, name: 'Search', at: B });
  assert.equal(ui.find('Search')?.up.ref, 1);
  assert.equal(ui.all().length, 2);
});

test('id: is the whole id', () => {
  const { ui, calls } = page({ ref: 1, in: 0, id: 'go_back', name: 'id:go', at: B }, { ref: 2, in: 0, id: 'go', name: 'Send', edit: true, at: B });
  assert.equal(ui.find('id:go').ref, 2);
  assert.deepEqual(ui.findAll('id:go').map(e => e.ref), [2]);
  assert.equal(ui.wait('id:go').ref, 2);
  ui.tap('id:go');
  ui.type('id:go', 'hi');
  assert.deepEqual(calls.filter(c => c[0] === 'act').map(c => c[1]), [{ ref: 2, action: 'tap', arg: '' }, { ref: 2, action: 'type', arg: 'hi' }]);
  assert.equal(ui.find('id:g'), null);
});

test('keys and spots', () => {
  const { ui, calls } = load(() => '');
  ui.tap(30, 40);
  ui.key('ctrl+a');
  ui.keys('héllo');
  assert.deepEqual(calls, [['tapAt', { x: 30, y: 40 }], ['key', { name: 'ctrl+a' }], ['keys', { text: 'héllo' }]]);
});

test('ocr, and tapping what it read', () => {
  const { ui, calls } = load(op => JSON.stringify(op === 'ocr' ? [{ text: 'Buy', at: [10, 20, 30, 60] }] : [{ ref: 7, in: 0, name: 'Map', at: B }]));
  const [line] = ui.ocr();
  assert.deepEqual(line, { text: 'Buy', at: [10, 20, 30, 60] });
  ui.tap(line);
  ui.hold({ label: 'Buy', at: line.at });
  ui.ocr([1, 2, 3, 4]);
  ui.ocr('Map');
  ui.ocr(ui.find('Map'));
  assert.deepEqual(calls.filter(c => c[0] !== 'nodes'), [
    ['ocr', {}], ['point', { x: 20, y: 40, hold: false }], ['point', { x: 20, y: 40, hold: true }],
    ['ocr', { at: [1, 2, 3, 4] }], ['ocr', { at: B }], ['ocr', { at: B }]]);
  assert.throws(() => ui.type(line, 'x'), /only a place/);
});

test('drag from a spot in the picture to something with a place', () => {
  const { ui, calls } = load(op => op === 'scale' ? '2.5' : '');
  ui.drag([10, 20], { at: [0, 100, 50, 300] }, 1);
  assert.deepEqual(calls.at(-1), ['drag', { x1: 25, y1: 50, x2: 25, y2: 200, seconds: 1 }]);
  ui.drag({ at: B }, { at: [0, 100, 50, 300] });
  assert.equal(calls.filter(c => c[0] === 'scale').length, 2);
});

test('typing prefers a field to a button of the same name', () => {
  const p = page({ ref: 1, in: 0, at: [0, 0, 9, 9], name: 'Search', can: true }, { ref: 2, in: 0, at: [0, 0, 9, 9], name: 'old words, Search', edit: true });
  p.ui.type('Search', 'new');
  assert.equal(p.calls.at(-1)[1].ref, 2);
});

test('scroll moves the list, not what lies behind it', () => {
  const p = phone(short);
  assert.equal(p.ui.scroll(), true);
  assert.ok(p.calls.some(c => c[0] === 'act' && c[1].ref === 2) && !p.calls.some(c => c[0] === 'scroll'));
  const q = phone(short, { list: false });
  q.ui.scroll();
  assert.ok(q.calls.some(c => c[0] === 'scroll'));
});
