# 2. Agentic Browser Automation & Virtual Displays

Helm automates both the open web and native Android apps on-device **without root**. Instead of forcing every workflow through a single slow UI-scraping loop or a privileged Chrome proxy, Helm splits automation across two complementary virtual-display stacks:

1. **In-process headless browser (`web.*`):** Multi-profile Chromium `WebView` instances rendered on an app-owned `VirtualDisplay` + `Presentation`, driven directly over Chrome DevTools Protocol (CDP) via Android's abstract Unix socket.
2. **Rootless system virtual displays (`ui.*` & `sh`):** A shell-user (`uid 2000`) `app_process` server ([`HelmServer`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java)) launched directly from Helm's APK via Layer's shell service, creating hidden system displays that run unmodified Android apps (including real signed-in browsers) without touching the owner's screen.

```mermaid
flowchart LR
    subgraph HelmApp["Helm App Process (app uid)"]
        Agent["Agent Runtime"] --> WebTools["WebTools (web.*)"]
        WebTools --> Browser["Browser (Main thread)"]
        Browser --> WebDisplay["WebDisplay: VirtualDisplay + Presentation + ImageReader"]
        Browser --> WebHost["WebHost: Multi-Profile WebViews"]
        WebHost -.->|"toggle while live.isNotEmpty()"| Sock["@webview_devtools_remote_<pid>"]
        Browser --> Cdp["CdpConnection + WebPage + WebSnapshot"]
        Cdp --> Sock
        Agent --> Phone["Phone / ServerProvider"]
    end

    subgraph ShellProc["HelmServer (uid 2000 via app_process)"]
        Srv["IHelmServer.Stub"] --> SysDisp["DisplayManager VirtualDisplays (FLAGS)"]
        Srv --> UiAuto["UiAutomation + Reading / Light"]
        Srv --> Input["InputManagerGlobal (setDisplayId)"]
        Srv --> ShellExec["Guarded sh + /proc HELM_RUN tracking"]
    end

    Phone <-->|"Binder (introduce via ServerProvider)"| Srv
    Phone -.->|"TCP poke 127.0.0.1:28417 / LayerShell.start()"| Srv
```

---

## 1. Rootless System Virtual Displays via `app_process` (`HelmServer`)

[`LayerShell.command()`](../../android/helm/src/main/java/dev/mandel/layer/helm/LayerShell.kt#L62-L63) launches `HelmServer` directly out of Helm's installed APK with zero copied DEX files:

```sh
CLASSPATH=<sourceDir> setsid app_process /system/bin dev.mandel.layer.helm.server.HelmServer </dev/null >/data/local/tmp/helm-server.log 2>&1 &
```

Running as `uid 2000` (`com.android.shell`) grants access to Android's hidden system services without root, but requires several OS-specific tricks inside [`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java):

- **Attribution spoofing for modern Android:** `main()` bootstraps `ActivityThread.systemMain()`, creates a `com.android.shell` package context, and reflectively rewrites `mOpPackageName`, `mBasePackageName`, and `mAttributionSource` on both the system `ContextImpl` and `mInitialApplication` ([`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L146-L173)) so Android 15–17 audio, clipboard, and display services accept shell-user calls.
- **Hidden virtual displays that never steal focus:** `createScreen()` creates a `VirtualDisplay` backed by a 3-buffer `ImageReader` using `FLAGS = PUBLIC | PRESENTATION | OWN_CONTENT_ONLY | TOUCH | ROTATES_WITH_CONTENT | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | OWN_FOCUS` (falling back to `FLAGS_BASIC` on `SecurityException`), then calls `IWindowManager.setDisplayImePolicy(id, IME_HIDE)` ([`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L65-L72), [`#L420-L431`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L420-L431)). Crucially, `DESTROY_CONTENT_ON_REMOVAL` is **omitted**: if Helm dies, hidden screens close and apps move safely to the back of the main display instead of losing state.
- **Keeping hidden displays awake while the phone is locked:** Android puts virtual displays to sleep on the device's normal screen timeout, pausing apps on them. `watchOwner()` calls `IPowerManager.userActivity(displayId, ...)` every 4 s and wakes any `STATE_OFF` display with `input -d <id> keyevent KEYCODE_WAKEUP` while the owner's physical screen remains dark and locked ([`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L704-L707), [`#L753-L763`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L753-L763)).
- **Making Chrome/WebViews readable on hidden screens:** Chrome suppresses its web accessibility tree unless an `AccessibilityService` is enabled—`UiAutomation` alone does not count. Helm ships a no-op [`Reader`](../../android/helm/src/main/java/dev/mandel/layer/helm/Reader.kt) service, and `HelmServer.reader(true/false)` appends or removes only `READER` in `settings secure enabled_accessibility_services` whenever the first hidden screen opens or the last one closes, preserving any owner-enabled accessibility services ([`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java#L613-L630)).

---

## 2. In-Process Headless Browser & CDP Tricks (`web.*`)

For fast web automation that needs no shell privileges, [`Browser`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/Browser.kt) manages up to `MAX_TABS = 4` Chromium `WebView` instances confined to the Main dispatcher:

- **Offscreen compositor + live foreground reparenting ([`WebDisplay.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebDisplay.kt)):** Headless tabs live inside a `FrameLayout` hosted by a `Presentation` on a `1080×2200@420dpi` app-owned `VirtualDisplay` whose `ImageReader` drains frames on a dedicated `HandlerThread`. Every `WebView` is constructed with a `MutableContextWrapper(app)`: when the owner taps a tab to take over, `reparentToForeground()` detaches it from the `Presentation`, swaps `baseContext` to the foreground `Activity`, and attaches it live—preserving DOM state, video playback, and JS timers without reloading.
- **Scoped CDP over abstract `LocalSocket` ([`WebSocketTransport.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebSocketTransport.kt), [`Cdp.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/Cdp.kt)):** `WebView.setWebContentsDebuggingEnabled(true)` is enabled only while `live.isNotEmpty()`, opening `@webview_devtools_remote_<pid>` in Linux's abstract Unix socket namespace. [`CdpConnection`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/Cdp.kt#L113-L286) implements RFC 6455 framing directly over that socket with two production safeguards:
  - Outbound writes flow through a `Channel.RENDEZVOUS` writer coroutine so a stalled socket cannot pin a caller past its `withTimeout()` deadline.
  - Inbound messages are capped at `16 MiB`; if Chromium sends an oversized response, `readLoop()` drains the frames without buffering, extracts the leading `"id"` from the first 256 bytes via regex (`^\s*\{\s*"id"\s*:\s*(\d+)`), and fails only that pending RPC instead of OOMing or tearing down the session.
- **Deterministic target discovery without DNS or `data:` quirks:** Opening a tab loads a unique nonce URL (`https://<uuid>.invalid/`), which [`WebHost`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebHost.kt#L90-L95) intercepts locally in `shouldInterceptRequest()` with `<!doctype html>`. `Tab.connect()` polls `/json/list` for that exact URL, attaches via WebSocket, navigates to the real destination, and calls `view.clearHistory()` so the synthetic page never appears in Back navigation. When reconnecting or attaching to `window.open()` popups, `Tab.connect(null)` instead injects `globalThis.__helm_<uuid> = true` via `evaluateJavascript()` and probes unclaimed targets via `Runtime.evaluate`.
- **WebView hygiene & navigation epochs:** `WebHost` strips `; wv)` and `Version/4.0 ` from the User-Agent and leaves `UserAgentMetadata` unchanged. [`WebPage`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebPage.kt) tracks a monotonic `epoch` incremented on `navigationStarted()` and main-frame `Page.frameNavigated`, waiting until `!awaitingCommit` and `document.readyState in ["interactive", "complete"]`. Unresponsive renderers are terminated via `WebViewRenderProcessClient`; shared renderer crashes (`onRenderProcessGone`) cleanly dispose affected tabs and retain a reopenable crash record in `history`.

---

## 3. DOM, Accessibility, Input & Visual Feedback Loops

Both stacks optimize for compact, deterministic agent loops rather than raw HTML dumps or blind coordinate taps:

### `web.*` CDP Loop ([`WebPage.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebPage.kt), [`WebTree.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebTree.kt))
- **Generation-pinned AX snapshots:** `capture()` walks `Page.getFrameTree`, maps child frames via `DOM.getFrameOwner`, and stitches `Accessibility.getFullAXTree` across frames. If `generation` advances mid-capture, it aborts and forces a fresh snapshot. Interactive nodes receive monotonic `@N` refs bound to that `generation`; stale refs fail fast with `stale ref @N — call web.see(tab) for fresh refs`.
- **Compact rendering & ReDoS-safe queries:** `WebSnapshot.render()` drops noisy wrapper roles, deduplicates repeated passive text runs (`×N` for `≥ 3` repeats of width 1–2), and supports `within` / `around` scoping using **RE2J** linear-time regexes (zero catastrophic backtracking).
- **Overlay-aware clicks & non-sticky mouse release:** `center(target, checkHit = true)` scrolls the target into view (`DOM.scrollIntoViewIfNeeded`), computes the centroid of `DOM.getContentQuads` (fallback `DOM.getBoxModel`), and verifies with `DOM.getNodeForLocation` + a Shadow-DOM/slot-aware ancestry check (`el.assignedSlot || el.parentNode || el.host`) so occluded elements fail clearly (`Target covered by another element`) instead of silently clicking a cookie banner. `mouseReleased` runs inside `NonCancellable` so a cancelled click never leaves the pointer stuck down.
- **Typing, bounded `eval`, and capped screenshots:** `type()` enables `Emulation.setFocusEmulationEnabled(true)` (so headless WebViews accept focus), calls `DOM.focus`, clears with `Ctrl+A` + `Backspace`, and inserts via `Input.insertText`. `eval()` enforces a 64 KiB UTF-8 serialized JSON cap, a 64-level nesting guard (preventing `JSONTokener` stack overflow), and sends `Runtime.terminateExecution` on coroutine cancellation. `screenshot()` returns JPEG (`quality = 75`), clamping `fullPage` captures to `≤ 4096 px` on the longest edge.

### `ui.*` Virtual Display Loop ([`HelmServer.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/HelmServer.java), [`Reading.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/Reading.kt), [`Light.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/Light.kt))
- **Dual-signal settling (`Light` + `steady`):** [`Light`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/Light.kt) samples a `48 × 4 × 128` luma grid across the virtual display. `moved()` requires `> 25%` of non-uniform bands to shift, ignoring blinking cursors, scrollbars, and small spinners. `see()` then polls accessibility trees until digit-normalized text (`replaceAll("\\d+", "0")`, masking ticking clocks/counters) stays unchanged for `1 s` (up to `8 s`). Pure-black frames (`Light.isBlack` / `hasPixels() == false`, typical of `FLAG_SECURE` banking screens) fall back to text-diff scroll verification and notify the UI (`PreviewAvailability.Unavailable`). Wordless canvas screens hint the agent to call ML Kit OCR ([`Sight.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/Sight.kt), which splits wide horizontal gaps `> 1.2×` line height so adjacent buttons aren't fused).
- **Display-targeted input & anti-fling drags:** `send()` tags every `MotionEvent`/`KeyEvent` with `InputEvent.setDisplayId(display)` and injects via `InputManagerGlobal.injectInputEvent()`. `gesture()` sends `ACTION_DOWN` asynchronously (`mode = 0`) and `ACTION_UP` synchronously (`mode = 2`): a rejected `DOWN` returns `REJECTED` (allowing a safe fallback to `ACTION_CLICK`), whereas a timeout on `UP` returns `UNCERTAIN` so Helm **never** double-taps a payment/submit button. Scroll drags (`pull()`) hold at the destination for 160 ms with 1 px micro-jitter to kill fling velocity, and `atTop()` refuses upward drags when an element has no upward scroll action so Helm doesn't trigger accidental pull-to-refresh.
- **Owner-safe clipboard paste ([`ClipboardPaste.java`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/ClipboardPaste.java)):** For non-ASCII or HTML input when `ACTION_SET_TEXT` fails, `HelmServer` snapshots a simple owner text clip, writes a temporary clip tagged with a UUID `PersistableBundle` marker, verifies readback up to 3× (never clobbering a concurrent foreign clip), triggers `ACTION_PASTE` / `Ctrl+V`, waits 200 ms for the target app to read it, and restores the prior clip only if the UUID marker still matches.

---

## 4. Origin, Profile & Security Boundaries

| Boundary | Enforcement mechanism |
|---|---|
| **Profile & authority isolation (`web.*`)** | [`browserAccess()`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebTools.kt#L16-L24) maps `TurnAuthority.Interactive → PERSISTENT` (`helm_browser`), `Child/Routine/Resumption → EPHEMERAL` (`helm_eph_<UUID>`), and `Restricted/Guest/Probe` or `privateData → NONE`. Helm sweeps orphaned ephemeral profiles before the first ephemeral lease in each process. Each lease gets a fresh UUID. On release, Helm deletes the profile or falls back to clearing its data ([`WebHost.clearProfileData()`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebHost.kt#L174-L197)). |
| **Scheme, file & internal-target lockdown** | `validateHttpUrl()` permits only `http`/`https`; `allowFileAccess = false`, `allowContentAccess = false`; `shouldOverrideUrlLoading()` blocks non-HTTP(S) main-frame intents; `CdpHttp.listPageTargets()` filters out internal `*.helm.invalid` views. |
| **Owner takeover & secret redaction** | Taking control of a tab cascades across the entire `openerId` popup tree, cancels active `tab.work`, and redacts `url`/`title`/`error` from agent summaries (`BrowserTabSummary.toJson(redactForAgent = true)`). Both [`WebTree.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/web/WebTree.kt#L64-L69) and [`Elements.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/server/Elements.kt#L59-L65) redact password, OTP, card, and `isAccessibilityDataSensitive` fields before text ever reaches the LLM. |
| **No CDP proxy to owner's Chrome** | As analyzed in [`docs/proposals/browser-cdp-origins.md`](../proposals/browser-cdp-origins.md), an in-server CDP origin gate against the owner's Chrome is advisory because agent `sh` runs as `uid 2000` alongside `HelmServer`, and AOSP SELinux denies `shell` `connectto` on Chrome's `@chrome_devtools_remote` socket anyway. True isolation comes from Helm's own multi-profile `WebView`s or a separate browser signed in only where chosen. |
| **Shell & display-0 confinement (`HelmServer`)** | `checkCaller()` admits only Helm's UID; [`ServerProvider.guard()`](../../android/helm/src/main/java/dev/mandel/layer/helm/Phone.kt#L146-L151) accepts only uid 2000/0 and rejects processes descended from agent runs (`fromRun(pid)` tracing `/proc/<pid>/stat` + `HELM_RUN` in `/proc/<pid>/environ`). `guard()` prepends PATH shims and `AROUND` blocks direct calls to `input`/`screencap`/`am start`/`service call` against display 0; `stopRun()` kills detached descendants by scanning `/proc/*/environ`. |
| **Owner app-collision handoff** | `watchOwner()` polls display 0 every 400 ms; if the owner opens an app Helm is driving, `HelmServer` either yields the active watch or re-homes/hands off the task via verified [`ScreenOwnership`](../../android/helm/src/main/java/dev/mandel/layer/helm/ScreenHandoff.kt) receipts (`onPhone` / `returned` / `reopened` / `closed`). |

---

## 5. Helper-Restart & Crash Recovery

Helm and `HelmServer` live in separate processes with asymmetric lifetimes (an APK upgrade kills Helm while leaving `HelmServer` running, or Android kills the shell process on reboot). [`Phone.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/Phone.kt), [`LayerShell.kt`](../../android/helm/src/main/java/dev/mandel/layer/helm/LayerShell.kt), and [`ShellService.kt`](../../android/app/src/main/java/dev/mandel/layer/remote/ShellService.kt) coordinate seamless self-healing:

```mermaid
sequenceDiagram
    participant Helm as Phone.connect() (Helm)
    participant Prov as ServerProvider (Helm)
    participant Srv as HelmServer (uid 2000)
    participant Layer as Layer ShellService / HelperSupervisor

    Helm->>Srv: TCP poke 127.0.0.1:28417 (500 ms timeout)
    alt Existing HelmServer alive
        Srv->>Prov: ActivityManager.getContentProviderExternal -> call("server", binder)
        Prov->>Helm: Phone.attach(binder) checks version() == VERSION
        alt Version matches
            Helm->>Srv: linkToDeath + setListener (ready, 0 ADB cost)
        else Stale APK version
            Helm->>Srv: s.quit() + complete(staleEvicted)
            Note over Helm: select{} exits 3 s wait immediately
            Helm->>Layer: LayerShell.start() -> setsid app_process (new APK)
        end
    else No HelmServer listening
        Helm->>Layer: bind ShellService -> state()
        opt HELPER_STOPPED
            Layer->>Layer: HelperSupervisor.requestSilentStart("helm_shell")
            Helm->>Layer: Poll state() up to 4 × 1 s
        end
        Layer->>Srv: Spawn HelmServer via HelperBootstrap.start()
        Srv->>Prov: introduce() -> Phone.attach(binder)
    end
```

- **Loopback poke without re-bootstrapping ADB:** `HelmServer` binds `127.0.0.1:28417`. If Helm's process restarts, `Phone.poke()` simply connects and closes the socket; `HelmServer`'s `poke` thread calls `introduce()` via `getContentProviderExternal()` (verifying `ProviderInfo.packageName == PKG`) to push its `IBinder` back into `ServerProvider`. If a second `HelmServer` is accidentally launched while one is already listening, its `ServerSocket` bind fails, it pokes port `28417`, and exits cleanly.
- **Hot upgrade on version mismatch:** When Helm updates its APK, `Phone.attach()` compares `s.version()` against `HelmServer.VERSION`. On mismatch, it calls `s.quit()` and completes `staleEvicted`, short-circuiting the `3 s` wait via `select` and immediately respawning `HelmServer` from the new APK's `sourceDir`.
- **Bi-directional `linkToDeath` cleanup:** `HelmServer.setListener()` links to `IHelmListener`'s binder so if Helm crashes, `releaseAll()` tears down every virtual display, shuts down `CallBridge`, and turns off the `Reader` accessibility service. Conversely, `Phone.attach()` links to `IHelmServer`'s binder so if `HelmServer` dies, `Phone` clears `_server`, notifies `WatchManager.lost()`, and automatically launches `connect(ctx)` to respawn it—while `LayerShell.start()` gives Layer's `HelperSupervisor` up to 4 × 1 s to silently reconcile the Wi-Fi ADB helper before surfacing `HELPER_STOPPED`.
