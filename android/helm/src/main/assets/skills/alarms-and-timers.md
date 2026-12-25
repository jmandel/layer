Make Clock ring, set a countdown or put a reminder on the calendar. For Helm to do work later, read scheduled-jobs.

- Alarm, with nothing shown: am start -a android.intent.action.SET_ALARM --ei android.intent.extra.alarm.HOUR 6 --ei android.intent.extra.alarm.MINUTES 40 --ez android.intent.extra.alarm.SKIP_UI true --es android.intent.extra.alarm.MESSAGE 'Train'
  It rings at the next 6:40. For certain weekdays add --eial android.intent.extra.alarm.DAYS 2,3,4,5,6 (1 is Sunday).
- Timer: am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH <seconds> --ez android.intent.extra.alarm.SKIP_UI true
- See, change, turn off or remove alarms: ui.open("android.intent.action.SHOW_ALARMS"). Read them there first, since the one asked for may exist already. dumpsys alarm shows only the next one.
- A reminder for a date: add a calendar event (calendar-and-people).
