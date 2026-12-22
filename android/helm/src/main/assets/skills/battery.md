Finding what drains the battery, and fixing it.

1. Now: dumpsys battery ; dumpsys batterystats --charged | sed -n '/Estimated power use/,/^$/p' | head -60
   UIDs appear as u0a123. Names: pm list packages -U | grep "uid:10123" (u0a123 = 10123).
2. When it fell: dumpsys batterystats --history | grep -E "[0-9]{3} " | head -200, or write it to a file and look at the hours in question.
3. Why: dumpsys batterystats --charged <package> | head -120 (wake locks, jobs, sensors, network, foreground service time).
   Alarms: dumpsys alarm | grep -A20 "Top Alarms". Location: dumpsys location | grep -A30 "Historical Aggregate". Jobs: dumpsys jobscheduler | grep -c "JOB.*<package>".
4. Judge by what's unusual: long partial wake locks, GPS with the screen off, thousands of alarms, a foreground service nobody needs. Screen and signal are normal costs; say so if they're the answer.
5. Fix the smallest thing that works, and note the old value:
   cmd appops set <package> RUN_ANY_IN_BACKGROUND ignore      (undo: allow)
   am set-standby-bucket <package> restricted                  (see: am get-standby-bucket <package>)
   cmd appops set <package> COARSE_LOCATION foreground ; the same for FINE_LOCATION
   am force-stop <package> stops it only until it's next opened.
   Don't restrict messaging, alarm, health or Layer apps without being asked.
6. Report the cause with its number (hours, mAh, count), the fix, and how to undo it.
