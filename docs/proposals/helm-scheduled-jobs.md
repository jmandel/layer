# Scheduled jobs in Helm

Owner revision, 2026-12-25.

**Let Helm do it later on this phone.** For a tap in Claude at 2:49 AM the
owner needed a Linux machine, Tailscale and `layer phone shell`. The phone
already has the clock, the app and the signed-in session.

Save a script when the steps are known. Ask a model when there's a decision
to make. Both use Helm's normal tools, including shell, Linux, HTTP and the
hidden screen. The owner approves the job once, including any actions it
can take. There's no separate permission per tap. **Only approve work you'd
trust Helm to do while you're away.** For an action that must happen once,
check the state before acting and verify the result. An interrupted tap may
already have gone through.

## From a chat

Helm has one general tool, `js`. Its prelude gains `schedule`. Kotlin checks
the request and calculates the dates. The guide is `scheduled-jobs`.
Clock alarms, countdowns and calendar reminders stay in `alarms-and-timers`.

```js
schedule.add({
  name: "Morning brief",
  when: { weekdays: "07:00" }, lateSeconds: 600,
  ask: { prompt: "Summarize yesterday's Helm chats. Flag unfinished work.",
         off: ["SCREENS", "COMMANDS", "LINUX"], memory: true }
})

schedule.add({
  name: "Check the build",
  when: { everySeconds: 3600 },
  js: { code: `
    const build = JSON.parse(http("https://build.example/status"))
    if (build.failed) {
      notify("Build failed", "Open Helm for details")
      ask("Explain the failed checks", build.errors)
    }` }
})
```

The endpoint is illustrative. Supply exactly one of `ask` and `js`.

- `ask` starts a fresh titled chat, or appends to an explicit idle `chatId`.
  A missing or busy target fails that occurrence. Optional `model` specifies
  `accountId` and `modelId`. Use the creating chat's model otherwise.
  Normal chat usage and `spent` tracking apply. The owner manages spending
  through providers and keys. Only set `maxSteps` if a turn limit is wanted.
- `js` uses a fresh QuickJS engine. No model unless the script requests one
  follow-up with `ask(prompt, data)`. Run that after successful script exit.
  Treat data as untrusted. `notify(title, body)` requests a local notice.
  Scripts may themselves send data or spend money through other services.
- Inherit disabled tools from the creating chat. Job `off` and target chat
  restrictions can narrow access. Memory defaults off. Opt in with
  `memory: true` for notes, learned skills and cross-chat queries. Like
  ordinary chats, tool groups describe the direct calls Helm offers.
  Shell and app screens have broad access of their own.

| Call | Meaning |
|---|---|
| `schedule.add(spec)` | Propose a job. Include an existing id to propose a replacement |
| `schedule.list()`, `schedule.get(id)` | Inspect this chat's jobs |
| `schedule.pause(id)`, `schedule.resume(id)` | Suspend future fires or schedule the next future slot |
| `schedule.remove(id)` | Delete the job and local history. Leave chats alone |
| `schedule.runNow(id)` | Run a recurrence separately or consume a one-shot early |

**The model proposes, the owner arms.** Show pending changes in the creating
chat. The card shows name, schedule, next local time, late window, tools,
model and expandable full prompt or script. Schedule / Cancel acts on exactly
that proposal. An edit leaves the old definition in force until accepted.
Reject mutations from scheduled runs, their follow-ups and guests in Kotlin,
even through direct `_call`. No approval through intents or notifications.

## Times and missed work

- One-shot `{at: "2026-12-26T02:49:00-06:00"}` or epoch milliseconds fixes
  an instant. `{inSeconds: 90}` counts elapsed time from approval. Save a
  wall-clock fallback for reboot.
- `{daily: "02:49"}`, `{weekdays: "07:00"}` (Mon–Fri) and
  `{weekly: {days: ["MO","TH"], time: "18:00"}}` follow the phone's local
  zone. Compute each date in java.time. Skip missing times in spring. Take
  the earlier instant in autumn. Consume a local date at most once even
  across travel or clock changes.
- `{everySeconds: 3600}` is approximate, at least 15 minutes. Coalesce
  delayed checks. Never replay a backlog.
- For timed jobs `lateSeconds` defaults to 60. If Android wakes Helm at
  2:50 for 2:49, record Missed. Within the window an unclaimed slot can
  still run after recovery. The window governs admission. Opening Claude,
  finding a control and finishing the work take additional time.
- One run per job, including Run now. Stop on the run deadline. Three
  consecutive failures pause a recurring job. Success resets the streak.
  Deliberate Stop does not count. Stop cannot undo work already sent.

## Android 16 and 17

Helm targets API 35. For a timed action requested by the owner the
[exact alarm exemption](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
allows a foreground start. [specialUse](https://developer.android.com/develop/background-work/services/fgs/service-types)
describes RunService. It confers no independent start right.

1. Check `canScheduleExactAlarms()`. Offer Alarms & reminders in Settings
   for `SCHEDULE_EXACT_ALARM`. No shell override or `USE_EXACT_ALARM`.
   [Revocation stops the app and cancels alarms](https://developer.android.com/develop/background-work/services/alarms).
   Show blocked jobs and repair on grant.
2. Arm only the next `setExactAndAllowWhileIdle` per job, with an immutable
   explicit broadcast identified by job, revision and slot. Use RTC_WAKEUP
   for dates and ELAPSED_REALTIME_WAKEUP for delays.
   [Doze may throttle or reorder deliveries](https://developer.android.com/reference/android/app/AlarmManager#setExactAndAllowWhileIdle(int,%20long,%20android.app.PendingIntent)).
3. The private receiver takes a 10 s partial wake lock and uses
   [goAsync](https://developer.android.com/develop/background-work/background-tasks/broadcasts)
   for a short IO handoff. Claim, re-arm, start RunService and finish the
   broadcast. No model or phone setup in the receiver. Promote immediately
   with “Starting scheduled job”. Hold the service through pending starts,
   scripts and chats. The existing 400 ms idle check alone can lose a cold
   start. Record start failures and release the lock even on error.
4. Periodic [JobScheduler](https://developer.android.com/reference/android/app/job/JobInfo.Builder#setPeriodic(long))
   work owns its own lifetime under JobService. Cancel on system stop.
   [Android 16 quotas](https://developer.android.com/about/versions/16/behavior-changes-all)
   and [Doze](https://developer.android.com/training/monitoring-device-state/doze-standby)
   can defer or interrupt it. Don't launch a second foreground service.
5. Repair after BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED,
   MY_PACKAGE_REPLACED, exact alarm access grant and app resume.
   [Credential-encrypted files](https://developer.android.com/privacy-and-security/direct-boot)
   require first unlock after reboot. After [force-stop](https://developer.android.com/about/versions/15/behavior-changes-all)
   expect silence until the owner reopens Helm.

The phone may be locked after first unlock. HelmServer (uid 2000) provides
the hidden VirtualDisplay. Phone.connect tries the running server then
LayerShell.start. After reboot the Layer helper may need Wireless debugging
again. Report missing phone control when a call needs it. Local JS and
on-phone models can work offline. Cellular may suffice for cloud work.
Bound the offline wait. The target app may itself require a network, unlock
or sign-in. A particular app working while locked still needs testing.

## Storage and controls

Keep definitions, pending changes and the last 30 outcomes per job in private
SQLite under noBackupFilesDir. Claim the unique (job, slot) and advance the
schedule in one transaction. Check revision and single-flight there. Mark
an abandoned claim interrupted on process restart. **Lose a run before
risking a duplicate.** AlarmManager, SQLite and another app can't commit
together. Reconcile after a gap between saving and arming.

No job namespace in Layer. Branching or syncing a chat cannot arm a second
phone. Ordinary run chats sync as usual. Tool arguments in the creating
chat can include the script, and model prompts and answers may sync.
Keep secrets out of definitions.

Home → ⋮ → Scheduled follows [Pattern C](../VISUAL_LANGUAGE.md#top-chrome--header-grammar)
with a 56 dp scroll-away bar. Show Active, Paused and Finished, next local
time, last outcome and history with script output or a chat link. Offer
Pause / Resume, Run now, Stop and Delete. Notify on misses, failures,
auto-pause and model results. Successful scripts stay quiet unless asked.
If notifications are disabled the record remains in Scheduled.

## Verification

Run `:helm:testDebugUnitTest` for calendar transitions, duplicate delivery,
recovery, explicit limits, tool access, escalation and Stop. On dedicated
API 36 and 37 emulators, test a real cold alarm after first unlock with
a fixture app and tap counter. Inspect `dumpsys alarm`, force Doze, verify
one tap and release of the display and locks, then undo forced idle.
Repeat with access revoked and restored, a missing helper, no network,
a reboot across fire time, time travel and an update. Synthetic broadcasts
don't establish that Android grants the foreground start.
