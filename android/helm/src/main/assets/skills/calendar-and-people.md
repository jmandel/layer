Looking up and adding calendar events, and finding contacts.

Times are milliseconds. Now: $(date +%s)000. A date: date -d "2026-12-26 19:30" +%s (then add 000).
- What's on: content query --uri content://com.android.calendar/instances/when/<from>/<to> --projection title:begin:end:allDay:eventLocation:calendar_displayName --sort "begin ASC"
  Use instances, not events, or repeating ones are missed. All-day events are in UTC.
- Calendars you can write to: content query --uri content://com.android.calendar/calendars --projection _id:calendar_displayName:account_name:calendar_access_level   (500 and up)
- Add: content insert --uri content://com.android.calendar/events --bind calendar_id:i:<id> --bind title:s:'Dinner' --bind dtstart:l:<ms> --bind dtend:l:<ms> --bind eventTimezone:s:"$(getprop persist.sys.timezone)" --bind eventLocation:s:'Lucia'
  Then query it back. Look for clashes first. It has to be a calendar the owner uses; if there's none to write to, say so instead of making one.
  Repeating: leave out dtend and bind duration:s:PT15M and rrule:s:'FREQ=WEEKLY;INTERVAL=2;BYDAY=TU;COUNT=6'. A reminder: content insert --uri content://com.android.calendar/reminders --bind event_id:i:<id> --bind minutes:i:10 --bind method:i:1. Read the dates back from instances.
- People: content query --uri content://com.android.contacts/data/phones --projection display_name:data1 --where "display_name LIKE '%Sam%'"
  Emails: content://com.android.contacts/data/emails, the same way.
- Add a person: make the entry, find its id, then add each part.
  sh("content insert --uri content://com.android.contacts/raw_contacts --bind account_type:n: --bind account_name:n:"); const id = sh("content query --uri content://com.android.contacts/raw_contacts --projection _id --sort '_id DESC'").match(/_id=(\d+)/)[1];
  const add = (kind, binds) => sh(`content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:${id} --bind mimetype:s:vnd.android.cursor.item/${kind} ${binds}`);
  add("name", "--bind data1:s:'Sam Ortiz'"); add("phone_v2", "--bind data1:s:'555-0100' --bind data2:i:2"); (1 home, 2 mobile, 3 work)  add("email_v2", "--bind data1:s:'sam@example.com' --bind data2:i:2"); (1 home, 2 work)  add("contact_event", "--bind data1:s:'1990-05-02' --bind data2:i:3"); (3 birthday)  add("note", "--bind data1:s:'...'");
  To put them in the owner's account, give the raw contact the account_type and account_name their other contacts have. Read it back: content query --uri content://com.android.contacts/data --where "raw_contact_id=<id>" --projection _id:mimetype:data1:data2. Change a part: content update --uri content://com.android.contacts/data --bind data1:s:'...' --where "_id=<data id>".
If a name matches several people, use recent messages or calls to tell which, and ask only if it's still unclear.
