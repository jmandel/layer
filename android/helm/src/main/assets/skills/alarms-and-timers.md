Setting alarms, timers and reminders.

- Alarm, with nothing shown: am start -a android.intent.action.SET_ALARM --ei android.intent.extra.alarm.HOUR 6 --ei android.intent.extra.alarm.MINUTES 40 --ez android.intent.extra.alarm.SKIP_UI true --es android.intent.extra.alarm.MESSAGE 'Train'
  It rings at the next 6:40. For certain weekdays use the Clock app.
- Timer: am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH <seconds> --ez android.intent.extra.alarm.SKIP_UI true
- Check: dumpsys alarm | grep -A3 "Next alarm clock"   shows only the next one.
- Remove or change one: in the Clock app.
- A reminder for a date: add a calendar event (calendar-and-people).
