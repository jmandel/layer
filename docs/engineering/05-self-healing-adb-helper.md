# 5. Self-Healing Wireless ADB Helper & Remote Agent Door

Layer provides privileged on-device shell capabilities (`uid 2000`) to two distinct consumers: **Remote Agent Access** (an explicit, user-timed outbound tunnel) and **Helm** (virtual displays, Linux VM bridging, and telephony audio tooling via [`ShellService.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/ShellService.kt)). Because Android deliberately tears down Wireless Debugging across reboots and network transitions, making this helper feel effortless—without ever fighting the user or opening remote access uninvited—requires treating bootstrap as a transactional state machine.

---

## 1. Why Wireless Debugging Drops (and What Survives)

Android's Wireless Debugging daemon (`_adb-tls-connect._tcp`) has three operational quirks that break naive ADB-based helpers:

1. **Cold-start requires physical Wi-Fi.** Even when *Wireless debugging* is toggled on in Developer options, Android stops advertising and listening on cellular (5G/LTE), and frequently suspends it until a Wi-Fi SSID is explicitly trusted.
2. **Reboots kill `uid 2000` processes.** After a reboot, the detached helper is gone and must be re-bootstrapped over local TLS-authenticated ADB (`127.0.0.1`).
3. **Once detached, the helper survives leaving Wi-Fi.** Layer launches [`AgentHelperMain.java`](../../android/app/src/helper/java/dev/mandel/layer/helper/AgentHelperMain.java) directly with `setsid app_process /system/bin ... </dev/null` (no pipeline), binding strictly to `127.0.0.1:<ephemeral_port>` with a 192-bit bearer token passed via a mode-`0600` `--token-file` that `readAndDeleteTokenFile()` unlinks immediately upon reading (never via `argv`). As long as *USB debugging* remains enabled in Developer options, that detached `uid 2000` process stays alive on 5G even with Wireless debugging switched off.

The core engineering challenge is therefore **asymmetric**: the helper runs fine off Wi-Fi, can upgrade itself off Wi-Fi, and only needs a brief Wi-Fi window after a reboot or explicit stop.

```mermaid
flowchart TD
    Triggers["Triggers: LayerApp.onCreate, Wi-Fi NetworkCallback,<br/>NightlyReceiver (BOOT / UPDATE), RemoteDoorActivity mDNS,<br/>Helm ShellService.state()"]
    Sup["HelperSupervisor<br/>Single-thread lifecycleIo + monotonic generation"]
    WM["WorkManager: HelperReconcileWorker<br/>(TRANSPORT_WIFI, NOT_VPN, no INTERNET req)"]
    Boot["HelperBootstrap (Transactional)"]
    SelfUp["Self-Upgrade via execAt()<br/>(zero Wi-Fi / zero ADB)"]
    Cold["Cold Start via Mdns + AdbConnection<br/>(127.0.0.1 only)"]
    Helper["AgentHelperMain (uid 2000)<br/>127.0.0.1:&lt;ephemeral&gt; + 192-bit token"]
    Door["RemoteDoorController<br/>(doorGeneration + doorTransitionLock)"]
    Helm["Helm LayerShell<br/>(bounded 4x1s recovery poll)"]

    Triggers --> Sup
    Sup -- "No Wi-Fi / transient miss" --> WM
    WM --> Sup
    Sup --> Boot
    Boot -- "Old version live" --> SelfUp
    Boot -- "No live helper" --> Cold
    SelfUp --> Helper
    Cold --> Helper
    Helper -. "Live ping / pingConfirmed" .-> Door
    Helper -. "ILayerShell.state() / start()" .-> Helm
```

---

## 2. `HelperSupervisor`: Silent Wi-Fi Reconciliation Without Fighting the User

All helper lifecycle mutations—manual start, silent auto-start, self-upgrade, WorkManager reconciliation, and explicit stop—are serialized onto one single-threaded executor (`lifecycleIo`, thread `layer-helper-lifecycle`) in [`HelperSupervisor.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/HelperSupervisor.kt) and guarded by a monotonic `AtomicLong` `generation`.

### Key Mechanisms
- **Hotspot-friendly Wi-Fi watcher:** `LayerApp.onCreate()` ([`LayerApp.kt`](../../android/app/src/main/java/dev/mandel/layer/LayerApp.kt)) installs a process-lifetime `ConnectivityManager.NetworkCallback` (`installWifiWatcher`) requesting `TRANSPORT_WIFI` + `NET_CAPABILITY_NOT_VPN` and explicitly calling `.removeCapability(NET_CAPABILITY_INTERNET)`. Even an offline laptop or phone hotspot triggers silent helper startup.
- **VPN-resilient Wi-Fi detection:** `HelperBootstrap.hasWifi()` scans `ConnectivityManager.allNetworks` instead of `activeNetwork` so an active Tailscale VPN never masks an underlying physical Wi-Fi transport.
- **Reboot & process-death durability:** `scheduleWifiReconcile()` registers a unique WorkManager job (`layer_helper_reconcile`, `ExistingWorkPolicy.KEEP`, 15 s exponential backoff) using the same internet-optional Wi-Fi `NetworkRequest`. `HelperSupervisorPolicy.shouldRetryWorker()` caps retries at 3 attempts and retries **only** `WIRELESS_DEBUGGING_UNAVAILABLE` and `NO_WIFI`—never `MISSING_ASSET` or `AUTH_REJECTED`.
- **Non-fighting stop invariant:** `HelperSupervisorPolicy.shouldAttemptSilentStart()` gates background attempts on `paired && autoStartEnabled && wifiConnected` plus a 15 s `SILENT_COOLDOWN_MS` (bypassed on fresh Wi-Fi arrival, live mDNS, or toggling auto-start on). Calling `stopExplicit()` immediately increments `generation`, persists `auto_start_helper = false`, cancels pending WorkManager jobs, and shuts down the helper. Any queued or mid-flight start sees `generation.get() != gen` and aborts.
- **Strict privilege boundary:** Silent auto-start **only** prepares the local `uid 2000` helper; it never opens Remote Agent Access or starts `RemoteDoorService`.

---

## 3. Hardened mDNS Discovery (`Mdns.java`)

Wireless Debugging port discovery in [`Mdns.java`](../../android/app/src/main/java/dev/mandel/layer/remote/adb/Mdns.java) eliminates four subtle Android `NsdManager` traps:

1. **Local-IP preference & foreign-host rejection:** On a shared Wi-Fi LAN, other Android phones also advertise `_adb-tls-connect._tcp` and `_adb-tls-pairing._tcp`. `Mdns.localInterfaceAddresses()` collects normalized IPs bound to this device (stripping IPv6 `%zone` suffixes). `collectPorts(..., localOnly = true)` partitions resolved advertisements into `localPorts`, `unknownHostPorts`, and `foreignPorts`. Once a local address resolves, it caps the remaining discovery deadline to 400 ms (700 ms for unknown host) and omits confirmed foreign LAN hosts. `watchConnect()` applies the same foreign-host filter during live passive observation, and callers always connect strictly to `127.0.0.1`.
2. **Target-SDK-aware Android 17+ permission gating:** Android 17 (SDK 37) enforces `ACCESS_LOCAL_NETWORK` for apps targeting SDK 37+. `needsLocalNetworkPermission(sdkInt, targetSdk, permissionDefined, granted)` only pre-blocks when `sdkInt >= 37 && targetSdk >= 37 && permissionDefined && !granted`, avoiding false blocks on `targetSdk 35` builds while still catching runtime `SecurityException` or `onStartDiscoveryFailed` and surfacing `BootstrapFailureKind.LOCAL_NETWORK_PERMISSION` with a manual-port fallback.
3. **Monotonic deadlines:** Discovery loops compute remaining wait with `System.nanoTime()` (`endNanos`), immune to NTP/cellular wall-clock jumps.
4. **Late-callback listener cleanup:** `NsdManager.stopServiceDiscovery()` throws if called before `onDiscoveryStarted()`, yet skipping it leaks a binder listener if `onDiscoveryStarted()` arrives *after* timeout or cancellation. `collectPorts()` and `watchConnect()` track `started`, `cancelled`/`closed`, and `stopped` atomics so a late `onDiscoveryStarted()` invokes `stopOnce.run()` immediately.

---

## 4. Transactional `HelperBootstrap`: Self-Upgrade & Atomic Commits

[`HelperBootstrap.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/HelperBootstrap.kt) guarantees that a failed start or upgrade never destroys a working helper or tears its stored credentials:

- **Atomic immutable endpoint reads/writes:** `currentEndpoint()` and `commitEndpoint()` guard `SharedPreferences` reads and writes of `HelperEndpoint(port, token)` under `endpointLock`. Callers never observe a torn `(oldPort, newToken)` pair, and if `commit()` returns `false`, `commitEndpoint()` restores the previous `(port, token, paired)` snapshot.
- **Zero-Wi-Fi self-upgrade (`upgradeViaExistingHelper`):** When `startHelper()` finds a live helper running an older `HELPER_VERSION`, it validates the bundled `assets/layer-agent-helper.jar` first (`readBundledJar()`), streams the new JAR to `/data/local/tmp/layer-agent-helper.v<N>.jar` via `execAt()` (32 KiB stdin chunks, 256 KiB bounded output capture), and launches the candidate helper *through the old helper*—requiring zero Wi-Fi and zero ADB.
- **Pre-commit revalidation & rollback (`verifyAndCommitCandidate`):** After polling `pingCandidate()` up to 20×100 ms (checking `shouldContinue()` on every step), it runs a **second final liveness ping immediately before `commit()`**. If the candidate died right after boot, was cancelled mid-upgrade, or failed disk commit, `shutdownAt(candidate)` cleans up only the candidate and leaves the old helper running. `shutdownAt(oldEndpoint)` runs strictly *after* `commit(candidate)` succeeds.
- **Build-time packaging invariant:** [`android/app/build.gradle.kts`](../../android/app/build.gradle.kts) compiles `AgentHelperMain.java` (`javac --release 11` + `d8 --min-api 30`) via `buildAgentHelperJar` and verifies after `assembleDebug`/`assembleRelease` that `assets/layer-agent-helper.jar` is present and non-empty inside the packaged APK.

```mermaid
sequenceDiagram
    participant Sup as HelperSupervisor
    participant Boot as HelperBootstrap
    participant Old as Old Helper (v1)
    participant New as Candidate Helper (v2)
    participant Prefs as SharedPreferences (endpointLock)

    Sup->>Boot: startHelper(shouldContinue = { gen == current })
    Boot->>Old: pingAt(oldEp) -> v1 (mismatch)
    Boot->>Boot: readBundledJar() preflight
    Boot->>Old: execAt(stage v2 jar) -> LAYER_JAR_OK
    Boot->>Old: execAt(launch v2, stdin=candidateToken) -> PORT=newPort
    loop up to 20 x 100ms
        Boot->>New: pingCandidate(newPort, candidateToken)
    end
    Note over Boot,New: Pre-commit revalidation + shouldContinue()
    Boot->>New: final pingCandidate(newPort, candidateToken)
    alt Ping fails, cancelled, or commit fails
        Boot->>New: shutdownAt(candidate)
        Note over Old,Prefs: Old helper & saved endpoint untouched
    else Verified & committed
        Boot->>Prefs: commitEndpoint(newPort, candidateToken)
        Boot->>Old: shutdownAt(oldEp)
    end
```

---

## 5. Generation-Guarded `RemoteDoorController` & Truthful 5G/Wi-Fi UX

[`RemoteDoorController.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/RemoteDoorController.kt) separates slow status pings (`statusIo`) from explicit user actions (`actionIo`) and enforces two core invariants:

1. **Generation-guarded open/close transitions:** `enableDoor()` snapshots `openGen = doorGeneration.get()`, runs a live `HelperBootstrap.ping()` off the main thread, and re-checks `doorGeneration.get() == openGen` inside `synchronized(doorTransitionLock)` before applying `DoorStateMachine.open()` and starting `RemoteDoorService`. `disableDoor()` increments `doorGeneration` inside `doorTransitionLock`, making it impossible for an in-flight `enableDoor()` to reopen the door after a user taps *Turn off access* or *Stop helper*. Likewise, `pairWithCode()` threads `HelperSupervisor.currentGeneration()` into its post-pair silent start and 1.5 s retry.
2. **Strict ON invariant & flap resistance:** [`DoorStateMachine`](../../android/app/src/main/java/dev/mandel/layer/remote/DoorState.kt) makes an open door without a running helper unrepresentable (`withHelper()` atomically auto-closes with `DoorClosedReason.HELPER_STOPPED`). While the door is open, `refreshHelperStatus()` uses `HelperBootstrap.pingConfirmed()` (two attempts 300 ms apart) so a single GC pause never false-closes active access.
3. **Truthful 5G/Wi-Fi UX:** Typed `BootstrapFailureKind` (`NO_WIFI`, `MISSING_ASSET`, `LOCAL_NETWORK_PERMISSION`, `WIRELESS_DEBUGGING_UNAVAILABLE`, `AUTH_REJECTED`, `LAUNCH_FAILED`, `CANCELLED`) plus best-effort `Settings.Global.adb_wifi_enabled` reads prevent false *"Wireless debugging is off"* errors on mobile data. When paired and stopped off Wi-Fi, `DoorSnapshot.waitingForWifi` drives a calm *"Waiting for Wi-Fi"* hero state in [`RemoteDoorScreen.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/RemoteDoorScreen.kt) instead of an error banner. Silent failures stay quiet unless `MISSING_ASSET` indicates a broken APK. When `RemoteDoorActivity` is visible on Wi-Fi with a stopped helper, `watchLiveMdnsWhileNeeded()` passively runs `Mdns.watchConnect()` so toggling Wireless debugging in split-screen starts the helper with zero port typing.

---

## 6. Helm's Bounded Helper-Recovery Loop

[`ShellService.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/ShellService.kt) lends shell execution strictly to `dev.mandel.layer.helm` (`getPackagesForUid(Binder.getCallingUid())?.singleOrNull() == HELM`) after one-time `BiometricPrompt` approval (`ShellAccessActivity`). Helm never sees the helper's port or token and never opens the remote tunnel.

When Helm calls `ILayerShell.state()` and `pingConfirmed()` fails, `ShellService` kicks off `HelperSupervisor.requestSilentStart(applicationContext, reason = "helm_shell")` and returns `ILayerShell.HELPER_STOPPED`. On the Helm side, [`LayerShell.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/LayerShell.kt) runs a bounded recovery loop:

- Polls `shell.state()` up to **4 retries × 1,000 ms** while `rawState == ILayerShell.HELPER_STOPPED`.
- On Wi-Fi, silent bootstrap completes within ~1–3 s and Helm's virtual displays, Linux VM, or call tooling succeed on the very first attempt.
- On 5G (where Wi-Fi cold-start cannot succeed), the loop exits cleanly in ~4 s and exposes `LayerShell.State.HELPER_STOPPED` instead of hanging the caller.

---

## 7. Failure Modes & Guardrails

| Failure Mode | Guardrail | Verification |
| :--- | :--- | :--- |
| Phone on 5G blamed on *"Wireless debugging is off"* | `hasWifi()` preflight + `BootstrapFailureKind.NO_WIFI` + `DoorSnapshot.waitingForWifi` | [`HelperSupervisorAndBootstrapTest.kt`](../../android/app/src/test/java/dev/mandel/layer/remote/HelperSupervisorAndBootstrapTest.kt) |
| Active Tailscale VPN hides Wi-Fi transport | `ConnectivityManager.allNetworks` filter (`TRANSPORT_WIFI && !TRANSPORT_VPN`) | [`HelperBootstrap.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/HelperBootstrap.kt) |
| Foreign Android device's ADB port resolved on shared LAN | `Mdns.localInterfaceAddresses()` + `localOnly = true` host filter | [`MdnsTest.java`](../../android/app/src/test/java/dev/mandel/layer/remote/adb/MdnsTest.java) |
| Late `onDiscoveryStarted` leaks `NsdManager` listener | `started`/`cancelled`/`stopped` atomics calling `stopOnce` on late arrival | [`MdnsTest.java`](../../android/app/src/test/java/dev/mandel/layer/remote/adb/MdnsTest.java) |
| Failed upgrade kills working helper or tears `(port, token)` | `endpointLock` + pre-commit final ping + retire old strictly after `commit()` | [`HelperSupervisorAndBootstrapTest.kt`](../../android/app/src/test/java/dev/mandel/layer/remote/HelperSupervisorAndBootstrapTest.kt) |
| Background trigger resurrects helper after user *Stop* | Monotonic `HelperSupervisor.generation` + `auto_start_helper = false` + WorkManager cancel | [`HelperSupervisorAndBootstrapTest.kt`](../../android/app/src/test/java/dev/mandel/layer/remote/HelperSupervisorAndBootstrapTest.kt) |
| In-flight `enableDoor` races past `disableDoor` | `doorGeneration` re-checked inside `synchronized(doorTransitionLock)` | [`RemoteDoorController.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/RemoteDoorController.kt) |
| Open door left dangling after helper crash | `DoorStateMachine.withHelper()` atomic auto-close + 2-attempt `pingConfirmed()` | [`DoorStateMachineTest.kt`](../../android/app/src/test/java/dev/mandel/layer/remote/DoorStateMachineTest.kt) |
