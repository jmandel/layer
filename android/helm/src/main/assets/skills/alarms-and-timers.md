Android Clock alarms and countdown timers. Chat reminders and delays use guide("watches").

For recurring background jobs see guide("scheduled-jobs"). For dated events and calendar reminders see guide("calendar-and-people").

## Set timer (headless first)

Start a timer headlessly with `sh.run(...)` and `SKIP_UI true` — no need to open the Clock UI just to create a timer. Include `--es android.intent.extra.alarm.MESSAGE` when the owner names the timer.

```js
sh.run(["am", "start", "-a", "android.intent.action.SET_TIMER",
  "--ei", "android.intent.extra.alarm.LENGTH", "300",
  "--es", "android.intent.extra.alarm.MESSAGE", "Tea",
  "--ez", "android.intent.extra.alarm.SKIP_UI", "true"])
```

Verify a running timer headlessly via Clock's live notification or `dumpsys alarm` (compare `whenElapsed` ms with the first number in `/proc/uptime` × 1000). Fall back to `ui.open("android.intent.action.SHOW_TIMERS")` only if neither confirms it.

```js
print(notifications.recent("com.google.android.deskclock", 5))
print(sh(["dumpsys alarm | grep -i -C 3 TIMER_EXPIRED", "cat /proc/uptime"]))
```

## Check, pause, or adjust timers

- **Running timers (no UI needed):** Check `notifications.recent("com.google.android.deskclock", 5)` first. Active Google Clock timers expose background actions (`opensApp: false`) such as `"Pause"` and `"Add 1 min"` that can be triggered directly with `notifications.act(item, "Pause")` or `notifications.act(item, "Add 1 min")`.
- **Paused timers, deleting, or multiple timers:** Android has no headless API to list paused timers or delete a specific timer by ID. Open Clock on the hidden screen:

```js
ui.open("android.intent.action.SHOW_TIMERS")
```

Pause means running, Start means inactive. "45m Timer" is the original duration; "18:38" is time left. If the intent fails, find Clock with `print(apps("Clock"))` and open Timers.

## Alarms

Create a new alarm headlessly with `sh.run(...)` and `SKIP_UI true`. For weekdays add `--eial android.intent.extra.alarm.DAYS 2,3,4,5,6` (Sunday is 1).

```js
sh.run(["am", "start", "-a", "android.intent.action.SET_ALARM",
  "--ei", "android.intent.extra.alarm.HOUR", "6",
  "--ei", "android.intent.extra.alarm.MINUTES", "40",
  "--es", "android.intent.extra.alarm.MESSAGE", "Train",
  "--ez", "android.intent.extra.alarm.SKIP_UI", "true"])
```

To inspect, toggle, or delete existing alarms (or verify against duplicates/repeat days — `dumpsys alarm` only shows the next firing alarm), open Clock on the hidden screen:

```js
ui.open("android.intent.action.SHOW_ALARMS")
```
