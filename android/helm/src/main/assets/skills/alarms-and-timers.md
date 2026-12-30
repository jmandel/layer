Android Clock alarms and countdown timers. Chat reminders and delays use guide("watches").

For recurring background jobs see guide("scheduled-jobs"). For dated events and calendar reminders see guide("calendar-and-people").

## Check timers

```js
ui.open("android.intent.action.SHOW_TIMERS")
```

Read the matching timer and answer immediately. Pause means running, Start means inactive. “45m Timer” is the original duration. “18:38” means about 18 minutes left when checked. If the intent fails, find Clock with `print(apps("Clock"))` and open Timers.

For a running timer only, compare `whenElapsed` in milliseconds with the first uptime number in seconds × 1000. An empty match is inconclusive.

```js
print(sh(["dumpsys alarm | grep -i -C 3 TIMER_EXPIRED", "cat /proc/uptime"]))
```

## Set timer

Check existing timers and confirm the requested duration in seconds. This example starts five minutes.

```js
print(sh("am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH 300 --ez android.intent.extra.alarm.SKIP_UI true"))
ui.open("android.intent.action.SHOW_TIMERS")
```

Verify the running countdown before reporting success or retrying.

## Alarms

Check Clock first for duplicates, local time and repeat days. Match the label and time before changing, disabling or deleting an alarm. The system alarm dump may show only the next one.

```js
ui.open("android.intent.action.SHOW_ALARMS")
```

For the next 06:40, use the example below. For weekdays add `--eial android.intent.extra.alarm.DAYS 2,3,4,5,6` (Sunday is 1). Verify the enabled alarm and its next occurrence in Clock before retrying.

```js
print(sh("am start -a android.intent.action.SET_ALARM --ei android.intent.extra.alarm.HOUR 6 --ei android.intent.extra.alarm.MINUTES 40 --ez android.intent.extra.alarm.SKIP_UI true --es android.intent.extra.alarm.MESSAGE 'Train'"))
ui.open("android.intent.action.SHOW_ALARMS")
```
