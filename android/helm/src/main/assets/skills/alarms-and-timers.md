Check active timers or alarms, make Clock ring, set a countdown or put a reminder on the calendar. For Helm to do work later, read scheduled-jobs.

- Time left on a timer: use ui.open("android.intent.action.SHOW_TIMERS"). Read the remaining countdown on the returned screen and answer immediately ("2h Timer" is the duration; "28:37" is 28 minutes 37 seconds left; note paused timers separately). Give approximate remaining time (e.g. "about 28 minutes left when I checked"). If that intent fails, print(apps("Clock")), open Clock and tap Timers.
- Shell fallback for an active running timer: print(sh("dumpsys alarm | grep -i -C 3 TIMER_EXPIRED")) and compare whenElapsed (ms) to uptime from sh("cat /proc/uptime"). Device-specific and may omit paused timers; an empty match doesn't prove there are no timers.
- Alarm, with nothing shown: am start -a android.intent.action.SET_ALARM --ei android.intent.extra.alarm.HOUR 6 --ei android.intent.extra.alarm.MINUTES 40 --ez android.intent.extra.alarm.SKIP_UI true --es android.intent.extra.alarm.MESSAGE 'Train'
  It rings at the next 6:40. For certain weekdays add --eial android.intent.extra.alarm.DAYS 2,3,4,5,6 (1 is Sunday).
- Timer: am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH <seconds> --ez android.intent.extra.alarm.SKIP_UI true
- See, change, turn off or remove alarms: ui.open("android.intent.action.SHOW_ALARMS"). Read them there first, since the one asked for may exist already. dumpsys alarm shows only the next one.
- A reminder for a date: add a calendar event (calendar-and-people).
