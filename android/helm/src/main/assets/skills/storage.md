Phone storage, large files, duplicates, cache cleanup and measured space freed.

## Measure

Check available space on the same filesystem before and after cleanup. Use KiB for numeric sorting. Parent directories include their children, so avoid summing overlapping rows.

```js
print(sh("df -k /data"))
print(sh("du -k -d2 /sdcard/ | sort -rn | head -25"))
print(sh("find /sdcard/ -type f -size +50M -exec ls -ln {} + | sort -k5,5rn | head -25"))
```

Permission errors make results incomplete. Treat paths as data and quote them safely. For specific files and photos see guide("files-and-photos").

## Apps

Check the age and completeness of disk statistics. They can be missing or stale until the overnight update. Pair package names and byte counts by array position only if all lengths match.

```js
const arrays = {}
for (const line of sh("dumpsys diskstats").split("\n")) {
  const m = line.match(/^\s*(Package Names|App Sizes|App Data Sizes|Cache Sizes):\s*(\[.*\])\s*$/)
  if (m) arrays[m[1]] = JSON.parse(m[2])
}
const names = arrays["Package Names"]
const sizes = ["App Sizes","App Data Sizes","Cache Sizes"].map(k => arrays[k])
if (!names || sizes.some(a => a?.length !== names.length)) throw Error("Incomplete disk statistics")
print(names.map((pkg,i) => ({pkg,app:sizes[0][i],data:sizes[1][i],cache:sizes[2][i]}))
  .sort((a,b) => b.data-a.data).slice(0,15))
```

Cache may be included in data. For last use see guide("screen-time"). Size and inactivity alone cannot authorize removal.

## Duplicates

Confirm which copy to keep. Group by byte size, compare checksums only within groups and verify contents before removal. Never touch DCIM originals without an explicit request.

```js
print(sh("sha256sum /sdcard/Download/example.pdf /sdcard/Documents/example.pdf"))
```

For reversible cleanup move doubtful files to `/sdcard/Helm-removed` with unique names. Verify each move and record its original path for restoration. Report bytes moved and the destination. Moving on the same filesystem frees no space.

## Free space

Confirm the cleanup scope. Cache trimming can affect every app and cause downloads later. The argument is a target for free space. Use this aggressive example only for an authorized device-wide cache trim.

```js
print(sh("df -k /data"))
print(sh("pm trim-caches 999G"))
print(sh("df -k /data"))
```

Delete only approved, verified files. Check old APKs and partial downloads for active use first. Leave DCIM originals untouched unless explicitly requested. After deletion verify the paths and remeasure. Report net GB freed as the increase in available KiB × 1024 / 1,000,000,000. Report any decrease or measurement uncertainty honestly and list moved bytes separately.
