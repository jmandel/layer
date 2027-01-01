// keep lasts for this run only. Store functions directly, e.g. keep.fmt = rows => rows.join(', ').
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
const timeLeft = () => _timeLeft();
const capabilities = () => JSON.parse(_op('capabilities'));
const _sleep = ms => { const r = _nap(ms); if (r && r.startsWith('\u0000')) throw new Error(r.slice(1)); };
const sleep = s => _sleep(Math.round(s * 1000));

const _notifTarget = target => {
  if (!target || typeof target !== 'object') throw new Error('Pass a notification object from notifications.recent() or {app, notificationKey}');
  const app = target.packageName || target.app;
  const key = target.notificationKey || target.key;
  if (!app || !key) throw new Error('Notification target needs packageName/app and notificationKey/key');
  return { app, key, contentHash: target.contentHash || '' };
};
const notifications = Object.freeze({
  recent: (app, limit = 10) => JSON.parse(_op("recent", {app, limit})),
  reply: (target, text, opts = {}) => JSON.parse(_op("notifReply", {
    ..._notifTarget(target), text: String(text), actionId: opts.actionId || '',
    ...(opts.contentHash !== undefined ? { contentHash: opts.contentHash } : {}),
  })),
  act: (target, actionId, opts = {}) => JSON.parse(_op("notifAct", {
    ..._notifTarget(target), actionId: String(actionId),
    ...(opts.contentHash !== undefined ? { contentHash: opts.contentHash } : {}),
  })),
  dismiss: target => JSON.parse(_op("notifDismiss", _notifTarget(target))),
});
const _fixtures = opts => {
  const out = {};
  if (Object.hasOwn(opts, 'phase')) Object.assign(out, _resolution({phase: opts.phase}));
  if (Object.hasOwn(opts, 'scratch')) {
    const d = Object.getOwnPropertyDescriptor(opts, 'scratch');
    if (!d.value || typeof d.value !== 'object' || Array.isArray(d.value)) throw Error('Expected scratch object');
    out.scratch = _encode(d.value, new Set(), {left: 550000});
  }
  return out;
};
const _role = typeof _agentRole === 'undefined' ? 'coordinator' : _agentRole;
const _interactive = _role === 'coordinator';
const _coordinator = _interactive || _role === 'resumption';
const _dial = spec => JSON.parse(_op('callDial', spec));
const call = !_coordinator ? undefined : Object.freeze({
  dial: _dial, start: _dial,
  list: () => JSON.parse(_op('callList')),
  status: id => JSON.parse(_op('callStatus', {id})),
  transcript: (id, {sinceRev} = {}) => JSON.parse(_op('callTranscript', {id, sinceRev})),
  note: (id, text, {urgency} = {}) => JSON.parse(_op('callNote', {id, text, urgency})),
  answer: (id, requestId, text, {urgency} = {}) => JSON.parse(_op('callAnswer', {id, requestId, text, urgency})),
  setPhase: (id, phase) => JSON.parse(_op('callSetPhase', {id, phase})),
  hangup: (id, options) => JSON.parse(_op('callHangup', {id, force: options?.force === true})),
  listen: (id, {timeoutMs} = {}) => JSON.parse(_op('callListen', {id, timeoutMs})),
  say: (id, text) => JSON.parse(_op('callSay', {id, text})),
  dtmf: (id, digits) => JSON.parse(_op('callDtmf', {id, digits})),
  testTone: id => JSON.parse(_op('callTestTone', {id})),
  testDirectory: () => JSON.parse(_op('callTestDirectory')),
  allocateTestLine: spec => JSON.parse(_op('callAllocateTestLine', spec)),
  releaseTestLine: number => JSON.parse(_op('callReleaseTestLine', {number})),
});
const _agentTarget = target => {
  if (typeof target === 'string') return target;
  if (target && typeof target.chatId === 'string') return target.chatId;
  throw new TypeError('Expected an agent name, chatId or {chatId}');
};
const agents = !_coordinator && _role !== 'direct' ? undefined : Object.freeze({
  ...(_coordinator ? {spawn: spec => JSON.parse(_op('agentSpawn', spec))} : {}),
  send(name, text, opts = {}) {
    if (arguments.length > 3 || typeof text !== 'string' || !opts || typeof opts !== 'object' || Array.isArray(opts))
      throw new TypeError('agents.send(name, text) requires a target and text');
    const caller = opts.reply === 'caller';
    const result = _op('agentSend', {name: _agentTarget(name), text, reply: caller ? 'caller' : undefined});
    if (caller) return JSON.parse(result);
  },
  ...(_coordinator ? {
    await(input, {timeoutMs} = {}) {
      const list = Array.isArray(input);
      const requestIds = (list ? input : [input]).map(r => {
        const id = typeof r === 'string' ? r : r?.requestId;
        if (typeof id !== 'string') throw new TypeError('Expected a requestId or {requestId}');
        return id;
      });
      const results = JSON.parse(_op('agentAwait', {requestIds, timeoutMs}));
      return list ? results : results[0];
    },
    ask(target, message, opts) {
      return agents.await(agents.send(target, message, {reply:'caller'}), opts);
    },
    askAll(calls, opts) {
      const requests = calls.map(c => agents.send(c.target ?? c.chatId ?? c.name ?? c.agent,
        c.message ?? c.text, {reply:'caller'}));
      return agents.await(requests, opts);
    },
    capacity: () => JSON.parse(_op('agentCapacity')),
    list: () => JSON.parse(_op('agentList')),
    inspect: (name, {limit} = {}) => JSON.parse(_op('agentInspect', {name: _agentTarget(name), limit})),
    stop: name => JSON.parse(_op('agentStop', {name: _agentTarget(name)})),
    stopAll: () => JSON.parse(_op('agentStopAll')),
  } : {}),
});
const swarm = !_coordinator ? undefined : Object.freeze({
  title: title => JSON.parse(_op('swarmTitle', {title})),
  spawn: spec => JSON.parse(_op('swarmSpawn', spec)),
  spawnMany: spec => JSON.parse(_op('swarmSpawnMany', spec)),
  status: () => JSON.parse(_op('swarmStatus')),
  inspect: (name, {limit} = {}) => JSON.parse(_op('swarmInspect', {name: _agentTarget(name), limit})),
  model: (name, model) => JSON.parse(_op('swarmModel', {name: _agentTarget(name), model})),
  kill: name => JSON.parse(_op('swarmKill', {name: _agentTarget(name)})),
  stopAll: () => JSON.parse(_op('swarmStopAll')),
});
const _boardObject = (signature, args) => {
  if (!args.length) return {};
  const options = args[0];
  if (args.length !== 1 || !options || typeof options !== 'object' || Array.isArray(options) ||
      ![Object.prototype, null].includes(Object.getPrototypeOf(options)))
    throw new TypeError('board.' + signature + ' expects a plain options object');
  return options;
};
const _boardOptions = (method, args) => {
  const options = _boardObject(method + '(options?)', args);
  const integer = (n, min) => Number.isInteger(n) && n >= min && n <= 2147483647;
  const out = {};
  for (const key of Reflect.ownKeys(options)) {
    const v = options[key];
    if (key === 'since' && integer(v, 0)) out.since = v;
    else if (method === 'read' && key === 'limit' && integer(v, 1)) out.limit = v;
    else if (method === 'read' && key === 'seqs' && Array.isArray(v)) {
      out.seqs = Array.from(v);
      if (!out.seqs.every(n => integer(n, 1)))
        throw new TypeError('board.read seqs must contain positive 32-bit integers');
    } else if (method === 'wait' && key === 'mentionsOnly' && typeof v === 'boolean') out.mentionsOnly = v;
    else throw new TypeError('board.' + method + ': invalid option ' + String(key) +
      (method === 'read' ? ' (expected nonnegative integer since, positive integer limit or integer array seqs)' :
        ' (expected nonnegative integer since or boolean mentionsOnly)'));
  }
  return out;
};
const board = !_coordinator && _role !== 'worker' ? undefined : Object.freeze({
  post(text, ...args) {
    if (typeof text !== 'string' || !text.trim())
      throw new TypeError('board.post requires nonblank text up to 8 KiB');
    const options = _boardObject('post(text, {to})', args);
    let to = [];
    for (const key of Reflect.ownKeys(options)) {
      if (key !== 'to') throw new TypeError('board.post: unknown option ' + String(key));
      const value = options.to;
      to = Array.isArray(value) ? Array.from(value) : [value];
      for (const name of to) {
        if (typeof name !== 'string' || !name.trim())
          throw new TypeError('board.post: to must be a name or an array of nonempty names');
        if (name.startsWith('@'))
          throw new TypeError('board.post: pass "' + name.slice(1) + '" without @');
      }
    }
    return JSON.parse(_op('boardPost', {text, to}));
  },
  read() { return JSON.parse(_op('boardRead', _boardOptions('read', arguments))); },
  ...(_role === 'worker' ? {wait() { return JSON.parse(_op('boardWait', _boardOptions('wait', arguments))); }} : {}),
});
const schedule = !_coordinator ? undefined : !_interactive ? Object.freeze({
  list: () => JSON.parse(_op('schedule', {action:'list'})),
  get: id => JSON.parse(_op('schedule', {action:'get', id})),
}) : {
  add: spec => JSON.parse(_op('schedule', {action: 'add', spec})),
  list: () => JSON.parse(_op('schedule', {action: 'list'})),
  testTriage: (id, triggerData = null, opts = {}) => JSON.parse(_op('testTriage', {
    id: String(id),
    triggerData: triggerData == null ? null : _encode(triggerData),
    ..._fixtures(opts), live: !!opts?.live,
  })),
  trial: (id, opts = {}) => {
    const start = JSON.parse(_op('trial', {
      action: 'start', ..._fixtures(opts),
      id: String(id),
      triggerData: opts?.triggerData == null ? null : _encode(opts.triggerData),
      prompt: opts?.prompt == null ? null : String(opts.prompt),
      history: opts?.history == null ? 'auto' : String(opts.history),
    }));
    const tid = start.id;
    return {
      id: tid,
      step: () => JSON.parse(_op('trial', {action: 'step', trialId: tid})),
      run: () => JSON.parse(_op('trial', {action: 'run', trialId: tid})),
      reply: result => {
        const a = {action: 'reply', trialId: tid};
        if (result && typeof result === 'object' && !Array.isArray(result)) {
          if ('error' in result) a.error = String(result.error);
          if ('decision' in result) a.decision = String(result.decision);
          if ('data' in result) a.dataJson = _encode(result.data);
          if ('phase' in result || 'done' in result) {
            if (a.decision !== 'Resolved' || 'error' in result) throw Error('Only Resolved accepts options');
            const opts = {};
            for (const k of ['phase', 'done']) if (k in result)
              Object.defineProperty(opts, k, Object.getOwnPropertyDescriptor(result, k));
            Object.assign(a, _resolution(opts));
          }
          if (!('error' in result) && !('decision' in result)) a.output = _str(result);
        } else {
          a.output = _str(result);
        }
        return JSON.parse(_op('trial', a));
      },
      inspect: () => JSON.parse(_op('trial', {action: 'inspect', trialId: tid})),
      close: () => JSON.parse(_op('trial', {action: 'close', trialId: tid})),
    };
  },
  workspace: id => {
    const call = (op, more = {}) => JSON.parse(_op('schedule', {action: 'workspace', id, op, ...more}));
    return {
      get playbook() { return call('getPlaybook').text; },
      set playbook(text) { call('setPlaybook', {text: String(text)}); },
      list: () => call('list'),
      read: path => { const r = call('read', {path: String(path)}); return r.found ? r.text : undefined; },
      write: (path, text) => call('write', {path: String(path), text: _str(text)}),
      remove: path => call('remove', {path: String(path)}).removed,
      get triage() { return call('getTriage').path ?? null; },
      set triage(path) { call('setTriage', {path: path == null ? null : String(path)}); },
      scratch: {
        keys: () => call('scratchKeys'),
        get: key => { const r = call('scratchGet', {key: String(key)}); return r.found ? JSON.parse(r.json) : undefined; },
        put: (key, value) => { call('scratchPut', {key: String(key), json: _encode(value)}); },
        remove: key => { call('scratchRemove', {key: String(key)}); },
        clear: () => { call('scratchClear'); },
      },
    };
  },
  ...Object.fromEntries(['get', 'pause', 'resume', 'remove', 'runNow'].map(action =>
    [action, id => JSON.parse(_op('schedule', {action, id}))])),
};
const notify = (title, body) => { _op('notify', {title, body}); };
const ask = (prompt, data) => { _op('ask', {prompt, data}); };

const sh = c => Array.isArray(c) ? JSON.parse(_op('shs', { commands: c.map(String) })) : _op('sh', { command: String(c) });
const read = path => _op('read', { path });
const write = (path, text) => { _op('write', { path, text: _str(text) }); };
const http = (url, more = {}) => {
  const r = _op('http', { url, ...more, body: more.body == null ? undefined : _str(more.body) });
  return more.saveTo === undefined && !more.saveFile ? r : JSON.parse(r);
};
const apps = (query = '') => _op('apps', { query });
const layerApps = Object.freeze({
  list: () => JSON.parse(_op('appApiList')),
  describe: id => JSON.parse(_op('appApiDescribe', {id})),
  call: (id, method, args = {}) => {
    const result = JSON.parse(_op('appApiCall', {id, method, args}));
    if (result.error) throw Object.assign(Error(result.error + ' ' + result.message), {code: result.error});
    return result;
  }
});
// A proxy carries only a name. Native dispatch rechecks the descriptor and grant on every call.
for (const id of typeof _installedApps === 'undefined' ? [] : _installedApps) {
  if (id in globalThis) continue;
  globalThis[id] = new Proxy(Object.create(null), {
    get: (_, method) => method === 'help' ? () => layerApps.describe(id)
      : typeof method === 'string' && method !== 'then' ? args => layerApps.call(id, method, args) : undefined
  });
}
const _tabId = t => {
  if (t == null) throw Error("Missing tab (keep resets between turns — call web.tabs() to get open tabs)");
  return typeof t === 'string' ? t : t.tab;
};
const _web = args => JSON.parse(_op('web', args));
const _normTarget = v => {
  if (v instanceof RegExp) return String(v);
  if (Array.isArray(v)) return v.map(_normTarget);
  if (v && typeof v === 'object')
    return Object.fromEntries(Object.entries(v).map(([k, value]) => [k, _normTarget(value)]));
  return v;
};
const web = Object.freeze({
  search: (query, opts = {}) => {
    if (typeof query !== "string") throw new Error("web.search expects a query string");
    if (!opts || typeof opts !== "object" || Array.isArray(opts) || "query" in opts)
      throw new Error("web.search expects an options object without query");
    return JSON.parse(_op("webSearch", {...opts, query}));
  },
  open: (url, opts = {}) => _web(Array.isArray(url)
    ? {action:'open', urls:url.map(String), ..._normTarget(opts)}
    : {action:'open', url:String(url), ..._normTarget(opts)}),
  tabs: () => _web({action:'tabs'}),
  goto: (t, url) => _web({action:'goto', tab:_tabId(t), url:String(url)}),
  see: (t, opts = {}) => _web({action:'see', tab:_tabId(t), ..._normTarget(opts)}),
  find: (t, query, opts = {}) => _web({action:'find', tab:_tabId(t), query:_normTarget(query), ..._normTarget(opts)}),
  wait: (t, query, seconds = 10) => _web({action:'wait', tab:_tabId(t), query:_normTarget(query), seconds}),
  click: (t, target) => _web({action:'click', tab:_tabId(t), target:_normTarget(target)}),
  type: (t, target, text, opts = {}) => _web({action:'type', tab:_tabId(t), target:_normTarget(target), text:String(text), ..._normTarget(opts)}),
  key: (t, key) => _web({action:'key', tab:_tabId(t), key:String(key)}),
  scroll: (t, dy, target) => _web({action:'scroll', tab:_tabId(t), dy, target:_normTarget(target)}),
  eval: (t, expression, arg, opts = {}) => _web({action:'eval', tab:_tabId(t),
    expression:String(expression), isFunction:typeof expression === 'function', arg, ..._normTarget(opts)}),
  cdp: (t, method, params = {}, opts = {}) => _web({action:'cdp', tab:_tabId(t), method:String(method), params, ..._normTarget(opts)}),
  cdpEvents: (t, opts = {}) => _web({action:'cdpEvents', tab:_tabId(t), ..._normTarget(opts)}),
  look: (t, opts = {}) => _op('web', {action:'look', tab:_tabId(t), ..._normTarget(opts)}),
  handoff: (t, reason) => {
    if (typeof reason !== 'string' || !reason.trim()) throw new Error('Say what the owner should do');
    return _web({action:'handoff', tab:_tabId(t), reason:reason.trim()});
  },
  close: t => _web({action:'close', tab:_tabId(t)}),
});
const guide = (name, {section} = {}) => _op('guide', { name, section });
const guideInfo = name => JSON.parse(_op('guideInfo', { name }));
const sideChat = id => JSON.parse(_op('sideChat', { id }));
const sideChats = (opts = {}) => JSON.parse(_op('sideChats', opts));
const layer = Object.freeze({
  collections: () => JSON.parse(_op('layerCollections', {})),
  schema: collection => JSON.parse(_op('layerSchema', { collection: String(collection) })),
  list: (collection, opts = {}) => JSON.parse(_op('layerList', { collection: String(collection), ...opts })),
  get: (collection, id) => JSON.parse(_op('layerGet', { collection: String(collection), id: String(id) })),
  search: (query, opts = {}) => JSON.parse(_op('layerSearch', { query: String(query), ...opts })),
});

// Inspect data descriptors first. JSON.stringify alone invokes getters and silently loses values.
const _encode = (() => {
  const encode = (v, path = new Set(), size = {left:131072}) => {
    // Bound expansion of shared subtrees here. Native checks the exact UTF-8 byte count.
    const count = n => { if ((size.left -= n) < 0) throw new Error('Working value exceeds 128 KiB'); };
    if (v === null || ['boolean', 'string'].includes(typeof v) || Number.isFinite(v)) {
      const s = JSON.stringify(v);
      count(s.length);
      return s;
    }
    const bad = () => { throw new Error('scratch needs plain finite JSON'); };
    if (typeof v !== 'object' || path.has(v) || path.size > 64) bad();
    const array = Array.isArray(v), proto = Object.getPrototypeOf(v);
    if (!array && proto !== null && proto !== Object.prototype) bad();
    const keys = Reflect.ownKeys(v).filter(k => !array || k !== 'length');
    if (array && keys.length !== v.length) bad();
    count(2 + Math.max(0, keys.length - 1));
    path.add(v);
    const parts = keys.map((k, i) => {
      if (typeof k !== 'string' || (array && k !== String(i))) bad();
      const d = Object.getOwnPropertyDescriptor(v, k);
      if (!d.enumerable || !Object.hasOwn(d, 'value')) bad();
      const prefix = array ? '' : JSON.stringify(k) + ':';
      count(prefix.length);
      return prefix + encode(d.value, path, size);
    });
    path.delete(v);
    return array ? '[' + parts.join(',') + ']' : '{' + parts.join(',') + '}';
  };
  return encode;
})();
const scratch = (() => {
  const encode = _encode;
  return {
    keys: () => JSON.parse(_op('scratch', {action:'keys'})),
    get: key => { const s = _op('scratch', {action:'get', key}); return s === '' ? undefined : JSON.parse(s); },
    put: (key, value) => { _op('scratch', {action:'put', key, json:encode(value)}); },
    remove: key => { _op('scratch', {action:'remove', key}); },
  };
})();
// Every row, as an object. What was left out is printed.
const db = (sql, ...params) => { const r = JSON.parse(_op('db', { sql: String(sql), params: params.flat() })); if (r.note) print(r.note); return r.rows; };
const _canWriteMemory = typeof _memoryWrites === 'undefined' ? _role !== 'resumption' && _role !== 'restricted' : _memoryWrites;
const learn = !_canWriteMemory ? undefined : (name, text, opts = {}) => {
  const args = { name, text };
  if (opts && typeof opts === 'object' && opts.expectedRevision != null) args.expectedRevision = String(opts.expectedRevision);
  _op('learn', args);
};
const llm = (() => {
  const validate = (obj, request = false) => {
    if (!obj || typeof obj !== 'object' || Array.isArray(obj))
      throw new Error('Expected an llm ' + (request ? 'item' : 'options object'));
    const allowed = ['system', 'maxTokens', 'timeoutMs'];
    if (request) {
      allowed.push('model', 'prompt');
      if (typeof obj.model !== 'string' || typeof obj.prompt !== 'string')
        throw new Error('Each request needs model and prompt strings');
    }
    for (const key of Object.keys(obj)) {
      if (!allowed.includes(key)) throw new Error('Unknown llm option: ' + key);
      if (obj[key] == null) continue;
      if (key === 'system' && typeof obj[key] !== 'string') throw new Error('system must be a string');
      if ((key === 'maxTokens' || key === 'timeoutMs') && !Number.isSafeInteger(obj[key]))
        throw new Error(key + ' must be an integer');
    }
  };
  return Object.freeze({
    ask: (model, prompt, options = {}) => {
      validate(options);
      const result = JSON.parse(_op('llmAsk', {model: String(model ?? ''), prompt: String(prompt ?? ''), ...options}));
      if (!result.ok) throw new Error(result.error);
      return result;
    },
    askAll: (requests, options = {}) => {
      if (!Array.isArray(requests) || requests.length > 64) throw new Error('Expected an array of up to 64 requests');
      validate(options);
      for (const item of requests) validate(item, true);
      return JSON.parse(_op('llmAskAll', {requests, ...options}));
    },
  });
})();

const models = !_interactive ? undefined : {
  search: (query = '', opts = {}) => JSON.parse(_op('modelSearch', {
    query: String(query ?? ''),
    accountId: opts?.accountId == null ? null : String(opts.accountId),
    refresh: !!opts?.refresh,
    limit: opts?.limit == null ? 20 : Number(opts.limit),
  })),
  add: (accountId, modelId, opts) => {
    const a = { accountId: String(accountId), modelId: String(modelId) };
    if (opts !== undefined) {
      if (!opts || typeof opts !== 'object' || Array.isArray(opts)) throw new Error('models.add options must be an object');
      const allowed = new Set(['presetId', 'label', 'options']);
      for (const k of Object.keys(opts)) {
        if (!allowed.has(k)) throw new Error('Unknown models.add option: ' + k);
      }
      if (Object.hasOwn(opts, 'presetId') && opts.presetId !== undefined) {
        if (typeof opts.presetId !== 'string') throw new Error('presetId must be a string');
        a.presetId = opts.presetId;
      }
      if (Object.hasOwn(opts, 'label') && opts.label !== undefined) {
        if (opts.label !== null && typeof opts.label !== 'string') throw new Error('label must be a string or null');
        a.hasLabel = true;
        a.label = opts.label;
      }
      if (Object.hasOwn(opts, 'options') && opts.options !== undefined) {
        if (opts.options !== null && (typeof opts.options !== 'object' || Array.isArray(opts.options))) {
          throw new Error('options must be an object or null');
        }
        a.hasOptions = true;
        a.optionsJson = opts.options === null ? null : _encode(opts.options);
      }
    }
    return JSON.parse(_op('modelAdd', a));
  },
  remove: (accountId, offerId) => JSON.parse(_op('modelRemove', {
    accountId: String(accountId),
    modelId: String(offerId),
  })),
};
const note = !_canWriteMemory ? undefined : text => { _op('note', { text }); };
const linux = (command, seconds = 60) => _op('linux', { command, seconds });
linux.write = (path, text) => JSON.parse(_op('linuxWrite', {path, text}));
linux.read = (path, {maxBytes} = {}) => JSON.parse(_op('linuxRead', {path, maxBytes}));
linux.edit = (path, oldText, newText, opts = {}) => JSON.parse(_op('linuxEdit', {path, oldText, newText, replaceAll: !!opts?.replaceAll}));
if (_interactive || (_role === 'resumption' && !(typeof _routineCoordinator !== 'undefined' && _routineCoordinator))) {
  linux.start = (command, {title, seconds = 3600} = {}) => JSON.parse(_op('linuxStart', {command, title, seconds}));
  linux.tasks = () => JSON.parse(_op('linuxTasks', {}));
  linux.stop = id => JSON.parse(_op('linuxStop', {id}));
}
if (_coordinator) {
  linux.exposePort = (port, {title, expiresIn} = {}) => {
    if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Expected a port from 1 to 65535');
    return JSON.parse(_op('exposePort', {port, title, expiresIn}));
  };
  linux.ports = () => JSON.parse(_op('ports', {}));
  linux.closePort = id => JSON.parse(_op('closePort', {id}));
}
const copy = (from, to) => { _op('copy', { from, to }); };
const show = _coordinator || (typeof _trialProgram !== 'undefined' && _trialProgram) ? (source, opts = {}) => {
  const live = typeof source === 'string' && /^linux:http:\/\/127\.0\.0\.1:(\d+)\/?$/.exec(source);
  if (live) return linux.exposePort(Number(live[1]), opts);
  if (source && typeof source === 'object' && 'port' in source) return linux.exposePort(source.port, source);
  if (source && typeof source === 'object' && 'tab' in source) {
    if (!_coordinator || (typeof _trialProgram !== 'undefined' && _trialProgram)) throw new Error("Browser tabs can't be shown in a trial");
    const note = typeof opts === 'string' ? opts : opts?.note ?? opts?.title ?? '';
    return JSON.parse(_op('show', {tab:_tabId(source), note:String(note)}));
  }
  const file = typeof source === 'string' ? {name:opts.name, title:opts.title, mime:opts.mime, path:source} : source;
  const result = JSON.parse(_op('show', file));
  for (const warning of result.warnings) print(warning);
  return result;
} : undefined;
const look = (path, page = 1) => { _op('lookAt', { path, page }); };

const routine = (() => {
  const cache = new Map();
  let dirCache = null;
  const call = (action, more = {}) => JSON.parse(_op('routine', {action, ...more}));
  const normalize = raw => {
    let s = String(raw ?? '').trim().replace(/^\/+/, '');
    const parts = [];
    for (const seg of s.split('/')) {
      if (!seg || seg === '.') continue;
      if (seg === '..') {
        if (!parts.length) throw new Error('Invalid routine path: ' + raw);
        parts.pop();
      } else parts.push(seg);
    }
    if (!parts.length) throw new Error('Invalid routine path: ' + raw);
    return parts.join('/');
  };
  const dirname = p => {
    const i = p.lastIndexOf('/');
    return i < 0 ? '' : p.slice(0, i);
  };
  const resolve = (from, req) => {
    const s = String(req ?? '').trim();
    if (s.startsWith('./') || s.startsWith('../')) {
      const base = dirname(from);
      return normalize(base ? base + '/' + s : s);
    }
    return normalize(s);
  };
  const load = rawPath => {
    const path = normalize(rawPath);
    if (cache.has(path)) return cache.get(path).exports;
    const res = call('read', {path});
    if (!res.found) throw new Error('No routine file: ' + path);
    const mod = {exports: {}};
    cache.set(path, mod);
    try {
      if (path.endsWith('.json')) {
        mod.exports = JSON.parse(res.text);
      } else {
        const factory = new Function('module', 'exports', 'require', '__filename', '__dirname', res.text);
        factory(mod, mod.exports, name => load(resolve(path, name)), path, dirname(path));
      }
      return mod.exports;
    } catch (e) {
      cache.delete(path);
      const msg = e && e.message ? e.message : String(e);
      throw new Error(msg.startsWith(path + ':') ? msg : path + ': ' + msg);
    }
  };
  return {
    get phase() { return typeof phase === 'undefined' ? null : phase; },
    get playbook() { return call('getPlaybook').text; },
    set playbook(text) { call('setPlaybook', {text: String(text)}); },
    list: () => call('list'),
    read: path => { const r = call('read', {path: String(path)}); return r.found ? r.text : undefined; },
    write: (path, text) => { cache.clear(); return call('write', {path: String(path), text: _str(text)}); },
    remove: path => { cache.clear(); return call('remove', {path: String(path)}).removed; },
    require: path => load(path),
    run: (path, ...args) => {
      const fn = load(path);
      if (typeof fn !== 'function') throw new Error(path + ' does not export a function (set module.exports = (...) => ...)');
      return fn(...args);
    },
    get dir() {
      if (dirCache == null) dirCache = call('info').dir;
      return dirCache;
    },
    linux: (command, seconds = 60) => _op('routineLinux', {command: String(command), seconds}),
    import: (path, linuxPath) => {
      cache.clear();
      return JSON.parse(_op('routineImport', {path: String(path), linuxPath: String(linuxPath)}));
    },
    get triage() { return call('getTriage').path ?? null; },
    set triage(path) { call('setTriage', {path: path == null ? null : String(path)}); },
    scratch: {
      keys: () => scratch.keys(),
      get: key => scratch.get(key),
      put: (key, value) => { scratch.put(key, value); },
      remove: key => { scratch.remove(key); },
      clear: () => { for (const k of scratch.keys()) scratch.remove(k); },
    },
  };
})();

// A browser or screen trigger takes helper objects and RegExps, normalized to plain JSON.
const _watchSpec = spec => {
  const cdp = spec?.on?.cdp;
  if (cdp && typeof cdp === 'object') {
    const named = {...cdp, tab:_tabId(cdp.tab)};
    if ('match' in cdp) named.match = _normTarget(cdp.match);
    return {...spec, on:{...spec.on, cdp:named}};
  }
  const scr = spec?.on?.screen;
  if (scr && typeof scr === 'object' && !Array.isArray(scr)) {
    const out = {...scr};
    if (scr.since && typeof scr.since === 'object') {
      out.since = {
        ...(typeof scr.since.app === 'string' ? {app: scr.since.app} : {}),
        lines: Array.isArray(scr.since.lines) ? scr.since.lines.map(String) : scr.since.lines,
      };
    }
    if ('ignore' in scr) out.ignore = _normTarget(scr.ignore);
    return {...spec, on:{...spec.on, screen:out}};
  }
  return spec;
};
const _canWatch = _interactive || (_role === 'resumption' && !(typeof _routineCoordinator !== 'undefined' && _routineCoordinator));
const watch = !_coordinator ? undefined : Object.freeze(Object.assign(
  _canWatch ? spec => JSON.parse(_op('watch', JSON.parse(_encode(_watchSpec(spec))))) : {},
  {
    list: () => JSON.parse(_op('watchList')),
    ...(typeof _routineCoordinator !== 'undefined' && _routineCoordinator ? {} : {stop: id => JSON.parse(_op('watchStop', {id}))}),
  }
));
const ui = (() => {
  const clean = s => String(s ?? '').replace(/\s+/g, ' ').trim();
  const low = s => clean(s).toLowerCase();
  // Whether one text has all of another in it, as whole words: "15 min" doesn't hold "5".
  const bare = s => ' ' + clean(s).split(' ').map(w => w.replace(/^[("']+|[,.;:)"']+$/g, '') || w).join(' ') + ' ';
  const holds = (a, b) => bare(a).includes(bare(b));

  // One element: what the app says about it, and what can be done with it.
  class El {
    constructor(d) { Object.assign(this, d); this.kids = []; }
    get label() { return clean(this.name || this.text || this.desc || this.more || this.hint); }
    get all() { return this.kids.flatMap(k => [k, ...k.all]); }
    get texts() {
      const own = [];
      for (const t of [this.text, this.desc, this.more].map(clean)) if (t && !own.some(o => holds(o, t))) own.push(t);
      return [...own, ...this.kids.flatMap(k => k.texts).filter(t => !own.some(o => holds(o, t)))];
    }
    get words() { return this.texts.join(' · '); }
    get usable() { return !!(this.can || this.edit || 'checked' in this); }
    do(action, arg = '') {
      if (this.ref) return _op('act', { ref: this.ref, action, arg: String(arg) });
      if (action !== 'tap' && action !== 'hold') throw new Error('that\'s only a place on the screen, so it can only be tapped, held or dragged');
      const [x, y] = mid(this.at);
      return _op('point', { x, y, hold: action === 'hold' });
    }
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
      // What's in a hidden one belongs to whatever shows around it.
      if (d.hidden) { by[d.ref] = by[d.in]; continue; }
      const e = by[d.ref] = new El(d);
      e.up = by[d.in];
      (e.up ? e.up.kids : top).push(e);
    }
    return top.flatMap(e => [e, ...e.all]);
  };
  const see = (...args) => {
    if (!args.length) return _op('see');
    const {around, context = 2, limit = 8, maxChars = 2400} = args[0] ?? {};
    if (args.length !== 1 || !(typeof around === 'string' || around instanceof RegExp))
      throw new Error('ui.see() takes no arguments or {around: string or RegExp, context?, limit?, maxChars?}');
    if (![context, limit, maxChars].every(n => Number.isSafeInteger(n) && n >= 0))
      throw new Error('context, limit and maxChars must be nonnegative integers');
    const re = around instanceof RegExp ? new RegExp(around) : null;
    const query = re ? '' : low(around);
    const index = s => {
      if (!re) return s.toLowerCase().indexOf(query);
      re.lastIndex = 0;
      return re.exec(s)?.index ?? -1;
    };
    const matches = s => s && index(s) >= 0;
    const control = e => e.usable || e.holds;
    const nodes = all(), roots = nodes.filter(e => !e.up);
    // Visit children first. Skip aggregate words when a child already matched,
    // and put passive echoes of a folded control on that control's line.
    const ancestors = new Set(), hits = new Map();
    for (let i = nodes.length - 1; i >= 0; --i) {
      const e = nodes[i];
      if (ancestors.has(e)) {
        ancestors.add(e.up);
        continue;
      }
      const direct = [e.label, e.text, e.desc, e.state].find(matches);
      const match = direct || e.words;
      if (!direct && !matches(match)) continue;
      ancestors.add(e.up);
      let target = e;
      if (!control(e) && !e.scrolls) {
        let p = e.up;
        while (p && !control(p) && !p.scrolls) p = p.up;
        if (p && control(p) && (!p.label || matches(p.label))) target = p;
      }
      hits.set(target, match);
    }
    const footer = n => n + ' matches of ' + hits.size + ' total';
    const selected = nodes.filter(e => hits.has(e)).slice(0, limit);
    const snippets = [];
    let room = maxChars - footer(selected.length).length;
    const render = (e, width, hit) => {
      const prefix = (hit ? '> ' : '') + (control(e) || e.scrolls ? '[' + e.ref + '] ' : '');
      const state = clean(e.state);
      let s = e.label || e.words || e.class || '';
      if (hit && !matches(s) && !matches(state)) s = clean(hits.get(e));
      const suffix = (state && !holds(low(s), low(state)) ? ' (' + state + ')' : '') +
        (e.place === 1 ? ' (below screen)' : e.place === -1 ? ' (above screen)' : '');
      const size = Math.max(1, width - prefix.length - suffix.length);
      if (s.length > size) {
        const start = Math.max(0, Math.min(s.length - size + 1, (hit ? index(s) : 0) - Math.floor(size / 3)));
        s = start ? '…' + s.slice(start, start + size - 1) : s.slice(0, size - 1) + '…';
      }
      return (prefix + s + suffix).slice(0, width);
    };
    for (const e of selected) {
      if (room < 4) break;
      const siblings = e.up?.kids ?? roots, at = siblings.indexOf(e);
      const lines = [render(e, Math.min(400, room - 1), true)];
      room -= lines[0].length + 1;
      for (let d = 1; d <= context && room > 1; ++d) {
        if (at - d < 0 && at + d >= siblings.length) break;
        for (const j of [at - d, at + d]) {
          if (!siblings[j]) continue;
          const line = render(siblings[j], 180, false);
          if (!line || line.length + 1 > room) continue;
          if (j < at) lines.unshift(line); else lines.push(line);
          room -= line.length + 1;
        }
      }
      snippets.push(lines.join('\n'));
    }
    return [...snippets, footer(snippets.length)].join('\n').slice(0, maxChars);
  };
  const isQuery = q => typeof q === 'string' || q instanceof RegExp || typeof q === 'function';
  const test = q => typeof q === 'function' ? q : q instanceof RegExp ? e => q.test(e.label) || q.test(clean(e.text)) : q.startsWith('id:') ? e => e.id === q.slice(3) : e => low(e.label).includes(low(q)) || (!/\s/.test(q) && e.id === q);
  const findAll = q => {
    if (typeof q === 'number') { const e = find(q); return e ? [e] : []; }
    const t = test(q);
    return all().filter(e => t(e));
  };
  // The likeliest one: an exact match before an exact id before a partial one, then what can be used, then what's on the screen, then the one that says least besides.
  const find = q => {
    if (typeof q === 'number') {
      try { return new El(JSON.parse(_op('item', { item: q }))); } catch (_) { return null; }
    }
    const rank = e => (typeof q === 'string' && low(e.label) === low(q) ? 0 : typeof q === 'string' && !/\s/.test(q) && e.id === q ? 1 : 4) + (e.usable ? 0 : 2) + (e.place ? 1 : 0);
    return findAll(q).sort((a, b) => rank(a) - rank(b) || a.label.length - b.label.length)[0] ?? null;
  };
  const _noiseRes = [
    /^(?:\d{1,2}:\d{2}(?::\d{2})?(?:\s*[ap]\.?m\.?)?)$/i,
    /^(?:just now|now|\d+\s*(?:s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)\s*(?:ago|left|remaining))$/i,
    /^(?:typing\.{0,3}|is typing\.{0,3}|.{1,48}\s+is\s+typing\.{0,3}|agent\s+is\s+(?:typing|responding)\.{0,3}|waiting\s+for\s+(?:an?\s+)?agent\.{0,3}|connecting\.{0,3}|loading\.{0,3})$/i,
  ];
  const _compileIgnore = ignore => {
    if (ignore === undefined) return _noiseRes.map(re => s => re.test(s));
    if (!Array.isArray(ignore)) throw new TypeError('ignore must be an array of strings or RegExps');
    return ignore.map(p => {
      if (p instanceof RegExp) return s => { p.lastIndex = 0; return p.test(s); };
      if (typeof p === 'string') { const pl = p.toLowerCase(); return s => s.toLowerCase().includes(pl); }
      throw new TypeError('ignore entries must be strings or RegExps');
    });
  };
  const _filterLines = (lines, matchers) => matchers.length ? lines.filter(l => !matchers.some(fn => fn(l))) : lines;
  const _diffLines = (before, after) => {
    let prefix = 0;
    const minLen = Math.min(before.length, after.length);
    while (prefix < minLen && before[prefix] === after[prefix]) prefix++;
    let bEnd = before.length, aEnd = after.length;
    while (bEnd > prefix && aEnd > prefix && before[bEnd - 1] === after[aEnd - 1]) { bEnd--; aEnd--; }
    if (prefix === bEnd && prefix === aEnd) return { added: [], removed: [] };
    if (prefix === bEnd) return { added: after.slice(prefix, aEnd), removed: [] };
    if (prefix === aEnd) return { added: [], removed: before.slice(prefix, bEnd) };
    const b = before.slice(prefix, bEnd), a = after.slice(prefix, aEnd);
    const n = b.length, m = a.length;
    const dp = Array.from({ length: n + 1 }, () => new Int32Array(m + 1));
    for (let i = n - 1; i >= 0; i--) {
      for (let j = m - 1; j >= 0; j--) {
        dp[i][j] = b[i] === a[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
      }
    }
    const added = [], removed = [];
    let i = 0, j = 0;
    while (i < n && j < m) {
      if (b[i] === a[j]) { i++; j++; }
      else if (dp[i + 1][j] >= dp[i][j + 1]) removed.push(b[i++]);
      else added.push(a[j++]);
    }
    while (i < n) removed.push(b[i++]);
    while (j < m) added.push(a[j++]);
    return { added, removed };
  };
  const _sameLines = (a, b) => a.length === b.length && a.every((v, i) => v === b[i]);
  const _snapSafe = () => {
    let tries = 0;
    for (;;) {
      try { return JSON.parse(_op('snapshot')); } catch (e) {
        const msg = String(e?.message ?? e);
        if (/phone control is off|turned off phone|Open an app on a connected hidden screen/i.test(msg) || ++tries >= 3) throw e;
        _sleep(Math.min(250, Math.max(0, timeLeft() - 2000)));
      }
    }
  };
  const _waitResult = (changed, snap, diff, waitedMs) => {
    const out = {
      changed,
      app: snap?.app ?? '',
      added: diff.added,
      removed: diff.removed,
      truncated: !!snap?.truncated,
      waitedMs,
    };
    Object.defineProperty(out, 'screen', { value: snap, enumerable: false });
    return out;
  };
  const waitChange = (opts = {}) => {
    if (!opts || typeof opts !== 'object' || Array.isArray(opts)) throw new TypeError('ui.wait options must be an object');
    for (const k of Object.keys(opts)) {
      if (!['seconds', 'since', 'stableMs', 'ignore'].includes(k)) throw new TypeError('ui.wait: unknown option ' + k);
    }
    const seconds = opts.seconds === undefined ? 10 : opts.seconds;
    if (typeof seconds !== 'number' || !Number.isFinite(seconds) || seconds < 0) throw new TypeError('seconds must be a finite nonnegative number');
    const stableMs = opts.stableMs === undefined ? 600 : opts.stableMs;
    if (typeof stableMs !== 'number' || !Number.isFinite(stableMs) || stableMs < 0) throw new TypeError('stableMs must be a finite nonnegative number');
    const matchers = _compileIgnore(opts.ignore);
    const reserveMs = 3500;
    const startLeft = timeLeft();
    const maxWaitMs = Math.max(0, Math.min(Math.round(seconds * 1000), Math.floor(startLeft - reserveMs)));
    const deadlineLeft = startLeft - maxWaitMs;
    const maxChurnMs = Math.min(3000, Math.max(stableMs * 5, 1500));

    let base = opts.since;
    if (base !== undefined) {
      if (!base || typeof base !== 'object' || !Array.isArray(base.lines))
        throw new TypeError('since must be a snapshot from ui.snapshot() or a prior ui.wait().screen');
    } else {
      base = _snapSafe();
    }
    const baseApp = base.app ?? '';
    const baseFiltered = _filterLines(base.lines.map(String), matchers);

    let last = base;
    let candidate = null;
    let candidateFiltered = null;
    let candidateAt = 0;
    let firstChangeAt = 0;
    let sampledOnce = false;

    for (;;) {
      const cur = !sampledOnce && opts.since === undefined && maxWaitMs === 0 ? base : _snapSafe();
      sampledOnce = true;
      last = cur;
      const elapsed = Math.max(0, Math.round(startLeft - timeLeft()));
      const curLines = Array.isArray(cur.lines) ? cur.lines.map(String) : [];
      const curFiltered = _filterLines(curLines, matchers);
      const diff = _diffLines(baseFiltered, curFiltered);
      const changed = diff.added.length > 0 || diff.removed.length > 0 || (baseApp !== '' && cur.app !== baseApp);

      if (changed) {
        if (!candidate) {
          candidate = cur;
          candidateFiltered = curFiltered;
          candidateAt = elapsed;
          firstChangeAt = elapsed;
        } else if (!_sameLines(candidateFiltered, curFiltered) || candidate.app !== cur.app) {
          candidate = cur;
          candidateFiltered = curFiltered;
          candidateAt = elapsed;
        }
        const settled = stableMs === 0 || (elapsed - candidateAt) >= stableMs || (elapsed - firstChangeAt) >= maxChurnMs;
        if (settled || timeLeft() <= deadlineLeft) {
          return _waitResult(true, cur, diff, elapsed);
        }
      } else {
        candidate = null;
        candidateFiltered = null;
        if (timeLeft() <= deadlineLeft) {
          return _waitResult(false, cur, { added: [], removed: [] }, elapsed);
        }
      }
      const nap = Math.min(250, Math.max(0, Math.floor(timeLeft() - deadlineLeft)));
      if (nap <= 0) {
        if (candidate) {
          const cf = _filterLines(candidate.lines.map(String), matchers);
          return _waitResult(true, candidate, _diffLines(baseFiltered, cf), Math.max(0, Math.round(startLeft - timeLeft())));
        }
        return _waitResult(false, last, { added: [], removed: [] }, Math.max(0, Math.round(startLeft - timeLeft())));
      }
      _sleep(nap);
    }
  };
  const waitEl = (q, seconds = 10) => {
    const startLeft = timeLeft();
    const maxWaitMs = Math.max(0, Math.min(Math.round(seconds * 1000), Math.floor(startLeft - 2500)));
    const end = startLeft - maxWaitMs;
    for (;;) {
      const e = find(q);
      if (e) return e;
      if (timeLeft() <= end) throw new Error('not on the screen after ' + seconds + ' s: ' + q);
      _sleep(Math.min(300, Math.max(1, Math.floor(timeLeft() - end))));
    }
  };
  const wait = (q = {}, seconds = 10) => {
    if (q === null) throw new TypeError('ui.wait(query, seconds) needs a query string, RegExp, function, or options object');
    if (typeof q === 'number') return waitChange({ seconds: q });
    if (typeof q === 'object' && !(q instanceof RegExp) && !(q instanceof El)) return waitChange(q);
    return waitEl(q, seconds);
  };
  // Anything with a place will do, such as a line from ocr.
  const el = q => q instanceof El ? q : Array.isArray(q?.at) ? new El({ ref: q.ref, at: q.at }) : typeof q === 'number' ? new El(JSON.parse(_op('item', { item: q }))) : waitEl(q, 6);
  // A query target can go stale between wait() and act() during a layout pass; re-find and retry twice.
  const actOn = (q, fn) => {
    for (let tries = 0; ; tries++) {
      try { return fn(); } catch (e) {
        if (!isQuery(q) || tries >= 2 || !String(e?.message ?? e).includes("that's gone")) throw e;
        _sleep(120);
      }
    }
  };
  const ocr = at => JSON.parse(_op('ocr', at ? { at } : {}));
  const mid = at => [(at[0] + at[2]) / 2, (at[1] + at[3]) / 2];
  const area = e => (e.at[2] - e.at[0]) * (e.at[3] - e.at[1]);
  const lists = q => {
    if (typeof q === 'number') q = el(q);
    const t = q == null ? e => !e.sideways : q instanceof El ? e => e.id === q.id && e.class === q.class && e.at[0] === q.at[0] && e.at[2] === q.at[2] : test(q);
    const found = all().filter(e => e.scrolls && !e.place && (t(e) || (typeof q === 'string' && e.id === q)));
    // Not one that only holds another.
    return found.filter(e => q != null || !e.all.some(k => found.includes(k) && area(k) > area(e) * 0.4)).sort((a, b) => area(b) - area(a));
  };
  // Some lists hold their rows inside a wrapper.
  const rowsOf = list => { let box = list; while (box.kids.length === 1 && box.kids[0].kids.length) box = box.kids[0]; return box.kids.filter(k => !k.place); };

  return {
    open: (target, more = {}) => {
      if ('target' in more) throw new Error("Use one target");
      _op('open', { target, ...more });
    },
    capture: (target, options = {}) => {
      const request = {options};
      if (Array.isArray(target)) request.at = target;
      else if (target != null) {
        request.ref = el(target).ref;
        if (!request.ref) throw new Error("Use an element reference or a screen-pixel rectangle");
      }
      return JSON.parse(_op("capture", request));
    },
    report: mode => { _op('report', {mode}); },
    setText: (q, text, options = {}) => actOn(q, () => {
      const field = (typeof q === 'string' && findAll(q).find(e => e.edit)) || el(q);
      return _op('setText', {ref:field.ref, text, mode:options.mode, verify:options.verify});
    }),
    paste: options => {
      if ('image' in options) throw new Error("Image paste is unsupported. Share with ui.open or edit the document in Linux.");
      return _op('paste', {text:options.text, html:options.html});
    },
    snapshot: () => JSON.parse(_op('snapshot')),
    see,
    look: q => { const note = _op('look', q == null ? {} : { at: el(q).at }); if (note) print(note); },
    ocr: q => ocr(q == null ? null : Array.isArray(q) ? q : el(q).at),
    all, find, findAll, wait,
    tap: (q, y) => { if (y != null) _op('tapAt', { x: q, y }); else actOn(q, () => el(q).tap()); },
    hold: q => { actOn(q, () => el(q).hold()); },
    // A field before a button of the same name, though a button may open one.
    type: (q, text, enter = false) => { actOn(q, () => ((typeof q === 'string' && findAll(q).find(e => e.edit)) || el(q)).type(text, enter)); },
    keys: text => { _op('keys', { text: String(text) }); },
    key: name => { _op('key', { name }); },
    // Two numbers are a spot in the last picture, which may be smaller than the screen.
    drag: (from, to, seconds = 0.5) => {
      const spot = q => Array.isArray(q) ? q.map(n => n * Number(_op('scale'))) : mid(el(q).at);
      const [x1, y1] = spot(from), [x2, y2] = spot(to);
      _op('drag', { x1, y1, x2, y2, seconds });
    },
    set: (q, on = true) => { actOn(q, () => el(q).set(on)); },
    back: () => { _op('back'); },
    // The largest list, or the page where there's none: what's behind a list, such as a map, would move for ever.
    scroll: (way = 'down') => { const l = lists()[0]; return l ? l.scroll(way) : _op('scroll', { direction: way }) !== 'end'; },
    // The rows of a list from here down: reads them, brings the last to the top, and goes on from there.
    rows: (q, most = 200) => {
      const got = [];
      let list = lists(q)[0];
      if (!list) throw new Error('no such list on this screen; to read a page, loop over ui.see() or ui.ocr() with ui.scroll()');
      for (;;) {
        let now = rowsOf(list).map(r => ({ words: r.words || '(no words)', at: r.at }));
        if (got.length) {
          // The last row may have been cut off after its first words, so it's taken again. Not finding it means some were skipped.
          const last = got.pop(), i = now.findIndex(r => r.words.startsWith(last) || last.startsWith(r.words));
          if (i < 0) got.push(last, '(some rows may be missing here)'); else now = now.slice(i);
        }
        got.push(...now.map(r => r.words));
        const x = list.sideways ? 0 : 1, far = now.length ? now.at(-1).at[x] - list.at[x] : 0;
        if (got.length > most || list.do(x ? 'down' : 'right', far > 100 ? far : '') === 'end') break;
        list = lists(list)[0] ?? lists(q)[0];
        if (!list) { got.push('(the list went away here)'); break; }
      }
      if (got.length > most) got.splice(most, Infinity, '(there are more: ui.rows(x, ' + most * 2 + '))');
      return got;
    },
  };
})();

const _Async = (async () => {}).constructor;
const _decisions = new WeakMap();
const _resolution = opts => {
  if (opts === undefined) return {};
  if (!opts || typeof opts !== 'object' || Array.isArray(opts) ||
      ![Object.prototype, null].includes(Object.getPrototypeOf(opts))) throw Error('Expected resolution options');
  const keys = Reflect.ownKeys(opts);
  if (keys.length !== 1) throw Error('Pass exactly one of done or phase');
  const k = keys[0], d = Object.getOwnPropertyDescriptor(opts, k);
  if (!d.enumerable || !Object.hasOwn(d, 'value')) throw Error('Expected a plain option');
  if (k === 'done' && typeof d.value === 'boolean') return {done: d.value};
  if (k === 'phase' && typeof d.value === 'string' && /^[A-Za-z][A-Za-z0-9_-]{0,39}$/.test(d.value)) return {phase: d.value};
  throw Error('Invalid resolution option');
};
const Resolved = (...args) => {
  if (args.length < 1 || args.length > 2) throw Error('Expected data and optional resolution options');
  const [data, opts] = args;
  const token = Object.freeze({});
  _decisions.set(token, ['Resolved', _encode(data), JSON.stringify(_resolution(opts))]);
  return token;
};
const Agent = (...args) => {
  if (args.length !== 1) throw Error('Pass only data');
  const token = Object.freeze({});
  _decisions.set(token, ['Agent', _encode(args[0]), '{}']);
  return token;
};
const _run = (code, triage) => {
  const bad = e => _done('error: ' + e + (e && e.stack ? '\n' + String(e.stack).split('\n').filter(l => /<input>|eval|anonymous/.test(l)).slice(0, 2).map(l => l.trim()).join('\n') : ''));
  try { new _Async(code)().then(v => {
    if (triage) {
      const result = _decisions.get(v);
      if (!result) throw new Error('Return Resolved(data) or Agent(data)');
      _done('', ...result);
    } else {
      if (v !== undefined) print(v);
      _done('');
    }
  }).catch(bad); } catch (e) { bad(e); }
};
