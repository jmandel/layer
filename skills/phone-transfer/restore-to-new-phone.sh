#!/usr/bin/env bash
# Restore sideloaded apps and state to a new phone from a staging dir laid out as:
#   apks/<pkg>/*.apk            installed with adb install -r (install-multiple for splits)
#   app-data/<pkg>-data.tar     run-as restore (debuggable builds only)
#   app-data/exports/*          in-app export files, pushed to /sdcard/Download for manual import
# Usage: restore-to-new-phone.sh NEW_SERIAL STAGING_DIR
set -uo pipefail
[ $# -eq 2 ] || { echo "usage: $0 NEW_SERIAL STAGING_DIR" >&2; exit 2; }
export ANDROID_SERIAL=$1; cd "$2"
adb get-state >/dev/null || { echo "device $1 not connected"; exit 1; }
echo "== $(adb shell getprop ro.product.model </dev/null)"

echo "== Installing APKs"
for d in apks/*/; do
  pkg=$(basename "$d")
  case "$pkg" in org.chromium.webapk.*) echo "skip $pkg (web app: reinstall from its site)"; continue;; esac
  set -- "$d"*.apk
  if [ $# -gt 1 ]; then adb install-multiple -r "$@" </dev/null; else adb install -r "$1" </dev/null; fi \
    || echo "   INSTALL FAILED: $pkg"
done

if [ -d app-data/exports ]; then
  echo "== Pushing export files to Download (import them in each app)"
  for f in app-data/exports/*; do adb push "$f" /sdcard/Download/ </dev/null; done
fi

echo "== Restoring private data of debuggable apps"
for t in app-data/*-data.tar; do
  [ -e "$t" ] || break
  p=$(basename "$t" -data.tar); echo "-- $p"
  # the app must have run once so its data dir exists
  adb shell "monkey -p $p -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 2; am force-stop $p" </dev/null
  adb push "$t" /data/local/tmp/restore.tar </dev/null
  adb shell "run-as $p tar xf /data/local/tmp/restore.tar -C /data/data/$p" </dev/null \
    && echo "   restored" || echo "   RESTORE FAILED: $p"
  adb shell rm -f /data/local/tmp/restore.tar </dev/null
done
echo "== Done. Delete export files from the phone's Download after importing."
