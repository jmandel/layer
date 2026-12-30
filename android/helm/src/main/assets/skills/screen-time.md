App screen time, foreground usage rankings and last-used dates.

## Daily usage

Check the reported daily interval before calling it “today”. Rank foreground time numerically across MM:SS and H:MM:SS values. The first column is seconds.

```js
print(sh(`dumpsys usagestats | awk '
  /In-memory daily/ {daily=1}
  /In-memory weekly/ {daily=0}
  daily && /package=/ && /totalTimeUsed="/ {
    p=$0; sub(/.*package=/,"",p); sub(/[ "].*/,"",p)
    t=$0; sub(/.*totalTimeUsed="/,"",t); sub(/".*/,"",t)
    n=split(t,a,":")
    sec=(n==3)?a[1]*3600+a[2]*60+a[3]:(n==2)?a[1]*60+a[2]:0
    if(sec>0) printf "%d\\t%s\\t%s\\n",sec,t,p
  }' | sort -rn | head -15`))
```

If empty, inspect the device's headings and format. Use one interval at a time. Weekly, monthly and yearly totals overlap. Report the window and app names. Foreground time alone cannot explain battery drain. See guide("battery").

## Last used

Verify the app and observation period. `lastTimeUsed` is a timestamp while `totalTimeUsed` measures accumulated usage. A missing row or 1969/1970 timestamp gives no reliable last use.

```js
print(sh("pm list packages -3"))
print(sh(`dumpsys usagestats | awk '/In-memory yearly/{y=1} y && /package=/ && /lastTimeUsed=/ {print}' | head -20`))
```

Match the exact installed packages against yearly records, narrowing the sample as needed. Inactivity alone never authorizes deletion. For space usage see guide("storage").
