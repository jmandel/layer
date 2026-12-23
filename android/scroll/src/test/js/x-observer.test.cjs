const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const script = ['timeline', 'page'].map(name =>
  fs.readFileSync(path.join(__dirname, '../../main/assets/x', name + '.js'), 'utf8')
).join('\n');

function browser(cells = []) {
  let data;
  const batches = [];
  const timers = new Set();
  class XHR {
    open() {}
    addEventListener(name, fn) { this.listener = fn; }
    send() {
      this.status = 200;
      this.responseText = JSON.stringify(data);
      this.listener();
    }
  }
  const window = {
    location: { pathname: '/ink/status/101' },
    URL, XMLHttpRequest: XHR,
    layerScrollBridge: { postMessage: raw => batches.push(JSON.parse(raw)) },
    fetch: async () => ({ ok: true, clone: () => ({ text: async () => JSON.stringify(data) }) }),
    document: { body: {}, querySelectorAll: () => cells },
    addEventListener() {}, MutationObserver: class { observe() {} },
    setTimeout(fn) { timers.add(fn); return fn; },
    clearTimeout(fn) { timers.delete(fn); }
  };
  window.window = window;
  vm.runInNewContext(script, window);
  const url = new URL('https://x.com/i/api/graphql/demo/TweetDetail?variables=test');
  return {
    batches, window, url,
    flush() { for (const fn of timers) { timers.delete(fn); fn(); } },
    async fetch(value, input = url) {
      data = value;
      await window.fetch(input);
      await new Promise(resolve => setImmediate(resolve));
    },
    xhr(value) {
      data = value;
      const xhr = new XHR();
      xhr.open('GET', url);
      xhr.send();
    }
  };
}

function heading(textContent) {
  return { querySelector: s => s.includes('h2') ? { textContent } : null };
}

function cell(id) {
  const time = {
    closest: () => ({ getAttribute: () => '/ink/status/' + id }),
    getAttribute: () => '2026-01-01T00:00:00Z'
  };
  const article = {
    querySelectorAll: () => [],
    querySelector: s => s.includes('time[') ? time : s.includes('tweetText') ? { innerText: 'body', querySelectorAll: () => [] } : null
  };
  return { querySelector: s => s.startsWith('article') ? article : null };
}

function item(id) {
  const tweet = {
    rest_id: id, legacy: { created_at: '2026-01-01T00:00:00Z', full_text: 'short',
      conversation_id_str: '101', in_reply_to_status_id_str: '101' },
    core: { user_results: { result: { core: { screen_name: 'ink' }, relationship_perspectives: { following: true } } } },
    note_tweet: { note_tweet_results: { result: { text: 'long-form note' } } }
  };
  return { item: { itemContent: { tweet_results: { result: { __typename: 'TweetWithVisibilityResults', tweet } } } } };
}

test('ordinary headings do not truncate the conversation, recommendations do', () => {
  for (const title of ['Discover more', 'MORE TWEETS', 'More from Ink', 'Related posts', 'You might like']) {
    const b = browser([heading('Conversation'), cell('101'), heading('Most relevant replies'), cell('102'),
      heading('Replies'), cell('103'), heading(title), cell('999')]);
    b.flush();
    assert.deepEqual(b.batches[0].posts.map(p => p.id), ['101', '102', '103']);
  }
});

test('fetch URL preserves deep visibility-wrapped notes, skips promoted and related modules', async () => {
  const b = browser();
  const entries = [
    { entryId: 'promoted-1', content: item('0') },
    { entryId: 'conversationthread-102', content: { items: [item('102')] } },
    { entryId: 'related-1', content: item('999') }
  ];
  let data = { instructions: [{ type: 'TimelineAddEntries', entries }] };
  for (let i = 0; i < 9; i++) data = { layer: data };
  await b.fetch({ data });
  const [p] = b.batches[0].posts;
  assert.equal(b.batches[0].posts.length, 1);
  assert.equal(p.id, '102');
  assert.equal(p.text, 'long-form note');
  assert.equal(p.parentId, '101');
  assert.equal(p.rootId, '101');
  assert.equal(p.isFollowing, true);
});

test('XHR URL receives TimelineAddToModule even when an earlier DOM excerpt has the same ID', () => {
  const b = browser([cell('102')]);
  b.flush();
  b.xhr({ data: { instructions: [{ type: 'TimelineAddToModule', moduleItems: [item('102'), item('103')] }] } });
  assert.equal(b.batches.length, 2);
  assert.equal(b.batches[1].posts[0].parentId, '101');
  assert.equal(b.batches[1].posts.length, 2);
});

test('a previous SPA route and unrelated home payload cannot populate a status', async () => {
  const b = browser();
  const pending = b.fetch({ data: item('102') });
  b.window.location.pathname = '/ink/status/999';
  await pending;
  await b.fetch({ data: item('103') }, { url: 'https://x.com/i/api/graphql/demo/HomeTimeline' });
  assert.equal(b.batches.length, 0);
});

test('TweetDetail gives the quote its own identity, note, image and timestamp', async () => {
  const b = browser();
  const outer = item('102');
  const inner = item('9007199254740993123').item.itemContent.tweet_results;
  inner.result.tweet.legacy.extended_entities = { media: [{ media_url_https: 'https://example.test/photo' }] };
  outer.item.itemContent.tweet_results.result.tweet.quoted_status_result = inner;
  await b.fetch({ data: outer });
  assert.equal(b.batches[0].posts.length, 1);
  const quote = b.batches[0].posts[0].quote;
  assert.equal(quote.id, '9007199254740993123');
  assert.equal(quote.url, 'https://x.com/ink/status/9007199254740993123');
  assert.equal(quote.createdAt, '2026-01-01T00:00:00.000Z');
  assert.equal(quote.text, 'long-form note');
  assert.equal(quote.media[0].url, 'https://example.test/photo');
});

test('a DOM quote uses only its own timestamp link, never the enclosing post', () => {
  for (const inside of [true, false]) {
    const row = cell('102');
    const art = row.querySelector('article');
    const query = art.querySelector;
    const anchor = { getAttribute: () => '/lin/status/88' };
    const container = {
      contains: node => inside && node === anchor,
      getAttribute: () => null,
      querySelector: s => s.startsWith('time') ?
        { closest: () => anchor, getAttribute: () => '2026-01-01T00:00:00Z' } : { innerText: 'Quote' }
    };
    art.querySelector = s => s.startsWith('div[role') ?
      { closest: () => container, querySelectorAll: () => [] } : query(s);
    const b = browser([row]);
    b.flush();
    assert.equal(b.batches[0].posts[0].quote.url, inside ? 'https://x.com/lin/status/88' : '');
  }
});
