# Layer UX manifesto

These are the rules for every app in this repo: Codes, Pass, Layer, Pods,
Nightstand and anything added later. [DESIGN.md](../DESIGN.md) says what the
system guarantees about keys and data, and
[VISUAL_LANGUAGE.md](VISUAL_LANGUAGE.md) specifies the shared color roles,
spacing, shapes, adaptive launcher family, and custom `24 × 24` vector
iconography. This page says what the person holding
the phone is promised. That person is one user, often using one hand, on a
Pixel Fold that is sometimes folded (about 360 dp wide) and sometimes open
(about 673 dp).

Each rule comes from a bug we actually shipped. Use the checklists as a
code-review rubric: if a change breaks a rule, fix it before merging, or
write down why the rule doesn't apply.

---

## 1. Every interaction responds within one frame (<16 ms)

A tap changes something visible on the next frame. Network and disk work may
take longer, but the UI shows truthful live status from frame 0 (for example
"Connecting…" → "Fetching stream…" → "Buffering…"). A tap must never look
ignored, and the app must never wait silently.

*Lessons:* Pause in Pods took seconds for two reasons:
- The service checked `isPlaying`, which is false while buffering, so a Pause
  tapped during loading actually called `play()`.
- Every position save ran on the main thread under the repository lock.

Layer's "Apps with access" stuttered while scrolling because it parsed JSON
and made PackageManager IPC calls on the UI thread.

- [ ] Click handlers only update in-memory state (optimistic) and dispatch
      work. They never touch the database, a provider, IPC, the file system
      or `runBlocking`.
- [ ] HTML parsing, regex over large text, JSON decoding and bitmap decoding
      run off the main thread (`withContext(Dispatchers.Default/IO)` or
      `produceState`), never inside composition.
- [ ] Transport state comes from intent, not from the player's settled
      state. Pause checks `playWhenReady`, and the glyph shows what a tap
      will do *now*.
- [ ] Every wait longer than about 150 ms has visible status: a hairline,
      a ring, or a status line in words.

## 2. Best information first (stale-while-revalidate everywhere)

If the app knows anything, it shows it on frame 0. It never flashes blank and
never says "no data" while stale or partial data exists in memory or on disk.
Refreshing never removes what is already on screen.

*Lessons:*
- `collectAsState(null)` on the show and episode pages drew an empty header
  for one frame on every push and every Back.
- An earlier refresh path replaced the episode list with a full-screen
  spinner.

- [ ] Drill-down screens seed their first frame synchronously:
      `collectAsState(initial = remember(key) { controller.peekX(key) })`.
      A list row already holds enough (title, art, summary) to draw the next
      page.
- [ ] While refreshing, keep the previous results visible under the 2 dp
      ambient hairline and the spinning ⟳. Full-pane spinners are only for
      when nothing at all is known.
- [ ] Enrich in place: summary → full show notes, row art → large art,
      cached episodes → freshly fetched episodes. Each upgrade replaces
      content of the same size, with no layout shift.
- [ ] **Never flash partial RAM fragments or sub-100 ms local-read spinners**:
      a synchronous `peek` must never paint a 1–2 item partial fragment (for
      example predicted or playing episodes cached in RAM) that jumps to the
      full list a few milliseconds later. Pre-warm complete hot lists off-main
      so frequent opens hit RAM on Frame 0; for uncached local WAL reads
      (~2–5 ms), return an empty unhydrated shell (`episodesLoaded = false`)
      and wait ~120 ms before showing a centered loading spinner so opening a
      local screen is a single calm, jump-free paint (while slow network
      fetches still show the spinner cleanly after 120 ms). Disable "All" bulk
      actions until hydration completes.
- [ ] **Non-blocking local hydration (WAL reads never stall behind writes)**:
      enable SQLite WAL with `beginTransactionNonExclusive()` on write
      transactions and never wrap read-only queries in the same JVM mutex as
      long background sync, refresh, or prediction writes. Foreground drill-down
      reads must complete in milliseconds even while background sync or bulk
      refresh is active.
- [ ] **Never assert absence while loading or hydrating**: never display a
      negative conclusion ("This episode has no show notes.", "No episodes
      found", "Nothing to suggest") until local SQLite hydration AND any active
      network refresh for that record have finished and confirmed empty. Carry
      explicit `loaded` and `isRefreshing` flags in detail/list state so
      Frame-0 peeks upgrade smoothly in place (e.g., plain summary → rich HTML
      show notes) or show a calm inline `"Loading…"` indicator (with a 120 ms
      anti-flash delay for sub-10 ms local WAL reads).
- [ ] An empty state always says why (loading, failed with Retry, or truly
      empty) and offers the one action that fixes it.

## 3. Zero black frames, zero layout jumps, zero occlusion

Every screen paints an opaque surface on its first frame. Navigation never
passes through the window background. Persistent bars push content up
instead of covering it. Scroll position survives a round trip. Lists never
move under the user's thumb.

*Lessons:*
- The `fadeIn togetherWith fadeOut` screen transition showed the dark window
  through both half-transparent screens, so every push and every Back flashed
  black on the Fold.
- A 5 s progress save re-sorted Home and re-ranked For You while Josh was
  scrolling.
- Show → Episode → Back lost the list position.

- [ ] Screens are wrapped in an opaque `Surface(color = background)`. Screen
      changes are an instant cut, or a slide in which neither surface is
      ever transparent. Never use alpha crossfades between whole screens.
- [ ] Persistent bars (mini-player, selection bar) are siblings of the
      content in a `Column`, and the content gets `weight(1f)`. Insets
      (`imePadding`, navigation bars) are applied exactly once.
- [ ] Every stack entry keeps its own state: `rememberSaveableStateHolder()`
      keyed per entry, plus hoisted `LazyListState`s for lists that get
      disposed (tabs, search).
- [ ] Data churn never scrolls or reorders the list under the thumb. Jump to
      the top only when the list is already at index 0, offset 0. Position
      ticks use their own change channel that does not reload lists.
- [ ] Reserve space for things that come and go (status lines, hairlines),
      or animate their size, so the content below doesn't jump.

## 4. Safe affordances, instant and reversible control

Tapping content inspects or navigates. Side effects (sound, downloads,
deletes, pins) happen only through an explicit, labelled control. Pause,
Stop and Cancel take effect immediately and cancel the work already in
flight. Destructive actions offer an Undo that loses nothing.

*Lessons:*
- Tapping an episode row used to start audio.
- Tapping artwork started multi-select, right where the left thumb lands.
- A one-tap pin bolt sat 6 dp from Play.
- "Cancel download" came back as "Download failed" 250 ms later.
- Undo after "Mark played" reset the position to 0:00, and under the
  "Right away" policy it also deleted the file.
- A stale widget Pause button sent TOGGLE and *started* playback.
- Codes got this right: delete is immediate, with Undo and "Recently
  deleted".

- [ ] Row tap opens; ▶ plays; long-press opens the action sheet. Select only
      from long-press → Select.
- [ ] Undo restores a snapshot of the exact previous state (position,
      played time, file), not the inverse operation. Hold irreversible
      follow-ups (for example auto-delete) until Undo has expired.
- [ ] Cancel really cancels: the in-flight request is cancelled, every
      buffer checks for cancellation, and a cancel is recorded as "none",
      not as a failure.
- [ ] Remote controls (widgets, notifications, shortcuts) send the explicit
      action the drawn icon promises (PLAY/PAUSE), never a toggle based on
      what they think the state is.
- [ ] Confirm before an action that deletes data the user didn't directly
      select, for example switching to "Right away" when played downloads
      exist.
- [ ] Feedback appears where the user is looking. A snackbar must not
      appear under a bottom sheet; show the status inside the sheet.

## 5. Physical thumb and Fold ergonomics

Primary transport in the persistent two-row player deck sits dead centre on
its own 56 dp control row (play/pause as the unmistakable 64 × 52 dp hero
flanked symmetrically by −10 / +30, speed/undo, and sleep/dismiss on one
shared vertical centerline), so either thumb reaches it on both the cover
screen and the open Fold without ever squishing the full-width artwork +
title row above it. Every target is at least 48 dp with safe spacing between
targets. Layouts adapt between the cover screen and the open Fold (and
landscape) without pushing controls off the screen.

*Lessons:*
- The full-player art took 66% of a 640 dp sheet, which pushed Play/Pause
  below the screen on the open Fold.
- Collapsing the bottom player deck into a single row at `>= 600 dp` squished
  artwork and title into a narrow left third on the open Fold, while an
  undersized 44 dp Play button and default Android font padding left the
  flanking pills visibly off-center.
- Segmented pills and chips were 36–42 dp tall.

- [ ] Use `Modifier.minimumInteractiveComponentSize()` or `heightIn(min = 48.dp)`
      on every clickable, including chips, pills, chapter rows and ring
      buttons (pad the hit box even when the visual is smaller).
- [ ] Screens with a large hero (art) switch to two panes at
      `maxWidth >= 600.dp` or a compact height. Otherwise, size the hero
      from the space left after the controls, never from width alone.
- [ ] Keep the persistent bottom player deck as one generous two-row layout
      on both folded and unfolded Fold widths (full-width art + title + time
      left over a centered 5-control transport row aligned flush with the
      16 dp list rails), with `includeFontPadding = false` and centered
      `LineHeightStyle` on pill labels so every control shares one exact
      vertical centerline.
- [ ] Test every screen at 360 dp and 673 dp wide, and in landscape, before
      calling it done.

## 6. One place for every setting, zero speculative bloat

Each control lives in exactly one place, next to the thing it changes, with
a live preview. Show system status only when the user can act on it. Cut
features nobody asked for.

*Lessons:*
- Episode display settings once existed in two sheets.
- Pods removed Up Next, the queue and autoplay entirely because they were
  not wanted. A small manual Up Next came back when it was asked for: queue
  from an episode's long-press sheet, manage it in one row of the full player
  that exists only while something is queued. Still zero autoplay: when an
  episode ends or is dismissed, the next one waits on the deck, paused.
  Nightstand's `subscriptions` and `recent` browse nodes stayed,
  because another app depends on them.

- [ ] Before adding a toggle, find the existing home for it. **Keep scopes
      contiguous (local above global)**: never split item-level settings and
      actions across a global section — group all local settings and actions
      together at the top, and place global settings (with live preview behind
      a light scrim) cleanly at the bottom.
- [ ] **Top-level entry points, never buried**: primary management actions
      (adding/managing feeds, App Settings) belong one tap away in top-level
      home chrome, never buried beneath an unbounded list or hidden inside a
      secondary tab's status pill.
- [ ] **Quiet global chrome, scoped source errors**: dead, paused, or
      temporarily down individual sources (feeds, endpoints, accounts) must
      never nag persistently in the main Home header. Keep global chrome quiet
      unless work is actively running or the whole app is offline; scope
      per-source failures quietly inside that source's own page with a 1-tap
      "Pause updates" (or silence) action alongside Retry, and respect failure
      backoff on startup and background wakes.
- [ ] Status rows ("Layer sync offline") appear globally only when whole-app
      status is affected or work is actively running; per-source errors stay
      inside their own screen.
- [ ] **Cut orphaned controls and plumbing jargon**: deleting a feature means
      deleting its UI, strings, widget text and API (e.g. removing "End of
      episode" sleep when there is no autoplay), and never leaking internal
      storage/namespace names into user copy (e.g. "Sync with AntennaPod" when
      Layer syncs automatically) while leaving shared data keys untouched.
- [ ] **Never show raw exception, parser, or protocol strings to users**:
      never display `Throwable.message`, XML parser traces (`Attr.value missing…`,
      `START_TAG`), `CLEARTEXT`, or stack jargon directly in UI. Detect
      malformed/HTML responses at fetch time AND map both new and previously
      stored errors into calm plain-English explanations at display time,
      backed by unit tests with real ugly exception strings.
- [ ] **Validate external sources before persisting — never report "OK" for a
      broken ghost item**: when adding a feed, endpoint, or external source by
      URL or directory lookup, fetch, follow redirects/HTML auto-discovery, and
      parse it to verify it yields usable content *before* writing anything to
      local SQLite or Layer. On failure, persist zero rows, keep the Add flow
      open with a calm plain-English explanation and a helpful fallback (e.g.,
      1-tap "Search for it"), and on success persist the complete parsed item
      atomically so the destination screen opens with zero empty-shell flash.

## 7. Battery-conscious, local-first anticipation

On charge and Wi-Fi, prepare metadata, artwork and the content the user is
likely to play offline, so that opening the app feels instant and works
offline. Don't spend battery or a metered connection on speculation.

- [ ] Artwork, feeds and predicted episodes are warmed on disk by
      background workers (unmetered + charging for anything large). On-screen
      loads have priority over warming, and loads for rows that scrolled
      away are cancelled (LIFO).
- [ ] Memory caches return synchronously (`peek`). Disk caches are read off
      the main thread. The network is the last resort and never blocks a
      frame.
- [ ] Background work is idempotent and cheap when nothing changed, and it
      never makes visible state jump while the user is looking.
- [ ] **First-class offline and paused sources**: let users pause automatic
      updates on completed or temporary feeds cleanly — zero background
      retries, zero error banners, 100% of local content preserved and
      playable offline, with on-demand manual refresh still available.
- [ ] **Smart manual refresh**: Home pull-to-refresh and header refresh check
      only sources with a non-negligible empirical probability of having
      updated since their last fetch (skipping recently checked, deeply
      backed-off, and long-dormant sources), offering an explicit "Check all"
      override when nothing is expected; per-source pull-to-refresh always
      checks unconditionally.
- [ ] **Realistic cold-start & scale regression tests**: every Layer app must
      ship automated regression tests covering cold-start local hydration under
      concurrent background write load, realistic large datasets (30k+ rows /
      100+ MB), and permanently failing / backed-off sources.
- [ ] **No arbitrary list caps**: never silently truncate a user's feeds or
      episode history (e.g. hardcoded `40`/`500`/`1000` limits); back
      virtualized lists with indexed SQLite queries all the way to the true
      end.

## 8. One consistent indicator per fact

Show at most one progress indicator for any single ongoing operation on screen
at once, and render it consistently everywhere the same fact appears.

*Lessons:*
- Tapping Play on an episode showed a spinner inside the large Play button, a
  second ring spinning around the MiniPlayer ⏸ button, and a sweeping hairline
  across the top of the MiniPlayer all for the same playback connect.
- Refreshing a show spun a header `⟳` button, dropped a `PullToRefreshBox`
  spinner, and swept the 2 dp hairline simultaneously.

- [ ] **Playback loading** has one owner: the persistent bottom MiniPlayer's
      2 dp hairline (indeterminate while connecting/buffering → determinate
      once playing) plus its live status text (`Connecting…`, `Buffering…`).
      Row buttons and the Episode page Play button flip cleanly to `⏸` with no
      extra spinner; the Full Player sheet mirrors the same single 2 dp
      hairline + status text when it covers the MiniPlayer.
- [ ] **Feed refresh** has one owner: when content is already on screen, only
      the single 2 dp hairline under the header sweeps (no simultaneous header
      `⟳` spin or lingering pull-to-refresh spinner). When the pane is empty
      and auto-refreshing, hide the hairline and show only the single centered
      progress indicator + centered copy.
- [ ] **Empty, loading, and error panes** are always full-width and centered
      horizontally and vertically (`fillMaxWidth().fillParentMaxHeight(0.65f)`
      inside lists, `textAlign = TextAlign.Center`, `24–32 dp` horizontal
      padding). Never use `fillParentMaxSize(fraction)` before `fillMaxWidth()`.
- [ ] **Real measured progress — never fake indeterminate loops for measurable work**:
      for downloads, on-device model fetches, file transfers, and multi-step
      jobs where bytes or item counts are measurable, always wire every
      progress callback through to a determinate bar and human-readable figures
      (e.g. `142 MB / 1.7 GB · 8%`, or `42 MB downloaded` if total size is
      genuinely unknown). Never swallow progress callbacks or render an endless
      indeterminate sweep/spinner when a download is queued, stalled, or
      total-bytes is zero — show truthful plain-English status (e.g.
      `"Queued in Android AICore… (12 s)"`), detect stalls honestly, and offer
      explicit `Cancel` / `Retry`.

## 9. Crisp vector iconography, never emoji

Every UI icon is a vector `Icon` (e.g. `Icons.Rounded.*` / Material vector
drawables) tinted from `MaterialTheme.colorScheme`. Never render emoji or
dingbat characters (`🔍`, `⚙`, `⚡`, `✦`, `⟳`, etc.) in `Text(...)` as UI
icons — emoji ignore dynamic color themes, vary in baseline/optical weight
across font updates, and look amateur next to Material 3 typography.

- [ ] Use crisp Material vector icons (`Icons.Rounded.*` / `Icons.Filled.*` /
      XML vector drawables) for all buttons, tabs, chips, and status glyphs.
- [ ] Zero emoji or dingbat Unicode characters rendered as UI icons inside
      `@Composable` `Text(...)` or widget layouts.

## 10. Visually inspect rendered UI before shipping

Never ship a layout, component, or visual polish change from source code and
unit tests alone. Render it on an emulator (or device), capture full-screen
and zoomed crops across both folded phone width (`1080 × 2400`) and unfolded
Fold width (`1768 × 2208`) in dark and light themes and key states (playing,
paused, active timers/banners), and inspect every rendered image directly
before deploying.

*Lessons:*
- The initial two-row player deck compiled cleanly and passed unit tests, yet
  collapsed into a squished left-third strip when unfolded, shipped an
  undersized Play button, and left flanking pills misaligned — bugs obvious
  in one glance at a real screenshot.

- [ ] Capture and inspect rendered screenshots (full screen + zoomed crop of
      changed chrome) at both folded (`~360–411 dp`) and unfolded Fold
      (`~673 dp`) widths in light and dark modes before installing to a phone.
- [ ] Audit vertical centerlines, left/right rail alignment against adjacent
      lists, typography legibility, and interactive prominence visually — and
      iterate until zero optical flaws remain.

## 11. Layer is an optional companion

Apps with their own local data, such as Pods, are complete without Layer.
When Layer is there, they use it. When it isn't, nothing looks missing,
broken or unfinished.

*Lessons:*
- Pods' first-run screen opened with "Layer isn't on this phone", so a
  working podcast app introduced itself with a fault.
- Pods remembered its Layer grant after Layer was uninstalled, so an empty
  Home waited forever for shows that could not arrive.

- [ ] Every core task works without Layer. Local writes never wait for it.
- [ ] Without Layer, the UI has no install prompt, warning, error tint or
      dead button. Settings says where the data lives, in neutral words.
- [ ] Derive one mode (standalone, offered, connected) and use it on every
      surface. Layer being absent overrides a remembered grant.
- [ ] Until Layer has been checked, draw the standalone UI. Layer may add to
      that layout but never moves or replaces what is already there.
- [ ] Offer to connect at most once outside first run, in a card that stays
      dismissed. Settings always keeps the way back.
- [ ] Test Layer absent, installed but not connected, connected, and
      uninstalled after connecting.

## 12. Never block local state, IPC, or biometric unlock on network I/O

Local reads, local writes, and biometric prompts must stay instant even while
background sync is stalled over a slow 5G/Tailscale/DERP relay or completely
offline.

*Lessons:*
- `core/mobile.Node.SyncPeers` held `Node.mu` across `DialPeer` + `SyncWith`
  HTTP round-trips, freezing every `LayerProvider` `get`/`ids`/`set` across
  Codes, Pass, Pods, and Layer for 4–15 seconds whenever any app triggered
  `watch(syncNow=true)` or a background sync.
- Codes waited for `LayerProvider` IPC (`vault.load()`) before launching
  `BiometricPrompt`, turning a stalled background sync into a 4+ second blank
  "Unlock" screen.

- [ ] **Never hold state or IPC locks across network I/O**: separate the
      network-sync mutex (`syncMu`) from the in-memory state lock (`RWMutex`),
      capturing immutable snapshots under a sub-millisecond lock before any
      dial/HTTP call. Local reads and writes must stay `< 5 ms` mid-sync and
      offline, verified with a `go test -race` slow-peer latency test.
- [ ] **Never block biometric prompts or initial UI paint on IPC or sync**:
      a local Android Keystore identity triggers `BiometricPrompt` immediately
      on window focus; vault metadata, logos, trash, and `describe()` hydrate
      in parallel off the main thread.
- [ ] **Pre-ship latency & OS-contract checklist**:
      1. Cold-start to first meaningful paint (or `BiometricPrompt`) `< 300 ms`
         both online and with peer sync stalled/offline.
      2. Concurrent local reads/writes complete `< 50 ms` while network sync is
         in flight (no shared mutex across network I/O).
      3. Zero main-thread IPC, disk I/O, or JSON/HTML parsing (`StrictMode` /
         unit tests).
      4. `FLAG_SECURE`, clipboard sensitivity, and biometric lifecycle (`onStop`
         cancel, screen-off lock, Android 14+ identity sharing) verified.
      5. Folded (`~360 dp`) and unfolded (`~673 dp`) layouts inspected in light
         and dark themes, with zero crashes in `logcat` after real-device install.

## 13. Content-first scrolling chrome (headers and search scroll away)

Once the user starts scrolling into a feed, list, or reader, top chrome gets out
of the way. App headers, search boxes, and filter pills move smoothly off screen
1:1 with downward scroll to give a calm, full-screen content canvas, and slide
back 1:1 on upward scroll — without ever shifting or snapping content under the
thumb.

*Lessons:*
- Stacked top app bars, filter-pill rows, search fields, and bottom navigation
  bars ate ~160–220 dp of vertical viewport on folded screens while scrolling
  through Scroll (formerly Reed) and Pods, turning reading into peeking through a mail slot.

- [ ] Choose one pattern from [Top Chrome & Header Grammar](VISUAL_LANGUAGE.md#top-chrome--header-grammar).
      Searchable homes open into search. Streams put their filters on the
      title row. Long details give Back and the title back on the first
      upward scroll. Never stack a vanity title above a search field.
- [ ] Use `:design`'s `ScrollAwayScaffold` for each pane. Apply
      `statusBarsPadding()` once above it on a stationary opaque surface.
      Pass the measured height as top content padding. Keep the rails at
      16 dp inside each half of the open Fold and 24 dp on standalone
      medium screens. No app-local copies of the scroll connection.
- [ ] Keep chrome visible with touch exploration or when the content fits.
      Reveal it immediately on return to the top. Let partial drags settle
      in 180 ms with system motion scaling, toward where they were going once
      35% of the way there. Streaming output and programmatic
      jumps to the newest message must never hide the header.
- [ ] **Stay pinned when actively typing**: while a search field is focused or
      non-empty, keep the search chrome visible so the user never loses their
      query mid-edit; resume scroll-away as soon as search is dismissed.
- [ ] **Zero bottom-bar bloat**: never dedicate a persistent 64–80 dp bottom
      navigation bar to 1–2 low-frequency tabs — condense navigation into the
      scroll-away top rail, reserving persistent bottom space strictly for
      continuous live controls (such as Pods' playback deck).
- [ ] **Zero scroll jumps**: drive collapse via `graphicsLayer` offset and
      measured height (or matching top content padding), never sudden
      `AnimatedVisibility` removal that jumps rows under the user's thumb (§3).

---

## 14. Fixed action homes & consistent detail-screen chrome

- [ ] Pin a cutout-aware top bar and divider on details, readers and editors.
      Show Back, the title and a quiet subtitle from the first frame. Keep
      Back available during loading, on errors and when an item is missing.
      Section 13 applies to browsing lists and feeds.
- [ ] Give the bar at most one primary action, such as Edit or Save. Put
      secondary actions in the overflow menu. Group destructive actions
      last, below a divider, in the error color, and confirm before removal.
      Use vector icons and disclosure rows with at least 48 dp touch targets.
- [ ] Key saved state by destination and entity. Clear it on close or delete.
      Keep the editor’s starting revision and draft through background updates,
      and warn about stale content before saving.
- [ ] Open files and charts in a pane. Switch source, data and rendered
      views in place. One Back returns to the same spot in the underlying
      conversation or folder. Count unique results and attachments in the
      header and read Linux directories only when the owner opens them.

---

## 15. Spatial navigation discipline

Three semantic columns — **Context → Active → Detail** — are seen through one or two panes ([helm-navigation.md](helm-navigation.md)). Navigation state says where the owner is; layout only decides how much of it fits.

- [ ] **Only the owner navigates:** Taps, Back, notification taps, and explicit app opens count. Runs, swarms, screens, previews, background tasks, sync, and timers never open, close, replace, or move a pane; they update indicators and the contents of panes already open.
- [ ] **One state, no posture:** One serializable value holds the location. Navigation functions never take fold, width, or tabletop as input. Folding and unfolding change nothing in navigation state.
- [ ] **Detail belongs to its Active:** Detail open shows `[Active | Detail]` (collapsing Context; the one Collapse control is on Detail, and Active has no leading control). Detail closed shows `[Context | Active]` (with an Overview/Dashboard filling Active at rest). Re-expanding Context closes Detail; nothing hibernates off screen.
- [ ] **Drill right, stay right:** Going deeper inside Detail (`Files → Artifact`, `Board → Worker`) replaces only the Detail column. Active changes only when the owner opens a different entity.
- [ ] **Distinguish Up (`<`), Collapse, and Back:** `<` pops one Detail level; Collapse (on Detail) clears the entire Detail chain and re-expands Context; system Back dismisses transient UI and otherwise unwinds one navigation level (`detail.up` → close Detail → return slot → rest → Home filters → exit). The root decides this. A pane takes Back only while something transient is open in it.
- [ ] **Geometry is presentation state:** Context and Detail each keep their own preferred width beside Active (38/62 and 50/50 by default), so Active's width changes when Detail opens. On a continuous display, the owner may resize either split within readable minimums, and push Context or Detail out past its own edge; a separating hinge fixes the split. A width is kept only once the divider settles, and resizing never changes navigation. Pushing Detail out is not resizing but closing: below its minimum it keeps its readable width and slides out as Context comes in, closes only when let go past the threshold, passes the unsaved-changes guard, and reopens at its last readable width.
- [ ] **Bottom context expandables:** Live chat context (agents/Board, live screen, live previews, background tasks) surfaces as bottom expandable pills above the composer (48 dp targets). Unfolded, tapping opens Detail (collapsing Context) and highlights the active pill; folded, tapping pushes full-screen Detail.
- [ ] **Deterministic folding & enduring endings:** Folded always renders the deepest destination (`Detail ?: Active ?: Context`), never last-touched pane. When an open screen, preview, worker, or artifact ends or vanishes, its pane stays put showing an ended/unavailable state until the owner leaves.
- [ ] **Leaving never loses work:** Every exit from a dirty editor — including Home taps, bottom pills, Collapse, Back, and notifications — passes through one navigation guard.

## Red flags reviewers can grep for

| Pattern | Usually means |
|---|---|
| `collectAsState(null)` / `collectAsState(initial = null)` on a screen | a blank first frame (§2) |
| `fadeIn(` … `fadeOut(` in a screen-level `AnimatedContent` | a black dip on navigation (§3) |
| `PullToRefreshBox(isRefreshing = false` | a fake spinner that ignores the real refresh state (§1) |
| `repo.` / `runBlocking` / `HtmlCompat` / `Json` in a `@Composable` or click lambda | work on the main thread (§1) |
| `scrollToItem(0)` triggered by data changes | the list jumping under the thumb (§3) |
| `heightIn(min = 3x.dp)` / `size(28.dp)` on something clickable | a target under 48 dp (§5) |
| `markPlayed(…, false)` used as Undo | Undo that loses data (§4) |
| `TOGGLE` in a widget or notification intent | a stale icon that does the opposite of what it shows (§4) |
| `fillMaxWidth(0.66f).aspectRatio(1f)` on hero art | controls pushed off the screen when unfolded (§5) |
| `a.snack(` inside a `ModalBottomSheet` | feedback hidden behind the scrim (§4) |
| `CircularProgressIndicator` on Play buttons alongside MiniPlayer `Hairline` | duplicate indicators for the same playback load (§8) |
| `fillParentMaxSize(0.7f).fillMaxWidth()` | left-aligned 70%-wide empty/loading pane (§8) |
| Emoji / dingbat glyphs (`🔍`, `⚙`, `⚡`, `✦`) inside `Text(...)` as icons | unthemed, inconsistent UI chrome (§9) |
| Hardcoded `LIMIT 40` / `LIMIT 1000` on user history lists | silent truncation instead of indexed virtualization (§7) |
| Item actions placed below a global section in a sheet | split local/global scopes (§6) |
| Shipping UI changes without inspecting folded + unfolded screenshots | squished layouts, off-center pills, and misaligned rails (§10) |
| Individual source error / dead-feed count in Home header | persistent global nagging instead of quiet per-source handling (§6) |
| Single global `synchronized(lock)` wrapping both SQLite reads & writes | foreground hydration stalled behind background sync/refresh writes (§2) |
| `DELETE FROM *_fts WHERE col = ?` (without `MATCH`) inside a loop | O(N × table_size) full FTS table scan locking DB for tens of seconds (§2) |
| Synthesizing partial `peek` lists from sparse RAM caches or showing un-delayed spinners for local WAL reads | 1–2 item fragment flash or 1-frame spinner flash before 3 ms local hydration (§2) |
| Rendering raw `Throwable.message` / stored `lastError` directly in UI without a plain-English mapper | `XmlPullParser` / `CLEARTEXT` / Java exception jargon leaking to users (§6) |
| `sync.granted` or `sync.available` read directly in UI code | a surface that disagrees about whether Layer is there (§11) |
| Showing `"No show notes"` / empty text from `text.isEmpty()` without checking `loaded` & `isRefreshing` | lying to the user while local DB or RSS refresh is still hydrating (§2) |
| Inserting a feed/source shell row before fetching & parsing succeeds | reporting "OK" for a broken 0-episode iconless ghost item (§6) |
| Holding a Go/JVM state `Mutex` across `DialPeer` / HTTP / network I/O | 4–15 s IPC freeze across every Layer app during background sync (§12) |
| Gating `BiometricPrompt` launch on `LayerProvider` IPC or `vault.load()` | multi-second blank unlock screen whenever Layer is busy or cold (§12) |
| Indeterminate `LinearProgressIndicator()` / spinner or ignored `onDownloadProgress` callback on a file/model download | a fake forever-spinning bar that hides real byte progress or a stalled download (§8) |
| Permanently pinned top header + search box + filter row (or an 80 dp bottom nav bar for 2 tabs) over a scrolling feed/list | mail-slot viewport instead of content-first scroll-away chrome (§13) |
| Constant detail keys in `SaveableStateProvider` or revision-keyed editor drafts | state leaks across entities or edits disappear on refresh (§14) |
| `ScrollAwayScaffold` on a reader or destructive `InlineAction` below a document | Back or removal actions move with the content (§14) |
| File contents in `AlertDialog` or a separate Back step for source and data | the reader loses its place or needs extra navigation (§14) |
| Directory scans or scratch reads in a chat header | opening a chat does unrelated work and can inflate the file badge (§14) |
| Parallel boolean screen flags (`settingsOpen`, `skillScreen`, `review`) alongside a pane state | competing navigation systems replacing the left pane behind a stale right pane (§15) |
| Automatic companion opening (`CompanionPreference.Auto`) triggered by live run or swarm flows | background events teleporting the active conversation across the hinge without a tap (§15) |
| `split` or `posture` passed into a navigation reducer, or `navigate(...)` in a `LaunchedEffect` keyed on runtime state | layout-dependent or background-driven pane movement (§15) |
| Unscoped `BackHandler` inside a pane or route encoded as a string prefix (`"trigger/..."`) | wrong pane stealing Back or brittle multi-screen routing (§15) |
