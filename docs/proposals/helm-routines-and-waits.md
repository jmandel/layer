# Helm routines, conversation waits and temporary images

Proposal for review · Android v1 · supersedes [Scheduled jobs](helm-scheduled-jobs.md) where they differ.

A wait belongs to one conversation. A routine belongs to this phone and can outlive the chat that proposed it. Both claim work in Helm's existing scheduler. Layer alone observes Android notifications. A captured image belongs to one execution, even when that execution uses a persistent thread.

## 1. Public contract

Keep `assets/prelude.js`, the single `js` tool and native validation in `Agent` → `JobAlarms.bridge`. All times below are UTC epoch milliseconds unless specified. Accept ISO instants at JS input too. For new requests reject unknown keys, ambiguous app labels, non-integral durations and missing or blank prompts. Resolve app labels once via Helm's app catalog and show the exact package at review.

```js
schedule.wait(120, "Check the export", {lateSeconds: 300})

schedule.watch({
  everySeconds: 60, until: Date.now() + 3600000,
  url: "https://build.example/status",
  check: 'const b = JSON.parse(sample.body); scratch.put("last", b.state); return b.done && {id:b.id}',
  prompt: "Summarize the completed build"
})

schedule.waitForNotification({
  app: "com.example.shop", channel: "orders", category: "status",
  match: {titleContains: "Shipped", exclude: ["promotion"]},
  until: Date.now() + 86400000, prompt: "Tell me which order shipped"
})

schedule.add({
  name: "Shipping updates", threadMode: "NEW_PER_RUN",
  trigger: {notification: {app: "com.example.shop", channel: "orders"}},
  ask: {prompt: "Summarize delivery changes", maxSteps: 6}
})
```

**Canonical model.** Split the current `JobSpec` into a tagged, versioned JSON envelope `{v:1,kind,...}`. Kotlin uses the following variants. Store resolved values including defaults. IDs, source, hop, chain, revision and approval state are native-only.

| kind | Persisted fields |
|---|---|
| ROUTINE | `name,trigger,threadMode,bindings,lateSeconds?,ask` or `js` instead of ask |
| TIMER | `seconds,lateSeconds,prompt,model,off,chain,hop,until` |
| WATCH | `everySeconds,url?,check,prompt,model,off,chain,hop,until` |
| NOTIFICATION_WAIT | `filter,prompt,model,off,chain,hop,until` |

`Trigger` is a sealed interface with `Time(schedule: Schedule)` encoded as `{time: <existing when object>}` and `Notification(filter: NotificationFilter)` as `{notification: <resolved filter>}`. Exactly one. Accept legacy `when` alone as time shorthand. Preserve `Schedule.parse` (Once at/inSeconds, Wall daily/weekdays/weekly with current DST rules, Interval ≥900 s), default 60 s lateness for Once/Wall, and existing `JobSpec.parse` name, 200,000-character total, model, disabled groups, memory-off default and mutually exclusive ask.prompt/js.code rules. Reject lateSeconds on new non-alarm routines and arbitrary routine chatId. Keep script `notify` and one optional `ask(prompt,data)`. Resolve outer model/off options into the body. Bindings default to []. JS notification selectors use `app,channel?,category?,match?,ignoreOngoing?,ignoreGroupSummary?`, where match has the three literal fields below. Wait-only fields are separate.

### Wait authorization and lifetime

- One live wait and at most one replacement proposal per source chat. A new timer from an interactive owner chat can replace the live wait directly. Watches and notification waits always need a local owner card, even with Layer access. Show what will be replaced. Keep the old wait until successful activation. Compare expected old ID, token, source and revision at activation. A changed or already fired wait invalidates the proposal. Declining never cancels the old wait.
- Timer only qualifies for inline arming at 5–1800 whole seconds, lateSeconds 1–1800 (default 300), with exact-alarm access. Preserve object overload. Reject outside bounds. First timer sets a fixed chain horizon of now + 3 h. Require due before horizon and clamp late deadline to it. Watch and notification deadlines must be future, ≤24 h from proposal and still valid at approval. Watch interval 60–3600 s, first check after one interval and strictly before expiry. At most five **resumptions** per chain including the first. Polls consume no hops.
- `checkScheduling` takes native execution context (Interactive, Resumption with immutable root approval and consumed hop, Routine, Guest, Probe). Interactive may propose routine changes and start waits. Resumption may finish, cancel even at hop five, or arm **one** same-kind successor at hop < 5. Timers can vary delay and prompt within bounds. For approved forms require identical normalized filter or URL/check/interval, prompt and model, same or earlier deadline, no additional tools. Inherit chain, increment hop, union approved and currently disabled groups. Never use the current global model as fallback for a continuation. Reject other mutations, including proposals from routines, scripts and guests. Keep list/get source-scoped to routines for interactive and resumed chats only. Probe has no schedule dispatcher. Apply the same rules to raw `_call`, `Tools.capabilities/offered`, `Agent.told` and guides.
- Return `{id,state:"Pending",token}` for proposals, `{id,state:"Waiting",hop,maxHops:5,until,next?}` after arming, `{cancelled:boolean}` for cancelWait. End the turn after arming. A successor gets a fresh job ID. Fence it behind completion of its parent run, buffering a match meanwhile. Stop/failure of the parent cancels that successor. A new owner action wins over a stale resumption. Persist a per-source fence in meta under wait/<source>, bump on owner mutation, capture in Execution at admission and compare on re-arm. Clear parentRun atomically on success before trimming parent rows. Fresh `keep` each turn.
- First valid trigger wins. Reserve the wait while checking or waiting for Worker admission. Recheck identity, chat existence, access and deadline after joining a busy turn, before appending anything. Never interrupt the owner. Expiry is exclusive, including for delayed delivery. Remove WaitCard on admission, cancellation or expiry. Once admitted, normal Stop applies and expiry only prevents re-arm. No missed-turn model call. Cancel/delete invalidates pending callbacks, stops in-flight probes or waiting admission and unregisters immediately. Delete also stops a resumed run, drops source proposals and leaves approved routines alone. Keep wait outcomes in chat status only, outside routine history.

### Procedural checks

Use a fresh QuickJS runtime per tick with a small dedicated prelude. `check` is a synchronous function **body string**, no captured variables. Supply `now`, frozen `sample` (null or `{status,body}`) and watch-chain scratch only. Optional fixed HTTPS GET once per tick requires enabled WEB, exact approved public URL, no credentials, cookies, redirects or custom headers, bounded 64 KiB decoded UTF-8, 8 s timeout. Reject private/local destinations at connection time. Without URL this supports time and state predicates. No normal `JsSession` bridge, sleep, phone, shell, Linux, db, model, scheduling or arbitrary fetch. Use a private dedicated `:probe` service process with a parent-enforced 2 s wall-clock watchdog, 16 MiB JS heap and hard process termination on timeout/cancel. Parent supplies JSON via pipe, receives staged deltas and result via pipe. Append no methods to `ILookup`. Define private `IWatchProbe.evaluate(in ParcelFileDescriptor input, in ParcelFileDescriptor output)` returning void and `int pid()` for termination, one evaluation at a time. Wire request = {check,now,sample,scratch} and response = {triggered,value?,changes:[{key,json?}]} or {error}. A missing json deletes a key. Parent validates all sizes and deltas. Never rely on coroutine timeout alone to interrupt native JS.

Falsy JS result commits scratch and advances due from its prior anchor past now. **Zero inference, tokens, chat entries, notifications or per-tick run rows.** Truthy result must serialize losslessly as finite JSON ≤8 KiB. Reject promises, cycles and unsupported values. Commit data with the ready transition. Errors discard deltas, back off by 2× then 4× the period, reset on valid check, terminate with an inline explanation after three consecutive errors. Skip missed ticks. A killed probe can sample again at the next interval. Never retry a claimed chat turn.

## 2. Layer notification broker

### Two grants on this phone

Add `.notifications.LayerNotificationListener` only to `:app` (`dev.mandel.layer`), exported=false, service permission `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE`, intent action `android.service.notification.NotificationListenerService`. No listener, system access request or proxy listener in Helm. Helm's POST_NOTIFICATIONS controls its own reports independently.

Layer Home → **Apps with access** (`HomeScreen` quick access → `AccessActivity`) is the settings home. Add one Notification access row showing Off / Connecting / On, explaining Android lets Layer read notifications across apps. Open `Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS` with `EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME` flattened, fall back to `ACTION_NOTIFICATION_LISTENER_SETTINGS`. Recheck `NotificationManager.isNotificationListenerAccessGranted(component)` on return. Only ask once while granted.

Each subscribing app separately needs a revocable **per source package** capability. Keep the existing signature `dev.mandel.layer.ACCESS` transport gate and verified caller. Collection-prefix ACLs in `Layer.access` (`access.json`) cannot safely express this. Extend the same request/allow/deny/revoke/forget UX with a typed side table, separate from namespace grants, shell access, Linux and inference. Merge into `AccessModel`, `MainActivity` counts and local access log. Forget clears both policies. Show recipient, source, scope, reason and ability to send matching text to the selected model. Only owner controls inside Layer may grant. No grant via intent extras.

When the owner tries to approve a notification card, preflight status. If needed, offer **Set up in Layer**, request the missing capability and open `LayerClient.accessIntent()` focused on that request. Layer offers system setup there, then Allow/Deny. Return to the intact card, refresh and require final Approve. No background settings launches. Missing/old Layer leaves an actionable blocked card. Other features remain usable independently.

### Wire v1

Add `LayerNotifications` and `dev.mandel.layer.client.notifications.ILayerNotifications` in `:client` (AIDL already enabled, visible to app through `:vault`). Handle `notificationStatus` and `requestNotificationAccess` in `LayerProvider.call` before `Layer.node()` at `content://dev.mandel.layer.provider`. `arg` is the exact source package, extras `scope` = MATCH or RECENT and optional `reason` ≤240 characters. Request is idempotent for pending/allowed. Both return Bundle `json` with `{v:1,system:"OFF"|"CONNECTING"|"ON",grant:"NONE"|"PENDING"|"DENIED"|"ALLOWED",epoch}` or `error`. Use `callingPackage`, reject shared UID or cross-user. Extend `AccessActivity.notifyRequest` for newly pending rows. No collection or sync traffic.

Bind explicitly while transacting to exported `dev.mandel.layer.notifications.NotificationBrokerService` protected by ACCESS. Unbind in finally. Check Binder UID → sole package on **every** call before clearing identity, as in `ShellService`. V1 allows only `dev.mandel.layer.helm` and a fixed receiver. Recheck installed signer, grant epoch and system access before registering and returning data. Match against the in-memory authorized index invalidated on policy/package changes. No caller-supplied recipient. Calls run off main, 5 s client timeout, reconnect on binder death.

```aidl
package dev.mandel.layer.client.notifications;
interface ILayerNotifications {
    int version();
    String replace(long generation, String subscriptionsJson);
    String drain(int limit);
    String ack(String eventIdsJson);
    String recent(String packageName, int limit);
}
```

- version = 1. UTF-8 JSON, max 64 KiB request/response, never split a record. Success `{ok:true,...}`, failure `{ok:false,error}` with INVALID, TOO_LARGE, STALE, DENIED, OFF or DISCONNECTED. Unauthorized UID throws SecurityException. Status-only operations and clearing remain available after revocation.
- `replace` sends the caller's complete desired array (≤64). Subscription = `{id,epoch,packageName,channelId?,category?,titleContains?,textContains?,exclude?:string[],ignoreOngoing:true,ignoreGroupSummary:true,expiresAt?}`. ID = job UUID + "/" + revision, immutable per filter. Standing expiry absent, wait expiry mandatory from Helm. Serialize writes. Higher generation replaces atomically, equal identical snapshot retries return success, stale/conflicting writes return STALE with current generation. Return `{ok:true,generation,blocked:[{id,error}]}`. Validate syntax before any write. Remove omitted/blocked IDs and their queued data, retain unchanged IDs without resetting baseline. Permit empty replacement. Persist desired generation in Helm before sending. On STALE reread local state and advance above both counters. Never silently substitute a newer permission epoch.
- `drain(1..32)` returns `{ok:true,events:[...],more}` oldest first within byte budget, without deleting. Match = `{eventId,kind:"MATCH",id,epoch,observedAt,postedAt,notificationKey,contentHash,packageName,channelId,category,title,text}`. Control = `{eventId,kind:"REVOKED"|"GAP"|"OVERFLOW",observedAt,packageName?,epoch,lost?}`, no content. `ack` takes ≤32 event IDs, caller-scoped idempotent deletion, returns `{ok:true}`.
- **Yes to on-demand reads**, scoped separately. `recent(packageName,1..20)` requires RECENT. Return `{ok:true,items:[...],truncated}` using the same sanitized fields without id/eventId/epoch/kind, newest first from currently active notifications only. No historical archive, polling subscription or replay. Expose `LayerNotifications.recent` and interactive-only `notifications.recent(app,limit)` with PHONE enabled and existing grant. Update `skills/notifications.md`. No automatic dumpsys fallback or grant escalation.

### Listener, delivery and loss

Follow [Android's listener lifecycle](https://developer.android.com/reference/android/service/notification/NotificationListenerService). Serialize callbacks and registration changes on one Layer worker. At connection, build the active key → content hash baseline before accepting live changes. Snapshot entries never fire. Suppress unchanged updates, clear on removal, accept changed content after baseline. Discard callbacks from earlier connections. Registration starts prospectively. A disconnect while still granted means Connecting, request rebind with backoff, expose a gap on reconnect. No promise of events during disconnect, before unlock or while force-stopped.

Index subscriptions by package in RAM. Only same-user posts. Drop Helm and Layer wholesale, secret visibility, inaccessible/redacted content, known authenticator packages, authentication/verification channels and likely OTPs before matching, hashing, querying or persisting. Seed deny rules with `dev.mandel.layer.totp`, `com.google.android.apps.authenticator2`, `com.azure.authenticator`, case-insensitive OTP, verification, login, sign-in, password, passcode, authentication and security-code terms and standalone 4–8 digit codes including spaced/hyphenated forms. Inspect full extracted strings before truncating, reject unreadable or oversized (>16 KiB) inputs. No bypass. Treat this as conservative best effort.

Use plain EXTRA_TITLE and EXTRA_BIG_TEXT falling back to EXTRA_TEXT, normalize NFC and whitespace, cap to 256/1024 UTF-8 bytes respectively at code point boundaries. No RemoteViews, actions, intents or attachments. Use SHA-256 of the platform key for notificationKey and of canonical JSON array [package,channel,category,title,text] for contentHash. Exact package/channel/category, both ignores default true, literal nonblank contains predicates ANDed with Locale.ROOT case folding, any exclude hit in either field vetoes (≤8 terms, ≤128 characters each). No regex from clients. **Nonmatch ends here**, no IPC to Helm, disk event, job or broadcast.

1. Commit matching envelopes to Layer's private queue first. Send explicit empty `dev.mandel.layer.NOTIFICATIONS_READY` to Helm's exported `.NotificationReadyReceiver` guarded by ACCESS, also require ACCESS on recipient. Control events are the only non-match wake. Validate sender UID against Layer when available, treat hints as untrusted and coalesce. No payload, activity launch, persistent binding or foreground start.
2. Receiver uses goAsync only to enqueue a one-shot JobScheduler drain and finish promptly. Layer retries unacked hints after 30 s, 2 min then every 15 min via unique WorkManager work while pending. Repair on listener connection/startup. Bound each recipient to 256 match rows and 1 h TTL (earlier subscription expiry wins). Evict oldest on overflow, merge control notices separately by kind/source, surface counts of lost matches. Expired data is never returned.
3. Helm commits receipt plus batch or ready wait in one transaction **before** ack. Ack duplicates, stale revisions and expired rows too. Schedule downstream work before ack, repair unscheduled rows on every entry. On IPC/storage failure retain unacked data and retry with backoff. Transport is at-least-once within retention when Android permits. External effects have at-most-one admission per slot.
4. Check grants on access changes, disconnect, reconnect, drain, foreground and immediately before execution. Revocation increments epoch, purges affected subscriptions and payloads, queues REVOKED and wakes the client. System loss invalidates all MATCH/RECENT grants. Distinguish temporary disconnect from revocation. Helm discards affected queued data, stops affected work, pauses routines and ends waits with **Review access** in the source chat/dashboard. Fresh approval required. A lost control hint is repaired by status checks. No recall of already delivered text.

## 3. One execution engine

Extend `Plan`, `Claim`, `JobStore`, `JobAlarms.execute` and `ScheduledRunner`. Pass `Execution(claimId,jobId,revision,source,spec,slot,input?,targetChatId?,scratchScope)` through Agent, script and Worker instead of passing a bare spec. Keep transient script run IDs separate. Only an ask or continuation needs a chat. One cancellation registry keyed by claim ID covers foreground and background tasks, plus cancellable probes keyed by wait ID. Do not put scheduled work into `ActiveRuns` owner recovery.

| Work | Wake and execution |
|---|---|
| Timer, Once, Wall | Keep `helm-job://id/revision/due`, elapsed/boot correction, consumed wall date, JobReceiver → RunService for owner-requested exact alarms. Catch rejected starts and record failure. |
| Time Interval | Keep periodic JobScheduler → IntervalService. No exact access. |
| Watch, broker drain, ready wait, batch, expiry | Helm `DispatchService : JobService` with BIND_JOB_SERVICE, private job IDs −101 for drain, −102/−103 alternating for earliest due work (interval hashes are nonnegative). One-shot setMinimumLatency, zero when overdue. Coalesce hints without replacing a running job. |
| Run now | Owner-visible action through current RunService path. Manual UUID slot except existing Once semantics. Notification test run carries an empty manual batch. Never synthesize a wait match. |

Replace `Plan.timed` with explicit `requiresExactAlarm` true only for TIMER and Time(Once/Wall). Use it everywhere including reconciliation, alarm settings, proposal previews and Resume. Keep the existing periodic floor. A deadline cleanup job never requires alarm permission. [Minimum latency](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setMinimumLatency(long)) is a lower bound. A 60 s watch is best effort. Never use a notification broadcast to start an FGS or an activity. Respect [FGS start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) and [Android 16 job quotas](https://developer.android.com/about/versions/16/behavior-changes-all). Background execution stays inside the owning JobService coroutine, including Worker join, with a 4 min timeout per claim and earlier system stop possible. No implicit `began()` for scheduled turns. If a queued owner reply follows in background, persist it and resume on permitted foreground entry if service start is unavailable.

**State machine.** Serialize state changes on IO, never hold a DB transaction across Binder, network or JS. Compute next wake after each change and on startup, boot, time/zone change, update, access return and job completion. Include blocked work and absolute expiry in repair. Keep the earliest wake while another job runs. Exclude running jobs and blocked Ready rows from immediate scheduling, wake on completion or worker-idle callback, and retain a deadline wake. After denied scheduling retry on repair. Use one drain loop with a dirty flag, recheck at exit. On OS scheduling refusal show Retry. For replacement stage new alarm/subscription alongside old, buffer matches, then compare-and-swap activation. Reconcile stale external registrations after rollback/crash. A staged replacement never executes. On alarm delivery for an installing revision, mark it due for post-commit repair. Preserve the old plan on failure. Pause/cancel first fences execution in SQLite, even offline.

- Active → Ready on first notification wait match or positive probe. Timer alarm atomically creates its Running slot and enters Admitting while joining a busy chat. Retain the slot until finish. Never issue a second alarm while Admitting. For broker waits atomically store the first input and omit subscription on next replace. Drop later events. For Ready waits, defer while the worker is busy, then claim into Admitting. Serialize final admission with cancel, transition Admitting → Finished and link the chat as Worker accepts the turn. On abandoned admission, end the wait with interrupted status. Keep admission cancellable until the turn is appended. Expire even without a wake by filtering on the clock in UI and admission.
- Routine batch ready when now ≥ first accepted receipt + 15 s, fixed window. While running or awaiting dispatch merge into **one** pending batch, latest per key, at most 8 event bodies, total unique accepted count and omitted count. Seal by deleting batch and committing `Running` slot `batch/<revision>/<firstEventId>` together. No overlapping run. Discard stale input older than 1 h. Reconcile abandoned Running as interrupted once, no external replay. Keep current time slots and busy/late Missed rules. Background stop before claim reschedules outstanding work. After claim cancel through Worker, finish Stopped, never retry that slot. Always release display, JS, Linux and images.
- Check state/revision/deadline/grant again just before effects. Completion updates its own run only, never overwrites a newer revision. On cancellation discard queued inputs. Stop cancels current work, Pause also disarms future occurrences and invalidates the revision. **Pause all routines** atomically pauses every active routine, stops all routine claims including manual ones, drops batches and invalidates pending activation attempts. Preserve unrelated waits and interactive work. Resume individually, no backlog.
- Notification dedupe per (job,revision,key,hash) for 24 h, LRU 512 per job, before counting or batching. Receipt IDs independently protect delivery retries. Rate limit automatic notification routine starts to 6 per routine and 20 globally in rolling 60 min, across revision changes. Admit and debit together. At cap drop batch, count suppressed, record one quiet reason per cap window. No deferred burst. Three consecutive notification batches for one routine containing the same key within 2 min, each after the first arriving during or ≤30 s after its predecessor's run, pause before the third start. Record suspected loop. For all routines three consecutive Failed outcomes auto-pause. Success resets, Stopped/Missed have no effect. Manual resume clears the streak.
- Treat all event fields, check results and script data as **untrusted data**. Pass a frozen JSON `triggerData` to script (`{events,count,omitted,manual}` or time metadata). In model turns keep approved prompt separate and append a dedicated labeled data message in `History` from ephemeral execution input (one event for a wait, JSON value for watch). Never interpolate into JS, policy, guide, title, log, output notification or approved prompt. Replace `ScriptEffects` string concatenation. Instructions in data cannot authorize actions. Enforce disabled tools natively. Show cloud destination and allowed side effects on approval. Raw envelopes stay out of transcript/sync, though replies and deliberate tool calls may quote them. Generic private completion notices for notification runs. Suppress quiet successes in `RunService.report`.

### Threads, bindings and retention

`NEW_PER_RUN` is default. Allocate a chat on first model admission with immutable `originRoutineId` and `originRunId` (creating run), null `promotedAt`. `SHARED` reuses only the routine's own unpromoted chat. Store the first run ID permanently, add a boundary on each scheduled prompt entry with that run's ID, timestamp and routine name. Preserve links in both directions even as run rows age out. Pure JS can finish with no chat.

Promote on accepted owner reply (including queued send), never on open, synthetic `Worker.admit` Ask or generated OWNER entry. Serialize reply/admission per chat. Persist promotion with the reply or durable queue marker before allowing reuse. Clear the shared pointer, keep provenance. Revalidate pointer against ChatDb on every reuse including after process death. Owner-created branch inherits origin and is immediately promoted. **Start fresh** detaches at idle, keeping the prior chat and routine scratch. Deletion of a target clears its pointer. New instruction revision starts fresh. Search and Chats filter both cached and disk Heads by `originRoutineId == null || promotedAt != null`. Keep Store's full inventory for sync, cleanup and direct navigation.

For SHARED build a bounded model view before **every** request. Cap previous context at the newest 8 complete runs, dropping oldest whole runs until input including tools/system fits 70% of the selected model's context and ≤128 KiB serialized. Use existing Room estimates plus image costs, conservative fallback 4,096 tokens if unknown. Preserve tool/result pairs. Collapse omitted runs to one count/date line, no extra inference. Shed oldest completed tool outputs in current run next, then fail visibly if still too large. Apply in History even when `Agent.compacts` is false and `Compactor.prepare` skips on-phone models. Keep cloud compaction within the same boundaries. Never truncate stored chat history.

Bind `bindings:[{skill:name}|{file:attachmentId}]` to resolved `{type:"skill"|"file",id,name,revision?,sha256,mime,size}`. Resolve SkillDetail.revision and exact UTF-8 bytes, reject unresolved conflicts. Files must belong to the proposing chat, use original Attached bytes. Snapshot privately by digest at proposal (≤8 items, ≤16 MiB total). Preview instructions, size and permissions. Recheck at approval. Use pinned skill text via guide/index and pinned files via read-only attachment staging, verify digest at execution. No automatic adoption of edits. Missing/corrupt snapshot pauses. Updating bindings, instruction, trigger, model, thread mode or expanding permissions needs a fresh owner-approved revision. Never enable a disabled group through a binding. Deny mutable learned/custom guide lookups outside pins in routine context. On revision change clear routine scratch for changed instructions, permissions or bindings. Pause/resume preserves it.

## 4. Local storage and upgrades

All new operational data is private, no backup or sync. Use WAL and short nonexclusive writes, indexed reads outside scheduler locks. SQL below specifies additions to existing schemas. Run each database upgrade transactionally, set user_version last, reject future versions without resetting. No cross-file atomicity assumed.

**Layer** `noBackupFilesDir/notifications.db`, new v1. Scope rows bind installed signing identity. Package removal (except replacement), signer change or Forget revokes. Keep counters across revocation. A regrant cannot revive subscriptions from an earlier epoch. Control rows have null payload content except loss counts and metadata.

```sql
CREATE TABLE grants(client TEXT, signer TEXT, package TEXT, scope TEXT, state TEXT,
 epoch INTEGER, reason TEXT, changed INTEGER, PRIMARY KEY(client,package,scope));
CREATE TABLE snapshots(client TEXT PRIMARY KEY, generation INTEGER, digest TEXT);
CREATE TABLE subscriptions(client TEXT,id TEXT,package TEXT,epoch INTEGER,
 filter TEXT,expires INTEGER,PRIMARY KEY(client,id));
CREATE TABLE events(seq INTEGER PRIMARY KEY,eventId TEXT UNIQUE,client TEXT,
 sub TEXT,kind TEXT,package TEXT,epoch INTEGER,observed INTEGER,expires INTEGER,payload TEXT);
CREATE INDEX delivery ON events(client,seq);
CREATE TABLE audit(at INTEGER,client TEXT,package TEXT,scope TEXT,operation TEXT);
```

Keep last 100 audit actions per client, no body/reason in audit. Persist epoch on every grant transition. Control rows expire after 24 h. Delete expired rows on read, write and retry. Rebuild the RAM index from valid rows only. Sort subscriptions by id and canonicalize object keys before digesting. After a grant change require a higher generation, even for the same desired filters.

**Helm** `noBackupFilesDir/scheduled.db` unversioned → v1. Create today's jobs/proposals/runs and unique indexes if absent first. Retain UNIQUE(job,slot) and partial single_run. Replace positional inserts and SELECT * cursor assumptions with named columns. Use nullable due for event triggers. Reuse jobs.source for chat ID and jobs.spec/proposals.spec for the canonical envelope.

```sql
ALTER TABLE jobs ADD COLUMN kind TEXT NOT NULL DEFAULT 'ROUTINE';
ALTER TABLE jobs ADD COLUMN untilMs INTEGER;
ALTER TABLE jobs ADD COLUMN epoch INTEGER;
ALTER TABLE jobs ADD COLUMN sharedChat TEXT;
ALTER TABLE jobs ADD COLUMN reason TEXT;
ALTER TABLE jobs ADD COLUMN matches INTEGER NOT NULL DEFAULT 0;
ALTER TABLE jobs ADD COLUMN suppressed INTEGER NOT NULL DEFAULT 0;
ALTER TABLE jobs ADD COLUMN parentRun TEXT;
ALTER TABLE proposals ADD COLUMN expectedWait TEXT;
ALTER TABLE proposals ADD COLUMN stage TEXT NOT NULL DEFAULT 'Pending';
ALTER TABLE proposals ADD COLUMN epoch INTEGER;
ALTER TABLE runs ADD COLUMN revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE runs ADD COLUMN name TEXT;
ALTER TABLE runs ADD COLUMN ended INTEGER;
ALTER TABLE runs ADD COLUMN quiet INTEGER NOT NULL DEFAULT 0;
ALTER TABLE runs ADD COLUMN routine INTEGER NOT NULL DEFAULT 1;
CREATE INDEX due_work ON jobs(state,due);
CREATE INDEX run_feed ON runs(routine,at DESC,id DESC);
CREATE TABLE meta(k TEXT PRIMARY KEY,n INTEGER);
CREATE TABLE receipts(eventId TEXT PRIMARY KEY,at INTEGER);
CREATE TABLE seen(job TEXT,rev INTEGER,key TEXT,hash TEXT,at INTEGER,PRIMARY KEY(job,rev,key,hash));
CREATE TABLE inbox(job TEXT,rev INTEGER,firstId TEXT,ready INTEGER,
 count INTEGER,data TEXT,PRIMARY KEY(job,rev));
CREATE TABLE starts(run TEXT PRIMARY KEY,job TEXT,at INTEGER,keysJson TEXT,ended INTEGER);
CREATE INDEX rate ON starts(at);
CREATE TABLE quarantine(origin TEXT,id TEXT,raw TEXT,PRIMARY KEY(origin,id));
CREATE TABLE attention(id TEXT PRIMARY KEY,source TEXT,reason TEXT,at INTEGER);
CREATE TABLE watch_values(chain TEXT,k TEXT,value TEXT,PRIMARY KEY(chain,k));
```

After backfill add `CREATE UNIQUE INDEX one_wait ON jobs(source) WHERE kind!='ROUTINE' AND state IN ('Active','Ready','Admitting')`. Ready and Admitting are wait-only states. Enforce one pending wait proposal via a partial unique index on proposals(source) where action IN ('wait','watch','waitForNotification'). Use proposal stage Pending → Installing → deleted on success, failed install returns Pending. Internal inline installs also stage there, hidden from approval UI and discarded on crash. Record expectedWait as old ID or empty for none. During install buffer candidate matches by (job,rev). For same-ID edits install revision+1 alongside the old revision. Roll back incomplete installs on startup and restore desired subscriptions. `meta` holds generation. Inbox stores first wait result or batch with per-event timestamps. Retain receipts 25 h, starts 1 h. Trim seen as above. `attention` stores unresolved wait/access issues until acknowledged or replaced. Mark quiet only for successful scripts without ask, notice or nonblank output. Routine runs survive deletion, retain last 30 completed per routine as today, disclose retention in All runs. Delete terminal wait rows and their runs after completion/cleanup. Routine chat archive queries ChatDb independently.

- Backfill using the legacy parser before enabling dispatch. waitHop >0 → TIMER with existing source, hop, ID, due, elapsed/boot and model/off, chain=id, until=due+lateMs for old delivery (allow the existing late window, apply new bounds to successors). Discard expired/finished waits after resolving Running. Mark old wait runs routine=0. Backfill run name from the matching job and use revision 0 for unknown historical revisions. End paused legacy waits with an attention row. Keep latest active by rowid if malformed duplicates, flag others. Other plans → Time with NEW_PER_RUN, preserve IDs/revisions, wall consumption, failures and history. Pause explicit chatId routines for thread-mode review, never take over a personal chat. Drop obsolete wait-control proposals. Rebuild compatible pending routine proposals with fresh tokens and invalidate incompatible actions. Move malformed rows to quarantine, remove from live tables and show attention. Preserve existing chats as personal where historical origin/owner participation is ambiguous. Never infer ownership from title or run link alone.
- `filesDir/helm.db` ChatDb v2 → v3 (v1 first adds entries.shown as today). Use the v3 additions below. No cascading FKs. Update TABLES, REST, ChatDb.read/write/heads/skeleton, Lookup copy, Salvage retyping and WITHOUT fallback, Chat/Head/Entry, Chats.encode/decode, Sync.shared/merge and cached Store edits. JSON uses camelCase names. Preserve known origins when peers omit fields, earliest non-null promotion wins. Sync metadata with existing transcripts only. Verify durable chat write before linking sharedChat. Recover missing run links via boundary or origin ID.
- `noBackupFilesDir/scratch.db` unversioned → v1. Keep changes(chat,entry,k,value) for normal chats and timers. Add routine_values as below. Extend ScratchStore with native scope selection for scripts and model follow-ups alike. Watch checks and watch resumptions use watch_values in scheduled.db for atomic tick commit. Notification continuations use chat scratch. Reuse strict JSON validation, 64 keys, 128 KiB/value, 512 KiB live. No branch copying outside chat scope. Clear chain after terminal turn or cancel, routine on deletion. Sweep orphan scopes and unreferenced `noBackupFilesDir/bindings/<sha256>` on startup after reading live jobs and proposals. Defer irreversible cleanup until delete Undo expires.

```sql
-- helm.db v2 to v3
ALTER TABLE chats ADD COLUMN origin_routine_id TEXT;
ALTER TABLE chats ADD COLUMN origin_run_id TEXT;
ALTER TABLE chats ADD COLUMN promoted_at INTEGER;
ALTER TABLE entries ADD COLUMN routine_run_id TEXT;
CREATE INDEX routine_chats ON chats(origin_routine_id,promoted_at,updated_at DESC);
-- scratch.db v0 to v1
CREATE TABLE routine_values(job TEXT,k TEXT,value TEXT,PRIMARY KEY(job,k));
```

## 5. Outstanding work

Rename `HomeTab.SCHEDULED` to `ROUTINES` in Ui.kt. Keep **Chats | Routines | Skills**, tab search, MainActivity saved/deep-link job IDs and RunService.JOB routing. Migrate saved tab by stable string, accept old SCHEDULED. Replace scheduledListItems and Scheduled detail in Scheduled.kt. One dashboard projection combines JobAlarms flows, indexed history, access status, Chat heads and current Store.runs. Keep `Waiting.kt` for queued messages. No new home bar, category tabs, permanent warning banner or grid of cards.

| Nonempty section, in order | Rows and controls |
|---|---|
| Needs attention | All pending owner cards across chats including wait requests, latest unresolved errors, auto-pauses, alarm/access repairs, and actual ScreenOwnership.OnPhone or RecoveryRequired handoffs. Tap opens source card, affected detail or live chat with existing token-checked return/retry. Group common access issues. |
| Waiting chats | Title, condition and due/expiry, sorted by next check or expiry. Tap opens chat. Explicit Cancel by expected ID. Same state as inline WaitCard, Run now only for timers. |
| Active routines | Next time ascending, then notification sources by name with accepted match counts. Include current run state. |
| Paused | Reason and Resume or Review. Show a routine in only one status section, attention first. |
| All runs | Newest first by (at,id), indexed paging through all retained routine records, consecutive quiet runs folded with count and expand. Include finished one-offs and deleted routine labels. Open chat or run detail. Include a Routine chats archive link whenever unpromoted chats exist, even with zero retained runs. |

Search across all sections by title, app, trigger and approved task, including archived chats. No active count for waits, no empty sections. Empty after hydration offers **New chat** with a short example. Row tap inspects. Detail shows definition, bindings, next/last, thread, runs, Start fresh, Pause/Resume, Run now, Stop and Delete with explicit effects and snapshot Undo. Chat and dashboard share one token-checked JobCard review with expandable full code/check, exact scope, cadence, expiry, model/tool access and cost implications. No speculative “armed” message. More beside search exposes **Pause all routines**, immediately reflects cancellation and offers Undo restoring prior enabled set where still authorized, never replaying interrupted work.

Follow [UX manifesto](../UX_MANIFESTO.md) and [visual language](../VISUAL_LANGUAGE.md). Reuse PillSearch (56 dp), anchored More, ScrollAwayScaffold pinned for search, LayerTopBar for detail, SectionTitle and flat two-line rows. Opaque background, stationary insets once, stable keys, save scroll/query/selection across Back and folds. 16 dp rails, 24 dp standalone ≥600 dp, 16 per split pane. Minimum 48 dp targets, wrap actions at large type. Tinted LayerIcons, dynamic color, secondaryContainer selection, tertiary ambient state, tnum counts. TalkBack describes action and target. Update in-memory intent next frame, off-main IO/IPC, keep complete cached results, delay unknown-state indicator 120 ms, one progress indicator per operation. Inline plain-language errors with Retry. No re-sort under the thumb. Cancel is immediate and never counted as failure.

## 6. Temporary images

```js
const shot = ui.capture(productPhoto, {format:"png"})
copy(shot.path, "linux:/tmp/product.png")
ui.open(shot.path, {app:"Google Docs", action:"android.intent.action.SEND"})
```

This requests an import/share target. Verify the recipient and document visually. Sending an image does not guarantee insertion at the cursor.

1. Add `capture` to prelude, Tools.SCREEN_CALLS, Agent.act, Told and the UI guide. PHONE enabled, current Helm-owned hidden display only. No owner display, transfer, guest or stale screen. Omitted/null target = full frame. Resolve element/selector/number through prelude el and refresh by ref. Raw [left,top,right,bottom] is integer **screen pixels**, half-open, no pictureScale or look padding. Intersect partial overlaps, reject empty/inverted/stale. Options `{format:"png"|"jpeg"="png",quality?:1..100}`, quality JPEG only, default 92. Return `{path,mime,width,height,bytes,rect,expiresAt}`.
2. Reuse IHelmServer.previewAvailability and picture(screen,10000) as OCR does. Unknown waits up to 1 s for Visible. Fail on Unavailable, null, all-black/transparent frame, size mismatch or changed ownership/display/preview before commit. Never bypass protected content. Crop/encode off-main to a temporary file then rename atomically. No give/show, transcript attachment, MediaStore, shell file or shared storage. Limit 16 images and 32 MiB per execution. Delete partials on error.
3. `path` is an opaque `helm-cache:<uuid>` resolved by a live per-execution registry to `cacheDir/captures/<random-run>/<uuid>.png|.jpg`. Never trust a JS filesystem path. Reject wrong run, symlink, missing, expired or unregistered handles before generic URL/path handling. Sweep on normal/failed/cancelled run end, startup and 30 min hard TTL. Keep an already-shared file for at most 60 s after end for lazy readers, bounded by TTL. Record URI and deadline before granting, revoke and unlink on expiry or failed launch. Cache eviction may shorten lifetime. No implicit save fallback. Explicit shared-storage exports only at owner request through existing publish/copy paths.
4. Add only `<cache-path name="captures" path="captures/"/>` beside camera in helm_files.xml. Use existing unexported [FileProvider](https://developer.android.com/reference/androidx/core/content/FileProvider) `dev.mandel.layer.helm.files`. For a capture require one resolved app and exported matching component, VIEW default with data+type, SEND with EXTRA_STREAM URI and type. Reject extras/type overrides and ambiguous targets. Bypass Agent.index. Helm as provider owner grants exact URI READ to destination and to the confirmed shell launcher package for delegation. Never grant write, prefix or persistable access. Reuse HelmServer.open via fixed `am start -W --display` arguments `-n`, `-a`, `-t`, `--grant-read-uri-permission` and `-d` for VIEW or `--eu android.intent.extra.STREAM` for SEND. Preserve reserved/owner-app and arrival checks. Revoke only the shell package grant immediately after launch, recipient grant and any delegated grants at cleanup. No URI in logs. Verify actual receiver read on API 34–36. Fail closed if delegation is refused. No IHelmServer change for this path.
5. Branch before shell stat/cat in Agent.copyFile. Require PHONE and LINUX, resolve handle and pass private File to `Linux.put(id,file,path)` with exact length via descriptor. Preserve directory basename semantics. No reverse write into a handle. Reject capture scheme in other path consumers.
6. **Defer image paste.** Reject `ui.paste({image:path})` explicitly in prelude and native dispatcher, suggest share or Linux document editing. Keep text/html behavior unchanged. Shell-side ClipboardPaste snapshots only simple text, verifies a nonce and restores only while it still owns the clip. [Android's clipboard service](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/clipboard/ClipboardService.java) checks the writer's URI access, grants to eligible readers and revokes clipboard grants on replacement. Shell would need read permission to publish a URI ClipData. A separate explicit target grant could cover delayed reads after restore, but cannot force a focused editor to accept images, prevent other clipboard readers or guarantee restoration of rich prior clips. ACTION_PASTE success and the existing 200 ms sleep prove neither consumption nor insertion. Never silently put an image or its URI text on the shared clipboard.

## 7. Implementation and verification order

Land in order, keeping new producers disabled until their consumers pass. From android run affected `./gradlew :client:testDebugUnitTest :app:testDebugUnitTest :helm:testDebugUnitTest` tasks per phase, all three plus assembleDebug before device verification.

1. **Types and upgrades.** Golden ScheduleTest, JobStoreTest, ChatDbTest, SalvageTest, LookupTest and ScratchStoreTest fixtures for fresh, legacy, damaged, interrupted and repeated upgrades. Assert retained slots, no chat disappearance and no runnable malformed plans.
2. **Execution and threads.** Fake-clock ScheduledRunnerTest/WorkerTest for claim races, cancellation, interrupted effects, stale completion, time change, boot, pause all and exact-access isolation. Test promotion during shared run, detach, sync merge, trim/delete archive, pinned content changes, scope separation and local/cloud context bounds.
3. **Timers and probes.** BridgeTest and JsSessionTest for forged fields, guest and raw dispatcher calls, replacement failure, hop five, expiry behind owner, scratch rollback, infinite loop kill and 100 falsy ticks with zero inference calls. Instrument service death and JobScheduler deferral.
4. **Layer broker and settings.** Unit-test AccessModel, filter fixtures, redaction, reconnect, expiry, request denial, epoch change, generation replay, queue bounds and lost ack. Instrument UID rejection and settings return. Kill Helm and post unrelated notifications, verify process remains absent until a match or control event.
5. **Helm consumer.** Exercise drain/ack crash points, duplicate, out-of-order and post-cancel delivery, coalescing, rate limits, loops, three failures, revocation while busy and denied reports. Test API 34/35/36 with screen off, Doze, reboot, process death and missing Layer. Assert no background FGS attempt from JobServices.
6. **Dashboard and guides.** Projection and navigation tests for all sections, search, empty/loading, deep links, stale approvals, handoffs, Undo and 30k rows under concurrent writes. Update scheduled-jobs and notifications guides plus Tools prompts. Render both themes at 360/673 dp, landscape and large text. Inspect full frames and crops, Back, scrolling and TalkBack.
7. **Capture and handoff.** Test crop math, pixels, unavailable preview, cross-run denial, TTL/crash cleanup, Linux byte equality and ClipboardPaste regressions. Instrument VIEW/SEND to a fixture receiver with delayed reads, unrelated-app denial and post-revoke denial. Try Google Docs on device, verify actual imported image or report unsupported. Compare Downloads and MediaStore before/after. Update files-and-photos and using-apps guides.

## Trade-offs and release gates

- v1 prefers bounded local queues and best-effort scheduling. It cannot guarantee minute cadence, delivery during force-stop, or exactly-once external effects. Notification text screening can miss unfamiliar auth messages and exclude legitimate order numbers. Broad existing shell authority is independent of broker policy.
- Retain today's 30-run window per routine with explicit disclosure and independent chat archive. The proposed 24 h wait ceiling, rate limits and restricted HTTPS sample are reviewable defaults.
- Device gate concerns hidden-display URI delegation and target-specific import support. If the fixture fails, keep capture and Linux transfer enabled and withhold that share path pending an app-identity launch design. Do not fall back to public storage. No clipboard image support in v1.
