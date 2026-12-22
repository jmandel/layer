Looking up and adding calendar events, and finding contacts.

Times are milliseconds. Now: $(date +%s)000. A date: date -d "2026-12-26 19:30" +%s (then add 000).
- What's on: content query --uri content://com.android.calendar/instances/when/<from>/<to> --projection title:begin:end:allDay:eventLocation:calendar_displayName --sort "begin ASC"
  Use instances, not events, or repeating ones are missed. All-day events are in UTC.
- Calendars you can write to: content query --uri content://com.android.calendar/calendars --projection _id:calendar_displayName:account_name:calendar_access_level   (500 and up)
- Add: content insert --uri content://com.android.calendar/events --bind calendar_id:i:<id> --bind title:s:'Dinner' --bind dtstart:l:<ms> --bind dtend:l:<ms> --bind eventTimezone:s:"$(getprop persist.sys.timezone)" --bind eventLocation:s:'Lucia'
  Then query it back. Look for clashes first.
- People: content query --uri content://com.android.contacts/data/phones --projection display_name:data1 --where "display_name LIKE '%Sam%'"
  Emails: content://com.android.contacts/data/emails, the same way.
If a name matches several people, use recent messages or calls to tell which, and ask only if it's still unclear.
