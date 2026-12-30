---
name: helm-phone-dev
description: Inspect, debug, test, build, and safely deploy Layer and Helm on a connected Android phone over Layer's Remote Agent Door (`layer phone`) and `tools/helm-chats`. Use when pulling live Helm chat transcripts/traces, checking scheduled routines/triggers, running live phone checks, or building and installing signed Layer/Helm release APKs.
---

# Layer & Helm Phone Debugging and Deploy

Playbook for live inspection, testing, and signed release deployment of **Layer** (`dev.mandel.layer`) and **Helm** (`dev.mandel.layer.helm`) over Layer's Remote Agent Door (`layer phone`).

> **Public-repo privacy rule:** Never record device serials, Tailscale/LAN IPs, account emails, API keys, or copies of owner chats/traces in this repository or in local scratch files. Inspect live owner chats only when asked, and keep no copies.

## 1. Locate the active repo and tools

Resolve tooling from the active Layer checkout (or worktree) rather than hardcoding paths:

```bash
REPO="$(git rev-parse --show-toplevel)"
# Key tools inside $REPO/tools/:
#   tools/helm-chats         — inspect Helm chats, traces, pictures, jobs; ask/cleanup
#   tools/helm-calls         — call audio diagnostics; list/show/pull/analyze
#   tools/helm-try           — run an external agent against Helm's tools on the phone
#   tools/battery-audit.py   — read-only batterystats audit
#   tools/build-release-apks — release APK build helper
```

Verify the phone is connected through Remote Agent Door:

```bash
layer phone status
```

## 2. Live phone inspection (`layer phone` & `tools/helm-chats`)

### Important gotchas
- **Use `layer phone ...`, not vault `layer ls`:** Commands that touch the local Layer store (like `layer ls`) may prompt for a FIDO2/YubiKey PIN + touch. Do not invoke them when you only need phone access.
- **No `run-as` on signed release APKs:** Production builds of `dev.mandel.layer.helm` are non-debuggable, so `run-as dev.mandel.layer.helm` will fail. Use `tools/helm-chats` (which reads through Helm's shell-UID-guarded `ServerProvider` content provider) instead.
- **No `grep -c` footgun in `&&` chains:** `grep -c` exits with status `1` when the match count is `0`. Append `|| true` when capturing counts.

### Common `tools/helm-chats` commands

```bash
"$REPO/tools/helm-chats"                  # list chats, newest first (index, timestamp, entries, id, title)
"$REPO/tools/helm-chats" show 1           # readable transcript + model/tool traces for newest chat
"$REPO/tools/helm-chats" show <chatId> 4000  # larger per-tool truncation limit
"$REPO/tools/helm-chats" json <n|chatId>  # full chat JSON (entries, carry, traces)
"$REPO/tools/helm-chats" jobs             # routines (plans), triggers, issues, recent runs
"$REPO/tools/helm-chats" jobs --json      # machine-readable routines/triggers dump
"$REPO/tools/helm-chats" picture <picId>  # save a tool screenshot to <picId>.webp
```

Interactive testing & cleanup (only when explicitly requested by the owner):

```bash
"$REPO/tools/helm-chats" ask --model <selector> "<prompt>" [chatId]
"$REPO/tools/helm-chats" purge <n|chatId>       # permanently purge chat + linked routine triggers/runs
"$REPO/tools/helm-chats" dismiss <triggerId>    # dismiss an open/attention trigger
"$REPO/tools/helm-chats" clear-history [jobId]  # clear orphaned completed history
```

Other useful `layer phone` primitives:

```bash
layer phone shell "<cmd>"           # run shell command on phone
layer phone screencap - > out.png   # capture current phone display
layer phone pull <remote> <local>   # pull file ('-' for stdout)
layer phone push <local> <remote>   # push file
```

## 3. Running tests and building signed release APKs

Ensure `ANDROID_HOME` points to the local Android SDK (or `android/local.properties` defines `sdk.dir`).

### Unit tests

```bash
cd "$REPO/android"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}" ./gradlew \
  :app:testDebugUnitTest --tests "dev.mandel.layer.inference.*" \
  :helm:testDebugUnitTest
```

### Build & verify signed release APKs

Layer's `:layer-signing` plugin automatically signs release APKs with the Layer release key + lineage. Always verify signatures before installing — **never** uninstall a layer-signed app or attempt to install a debug-signed APK over it (that loses app data and Android Keystore keys).

```bash
cd "$REPO/android"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}" ./gradlew :app:assembleRelease :helm:assembleRelease

APKSIGNER="$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -n 1)"
"$APKSIGNER" verify --verbose app/build/outputs/apk/release/app-release.apk | grep -E "Verifies|Verified using|Number of signers"
"$APKSIGNER" verify --verbose helm/build/outputs/apk/release/helm-release.apk | grep -E "Verifies|Verified using|Number of signers"
```

Expected output for each APK: `Verifies`, `APK Signature Scheme v3: true`, `Number of signers: 1`.

## 4. Safe deployment to the phone

1. **Check that Helm is idle before installing** (never run `am force-stop dev.mandel.layer.helm`, and do not interrupt an active `RunService` run):

```bash
active=$(layer phone shell "dumpsys activity services dev.mandel.layer.helm" | grep -c "RunService" || true)
echo "RUN_SERVICE_ACTIVE=$active"
```

Proceed only when `RUN_SERVICE_ACTIVE=0`.

2. **Install Layer first (if `:app` changed), then Helm:**

```bash
layer phone install "$REPO/android/app/build/outputs/apk/release/app-release.apk"
```

> **Reconnect note:** Updating `dev.mandel.layer` restarts Remote Agent Door for ~2–3 seconds, so `layer phone install` may report `phone disconnected` right at 100%. Run `layer phone status` until the phone is back, re-check `RunService == 0`, then install Helm:

```bash
layer phone status
layer phone install "$REPO/android/helm/build/outputs/apk/release/helm-release.apk"
```

3. **Verify installed timestamps:**

```bash
layer phone shell "dumpsys package dev.mandel.layer | grep -E 'versionName|lastUpdateTime'; dumpsys package dev.mandel.layer.helm | grep -E 'versionName|lastUpdateTime'"
```
