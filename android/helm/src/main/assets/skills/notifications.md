Reading, summarising and handling notifications.

- Everything showing now: dumpsys notification --noredact | grep -E "NotificationRecord\(|android.title=|android.text=|android.bigText=|when=" | cut -c1-400
  Each NotificationRecord line has pkg=, id and key=. The lines after it belong to it.
- Recently dismissed: the "Notification history" and "Archive" parts of the same dump.
- Snooze: cmd notification snooze --for <ms> '<key>'
- Do not disturb: cmd notification set_dnd priority|alarms|none|off
- Turn an app's off: cmd appops set <package> POST_NOTIFICATION ignore (undo: allow)
- To reply or act on one, open the app itself.
When you summarise, lead with what needs the owner, group the rest by app, and leave out ongoing ones such as music and sync.
