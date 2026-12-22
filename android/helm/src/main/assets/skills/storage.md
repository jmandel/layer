Seeing what fills the phone and freeing space.

- Free: df -h /data
- Files by folder (toybox sort has no -h, so use kilobytes): du -k -d2 /sdcard 2>/dev/null | sort -rn | head -25
- Biggest files: find /sdcard -type f -size +50M -exec ls -ln {} + 2>/dev/null | sort -k5 -rn | head -25
- Apps (this part is filled in overnight, so it can be missing): dumpsys diskstats > d.txt ; then pair the "Package Names", "App Sizes", "App Data Sizes" and "Cache Sizes" lists by position in the program.
- Not opened lately: see the screen-time skill.
- Safe to clear: pm trim-caches 999G (every app's cache). Old APKs and .part files in /sdcard/Download.
- Exact duplicates: group files by size first, then md5sum only the groups.
- Move doubtful files to /sdcard/Helm-removed rather than deleting them, unless told to delete. Never touch DCIM originals without being asked.
Report what you freed, in GB, and where anything went.
