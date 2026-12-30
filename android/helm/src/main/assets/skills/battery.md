Battery drain, power estimates and background activity by app or UID.

## Power use

Compare the current charge with estimated consumption since charging. Check the dump's time window before attributing a drop.

```js
print(sh("dumpsys battery"))
print(sh("dumpsys batterystats --charged | sed -n '/Estimated power use/,/^$/p' | head -60"))
print(sh("dumpsys batterystats --history | grep -E '[0-9]{3} ' | head -200"))
```

Narrow history to the affected hours if the sample misses them. Screen use and weak signal can dominate. For foreground time see guide("screen-time").

## App activity

Verify the profile and all packages sharing the UID. For example, `u0a123` maps to 10123 in user 0. Substitute the confirmed package below.

```js
print(sh("pm list packages -U | grep -E 'uid:10123$'"))
print(sh("dumpsys batterystats --charged com.example.player | head -120"))
print(sh("dumpsys alarm | grep -A20 'Top Alarms'"))
print(sh("dumpsys jobscheduler | grep -c 'JOB.*com[.]example[.]player'"))
print(sh("dumpsys location | grep -A30 'Historical Aggregate' | grep -F com.example.player"))
```

Correlate partial wake locks, alarms, network use, sensors, screen-off GPS and foreground services with the drop. Job listings alone don't measure runtime. Report the strongest evidence in mAh, hours or wakeups and identify any gaps.

## Reduce drain

Only change the identified app when authorized. Restrictions may delay messages, alarms, health monitoring or Layer itself. Record the original mode and explain the tradeoff first.

Check background and location access with guide("app-permissions-and-health") and standby buckets with guide("settings"). Change one setting, verify it, give the exact undo and compare similar usage periods. Force-stopping interrupts work and the app can run again when reopened.
