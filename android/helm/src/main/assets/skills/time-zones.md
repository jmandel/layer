Date and time zone conversion, DST transitions and phone clock checks with Android date and Python zoneinfo.

## Phone time zone

With phone access, read the device zone and clock together before interpreting "today" or "tomorrow". Confirm whether the owner means the device zone or a destination zone.

```js
print(sh("getprop persist.sys.timezone"))
print(sh("date '+%Y-%m-%d %H:%M:%S %Z (%z)'"))
```

The displayed offset applies at that instant. Check the zone again for travel or a clock change. Include the exact date and zone in the answer.

## Convert zones

Helm's QuickJS runtime does not ship `Intl.DateTimeFormat`. Compute timestamps in code rather than mental math. `Date.parse` returns epoch milliseconds; `date +%s` returns epoch seconds (multiply by 1000 only once). With phone access, Android's `date` handles IANA `TZ=` zones directly:

```js
print(sh("TZ=America/New_York date -d @1793514600 '+%F %T %Z %z'"))
print(sh("TZ=America/Chicago date -d @1793514600 '+%F %T %Z %z'"))
print(Number(sh("date -d '2026-12-26 19:30' +%s").trim()) * 1000)
```

When Linux is available (or phone access is off), use Python `zoneinfo` for multi-zone or DST conversions. Otherwise report UTC and flag any unresolved local conversion.

```js
print(linux(`python3 - <<'PY'
from datetime import datetime, timezone
from zoneinfo import ZoneInfo
instant = datetime(2026, 11, 1, 6, 30, tzinfo=timezone.utc)
for zone in ("America/New_York", "America/Chicago", "UTC"):
    print(zone, instant.astimezone(ZoneInfo(zone)).strftime("%Y-%m-%d %H:%M %Z %z"))
PY`))
```

## Pitfalls

Never hardcode Eastern time as UTC−5. Spring gaps skip local times and fall overlaps repeat them. Resolve ambiguous local input before writing. Round-trip the instant and report the exact date, time and IANA name or zone abbreviation. Tomorrow at the same hour can differ from 24 hours later.

Helm recurring wall times follow the phone zone, skip gaps and use the first offset in overlaps. See guide("scheduled-jobs"). For calendar dates see guide("calendar-and-people"). For Clock alarms see guide("alarms-and-timers").
