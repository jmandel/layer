How much each app is used, and when it was last opened.

- dumpsys usagestats > u.txt. The "In-memory daily stats", "weekly", "monthly" and "yearly" parts have a line per app: package=<name> totalTimeUsed="H:MM:SS" lastTimeUsed="YYYY-MM-DD HH:MM:SS".
- Today, longest first:
  awk '/In-memory daily/{d=1} /In-memory weekly/{d=0} d && /package=/ {print}' u.txt | sed -E 's/.*package=([^ ]+) totalTimeUsed="([^"]*)".*lastTimeUsed="([^"]*)".*/\2 \1 \3/' | grep -v '^00:00 ' | sort -r | head -15
  Times are MM:SS or H:MM:SS, so convert before you compare or add them up (js is easier).
- Never or long unused: take pm list packages -3 and look up lastTimeUsed in the yearly part. 1969 or 1970 means never.
- Say which period you used. Give app names, not package names.
