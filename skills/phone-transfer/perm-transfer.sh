#!/usr/bin/env bash
# Copy runtime permissions, "allow" appops and battery exemptions from one phone to another.
# Usage: perm-transfer.sh OLD_SERIAL NEW_SERIAL PACKAGES_FILE   (one package name per line)
set -uo pipefail
[ $# -eq 3 ] || { echo "usage: $0 OLD_SERIAL NEW_SERIAL PACKAGES_FILE" >&2; exit 2; }
OLD=$1; NEW=$2
for p in $(grep -vE '^\s*(#|$)' "$3"); do
  echo "== $p"
  perms=$(adb -s "$OLD" shell "dumpsys package $p" </dev/null 2>/dev/null | grep -E '^\s+[a-zA-Z0-9_.]+: granted=true' | sed 's/^\s*//; s/:.*//' | sort -u)
  for perm in $perms; do
    r=$(adb -s "$NEW" shell "pm grant $p $perm" </dev/null 2>&1)
    [ -z "$r" ] && echo "  grant $perm: OK" || echo "  grant $perm: skipped"
  done
  ops=$(adb -s "$OLD" shell "appops get $p" </dev/null 2>/dev/null | grep ': allow' | sed 's/:.*//')
  for op in $ops; do
    adb -s "$NEW" shell "appops set $p $op allow" </dev/null 2>/dev/null && echo "  appop $op=allow: OK"
  done
  if adb -s "$OLD" shell 'dumpsys deviceidle whitelist' </dev/null 2>/dev/null | grep -q ",$p,"; then
    adb -s "$NEW" shell "dumpsys deviceidle whitelist +$p" </dev/null >/dev/null 2>&1 && echo "  battery-unrestricted: OK"
  fi
done
