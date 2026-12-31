# Layer visual language & iconography

One family of quiet, fast, personal instruments across every app in this repo.
[DESIGN.md](../DESIGN.md) defines the cryptographic and sync guarantees;
[UX_MANIFESTO.md](UX_MANIFESTO.md) defines the interaction promises; this
document defines the visual grammar, custom vector iconography, adaptive
launcher family, and zero-bloat packaging that make the apps feel unmistakably
sibling-crafted on a Pixel Fold (360 dp cover / 673 dp unfolded) and Pixel
Material You.

> **North Star:** **Codes** sets the calm, zero-chrome visual tone. **Pods**
> supplies the mature component patterns. **Pixel Material You** supplies the
> live color system. The launcher icon family is where individual app colors
> live; inside the apps, neutral surfaces dominate and color carries state.

---

## 1. Suite audit baseline

| App | Module / Path | UI stack | Current launcher icon | Key visual gaps to close |
|---|---|---|---|---|
| **Layer** | `android/app` (`minSdk 30`) | `MainActivity`: programmatic Views (`DeviceDefault.DayNight`); `AccessActivity` & `TrashActivity`: Compose + M3 dynamic | `@android:drawable/ic_lock_lock` (AOSP legacy, no adaptive/monochrome) | Unify `MainActivity` surfaces/text; replace `20 dp` gutter in Access/Trash with `16/24 dp`; add `window_bg` cold-start token |
| **Codes** | `android/totp` (`minSdk 30`) | Compose + M3 dynamic (`material-icons-core`) | `@android:drawable/ic_lock_idle_lock` (AOSP legacy) | Add adaptive + monochrome launcher; adopt shared `LayerTheme`, `window_bg`, and canonical `LayerIcons` |
| **Pass** | `android/pass` (`minSdk 30`) | Compose + M3 dynamic + `:vault` (`material-icons-core`) | `@android:drawable/ic_secure` (AOSP legacy) | Add adaptive + monochrome launcher; adopt shared `LayerTheme`, `window_bg`, and canonical `LayerIcons` |
| **Pods** | `android/pods` (`minSdk 30`) | Compose + M3 dynamic (`material-icons-core` + `material-icons-extended` (`Icons.Rounded.*`) + 4 XML drawables) | Custom adaptive + monochrome (`#4A3F9C` indigo + play/arcs) | Retire massive `material-icons-extended` once `:design` covers all glyphs; harmonize launcher geometry *(deferred until explicitly authorized)* |
| **Nightstand** | `apps/nightstand` (`minSdk 33`) | Pure Java Android Framework Views (`Theme.DeviceDefault`, always dark; zero Compose/MDC) | `@android:drawable/ic_lock_idle_alarm` (AOSP legacy) | Preserve `NightDream`/`PreviewActivity` OLED `#000000` clock & 6 user clock colors; add adaptive + monochrome launcher; switch `SettingsActivity` to `Theme.DeviceDefault.DayNight` and fix hardcoded status text colors |
| **DingDong** | `apps/dingdong` (`minSdk 28`) | Kotlin XML Views + MDC `Theme.Material3.DayNight.NoActionBar` | Custom adaptive only (no monochrome; `#FFE4B5` cream + multi-color bell) | Replace hardcoded light-only hexes in XML layouts **and** `EventLogActivity.kt` with `?attr/color*` (`colorPrimary`/`colorOnPrimary`, `colorError`/`colorOnError`, etc.) + `DynamicColors`; adopt sibling launcher + monochrome |

---

## 2. Core visual principles

| Principle | Expression |
|---|---|
| **Content first** | Search, content, and the active task fill the screen; persistent chrome earns every dp. |
| **Quiet until needed** | Neutral tonal surfaces dominate; accent color communicates user intent or live state. |
| **Geometry carries identity** | Shared corner grammar (`25%` art, `16 dp` tiles, `28 dp` search pills), `2 dp` strokes, and unified silhouettes bind the suite even when wallpaper colors change. |
| **One indicator per fact** | One progress hairline, badge, or status line per ongoing operation ([UX_MANIFESTO.md §8](UX_MANIFESTO.md)). |
| **Immediate continuity** | Opaque first frame, zero black dips, stale-while-revalidate everywhere ([UX_MANIFESTO.md §2–3](UX_MANIFESTO.md)). |
| **Pixel native** | Honor wallpaper Material You palette (except [Helm](#helm-the-neutral-instrument-layerpaletteinstrument)), system dark mode, system typography, edge-to-edge insets, and font scaling. |

**Strict prohibitions:** zero emoji or Unicode dingbats rendered as UI icons (`🔍`, `⚙`, `⚡`, `✦`, `⟳` in `Text`), zero gradients, zero decorative drop shadows, zero ornamental card-wrapping of every list row, and zero per-app accent overrides inside ordinary UI. Helm's fixed palette is the one exception, defined in §3 rather than in the app.

---

## 3. Color system & surface hierarchy

### Semantic color roles

Use Material 3 roles directly. One suite-wide rule inherited from Pods governs accent meaning everywhere:

> **`primary` signals user action and active progress. `secondaryContainer` marks selected controls and calm counts. `tertiary` signals system-managed/ambient state.**

| M3 role | Suite meaning | Examples |
|---|---|---|
| `primary` | User-initiated action, active progress, pinned state, or section emphasis | Play/Pause, Add, pinned offline download, active timer, active hairline progress, section labels |
| `onPrimary` | Content on solid `primary` controls | Filled play disc, primary CTA text/glyph |
| `primaryContainer` / `onPrimaryContainer` | High-emphasis active container | Primary hero action button, emphasized active card |
| `secondary` / `secondaryContainer` / `onSecondaryContainer` | Selected controls, calm grouping & counts | Selected `SegPill` segment, selected `FilterChip`, unplayed count badges (standard M3 & Pods convention) |
| `tertiary` | Ambient, automatic, or system-managed state | Smart Cache auto-cached bolt, background anticipation |
| `tertiaryContainer` / `onTertiaryContainer` | Quiet informational/mode banner | Pass `TEST VAULT` banner |
| `error` / `onError` / `errorContainer` | Destructive action, failure, or actionable warning | Delete confirmation, failed download/sync with Retry |
| `onSurface` | Primary information | Titles, account names, TOTP codes |
| `onSurfaceVariant` | Supporting metadata & passive icons | Subtitles, timestamps, search/overflow/settings icons |
| `outline` / `outlineVariant` | Necessary control borders & subtle tracks | `PlayRing` track, outlined cards, rare section dividers |
| `inverseSurface` | Transient feedback | Snackbar |

### Tonal surface tiers

Prefer tonal stepping over borders or drop shadows. Most screens use only 2–3 tiers:

| Tier | M3 token | Usage |
|---|---|---|
| −1 | `surfaceContainerLowest` | Rare recessed wells |
| 0 | `surface` / `background` | Window, primary screen canvas, ordinary scrollable lists |
| 1 | `surfaceContainerLow` | Bottom-triggered modal sheets (`PlayerSheet`, composer tool/model sheets), secondary panes |
| 2 | `surfaceContainer` | Persistent bottom bars (`MiniPlayer`, selection bar; optional `2 dp` tonal elevation) |
| 3 | `surfaceContainerHigh` | Search pill, suggested rows (Codes), segmented control tracks |
| 4 | `surfaceContainerHighest` | Progress hairline tracks, strongly differentiated nested controls |

### Dynamic color & static fallback

- **API 31+ (Android 12+):** Use `dynamicLightColorScheme(ctx)` / `dynamicDarkColorScheme(ctx)` in Compose, `DynamicColors.applyToActivitiesIfAvailable(app)` in MDC XML apps (DingDong), and `@android:color/system_*` in framework Views (Nightstand Settings).
- **API 28–30 fallback:** One shared static M3 palette seeded from restrained slate blue `#506682` (matching Layer's launcher hue) in both light and dark modes.
- Never hardcode text contrast; always pair `surface`/`*Container` with its matching `on*` role.

### Helm: the neutral instrument (`LayerPalette.Instrument`)

Helm reports the state of an agent acting on the owner's phone, so its colors
have to mean the same thing on every wallpaper. A warm wallpaper turns every
Material You surface one brown, and can put `primary` on the amber that says
"waiting on you". Helm therefore uses fixed colors. Every other app keeps the
default, `LayerPalette.Wallpaper`.

`HelmTheme` selects `LayerPalette.Instrument` and `LayerTypography` (§5). Helm
code calls `HelmTheme`, never `LayerTheme`.

| Tier | M3 role | Dark | Light | Usage |
|---|---|---|---|---|
| `canvas` | `surface`, `background` | `#08090B` | `#FCFCFD` | Chat, reader, single-pane Home |
| `rail` | `surfaceContainerLow` | `#111215` | `#F4F5F7` | Secondary panes, sheets |
| `card` | `surfaceContainer` | `#202227` | `#ECEEF1` | The owner's messages, cards, code on canvas |
| `control` | `surfaceContainerHigh`, `secondaryContainer` | `#2C2F36` | `#E2E5EA` | Selected rows and tabs, pills, menus |
| `stroke` | `outlineVariant` | `#33363D` | `#D5D9DF` | `1 dp` hairlines |

| Token | Compose | Dark | Light | Meaning |
|---|---|---|---|---|
| `ink` | `onSurface` | `#F2F3F5` | `#15171A` | Titles and prose |
| `ink2` | `onSurfaceVariant` | `#B9BDC6` | `#454A53` | Previews, section headers, passive icons |
| `ink3` | `LocalLayerSignals` | `#969BA5` | `#5D636E` | Timestamps, counts, quiet metadata |
| `accent` | `primary` | `#9CC2FF` | `#2F5FA8` | Primary actions and links |
| `attention` | `LocalLayerSignals` | `#FFB84D` | `#8A5200` | Waiting on the owner, and nothing else |
| `running` | `LocalLayerSignals` | `#5FD4B1` | `#0B6B54` | Work under way |
| `error` | `error` | `#FF8A80` | `#B3261E` | Failure and destructive actions |
| `outline` | `outline` | `#737882` | `#767B85` | Borders that identify a control |

- Every text and signal token reaches 4.5:1 on canvas, rail, card and control,
  and `outline` reaches 3:1. `HelmThemeContrastTest` checks both themes.
- Make text quieter with `ink3`, never with alpha. `onSurfaceVariant` at 72%
  falls below 4.5:1 in light mode.
- Section headers are `ink2`, not `primary`, so they stay quieter than the
  titles under them.
- Code chips are neutral: `card` on canvas; inside a message, `control` in dark
  and `canvas` in light.

### Cold-start window continuity (`pl_window_bg`)

Every standard full-screen activity binds `android:windowBackground` and API 31+ `android:windowSplashScreenBackground` to `@color/pl_window_bg` so cold launch → splash exit → frame 0 is one seamless opaque surface with zero white or black flash:

| Resource qualifier | `pl_window_bg` value | Notes |
|---|---|---|
| `values/` (API 28–30 light) | `#F9F9FF` | Static light surface |
| `values-night/` (API 28–30 dark) | `#111318` | Static dark surface |
| `values-v31/` (API 31–33 light) | `@android:color/system_neutral1_10` | Tone 99 approximation (M3 1.3 dynamic surface is ~tone 98) |
| `values-night-v31/` (API 31–33 dark) | `@android:color/system_neutral1_900` | Tone 10 approximation (M3 1.3 dynamic surface is ~tone 6) |
| `values-v34/` (API 34+ light) | `@android:color/system_surface_light` | Exact Pixel M3 dynamic light `surface` (zero frame-0 tone shift) |
| `values-night-v34/` (API 34+ dark) | `@android:color/system_surface_dark` | Exact Pixel M3 dynamic dark `surface` (zero frame-0 tone shift) |

**Explicit exemptions from opaque `pl_window_bg`:**
- **Helm (`@style/Helm`):** Uses `helm_window_bg` (`#FCFCFD`, night `#08090B`) to match its fixed `surface`. It needs no `-v31` or `-v34` variants, because it never follows the wallpaper. The assistant sheet (`@style/Helm.Sheet`) stays transparent.
- **Pass `AutofillAuthActivity` (`@style/Pass.Translucent`):** Must remain transparent so the biometric unlock prompt floats cleanly over the app being autofilled.
- **Nightstand `NightDream` (`DreamService`) & `PreviewActivity`:** Pure `#000000` OLED instrument surfaces.

### App-specific exceptions & migrations

- **Nightstand (OLED instrument exception):** `NightView` (hosted by `NightDream` and `PreviewActivity`) keeps pure `#000000` background, all six user-selectable low-glare clock colors (`#8B0000`, `#B34700`, `#B38F00`, `#2E8B57`, `#2F5FBF`, `#B0B0B0`), brightness dimming, and burn-in drift — never tinted by Material You. For `SettingsActivity`, switch its base theme from always-dark `Theme.DeviceDefault` to `Theme.DeviceDefault.DayNight` *before* applying `pl_window_bg`, and replace hardcoded status text colors (`SettingsActivity.java`) with theme-resolved system colors.
- **DingDong (dark-mode & M3 migration):** Replace hardcoded colors across both XML layouts **and** `EventLogActivity.kt` (programmatic white/black/status cards): `#F5F5F5` → `?attr/colorSurface`, `#000000` → `?attr/colorOnSurface`, `#333333` → `?attr/colorOnSurfaceVariant`, `#2196F3` + `#FFFFFF` text → `?attr/colorPrimary` + `?attr/colorOnPrimary`, `#FF5252` + `#FFFFFF` text → `?attr/colorError` + `?attr/colorOnError`, `#FFFFFF` spinner backgrounds → `?attr/colorSurfaceContainerHigh`.

---

## 4. Spacing, Pixel Fold breakpoints & shape grammar

### 4 dp spacing grid

| Token | Value | Usage |
|---|---:|---|
| `space.xs` | `4 dp` | Tight related elements (badge-to-button, label-to-value) |
| `space.sm` | `8 dp` | Icon-to-label, chip spacing, row trailing separation |
| `space.md` | `12 dp` | Art-to-text gap, internal control padding, search horizontal inset |
| `space.lg` | `16 dp` | Compact screen gutter, card internal padding, vertical rhythm |
| `space.xl` | `24 dp` | Section separation, Medium (unfolded) screen gutter, sheet horizontal padding |
| `space.2xl` | `32 dp` | Empty/notice pane horizontal inset |

> Retire the `20 dp` screen gutter in Layer's `AccessActivity` and `TrashActivity`; standardize on `16 dp` (compact) / `24 dp` (medium).

### Pixel Fold responsive layout (`360 dp` cover vs `673 dp` unfolded)

Size by available window width (`maxWidth >= 600.dp` = Medium), never by device name. Do not scale rows up when unfolded — invest the extra width in readable max-width columns or purposeful two-pane splits, preserving scroll, query, and active tasks across folds.

| Property | Cover (`360 dp`, Compact) | Unfolded (`673 dp`, Medium) |
|---|---:|---:|
| Outer screen gutter | `16 dp` | `24 dp` |
| Available content width | `328 dp` | `625 dp` |
| Search pill height | `56 dp` | `56 dp` |
| Standard row art | `48 dp` (Codes intrinsic cap `56 dp`) | `48 dp` (cap `56 dp`) |
| Two-pane list/detail split | Single pane | Activates at `>= 664 dp` (`24×2` gutters + `>= 280 dp` list + `16 dp` gap + `>= 320 dp` detail; fits `673 dp` unfolded Fold, collapses cleanly in split-screen) |
| Minimum interactive target | `48 × 48 dp` | `48 × 48 dp` |

Per-app unfolded behavior: **Codes** stays a centered single column (`maxWidth = 560 dp`) so TOTP digits keep predictable vertical scan alignment; **DingDong** centers controls (`maxWidth = 480 dp`); **Pass** and **Layer** use two-pane list/detail layouts when width and height allow; **Pods** splits 50/50 at `>= 664 dp` with a `1 dp` `outlineVariant` hinge line (shows | episodes, then episodes | episode), keeps cover-screen `12/16 dp` rails inside each `~336 dp` half, docks the player under the right half only, and marks the open row with `secondaryContainer`; **Helm** uses the 3-column workspace grammar ([UX_MANIFESTO.md §15](UX_MANIFESTO.md#15-spatial-navigation-discipline-3-column-left--right-progression)) — `[Home | Dashboard]` 50/50 at rest, `[Home | Active]` 38/62 when a chat/routine/skill/settings is open (the header's `Sidebar` button hides Home and brings it back as wide as it was), and `[Active | Detail]` 50/50 (always on the hinge when there is one) when Board, Files, SideChat, Artifact, Live Screen, or Trigger detail is open, with live agents/screens surfaced in the Dock rather than auto-opening panes; **Nightstand** recalculates clock size and drift bounds.

### Top Chrome & Header Grammar

Choose **one header per pane** by the task the owner opens it to do. These
patterns are the standard for new and updated screens. Older screens can
still have extra rows. Follow [§13 of the UX manifesto](UX_MANIFESTO.md#13-content-first-scrolling-chrome-headers-and-search-scroll-away)
for scrolling behavior.

**Pattern A — Search-first Home** (Codes, Pass, Pods, Leaf). Open a
searchable collection directly into a `56 dp` `PillSearch` with a `28 dp`
radius, `surfaceContainerHigh`, and `bodyLarge` input and placeholder. Give
the pill the remaining width, with `8 dp` above and below. Use one or two
trailing `48 × 48 dp` `LayerIconButton` targets. Keep persistent actions
such as More beside the pill. Inside it, Clear replaces any trailing action
while typing. **Never put a vanity app-name bar above or in place of search.**

**Helm is the exception.** Its Home has one `52 dp` row (`HomeHeader`) with the tabs,
Search and Settings, so the composer at the bottom has the full width.
Rows (`HelmRow`) are grouped by state and carry one `PresenceMark` at the end, or
the time when nothing is asked of the owner. They have no pills, dividers or buttons.
The list fades out over the dock, the one gradient allowed.

**Pattern B — Stream / Filter Home** (Scroll). When switching sources is
the primary task, use a single `56 dp` row. A compact, one-line `titleLarge`
heading returns to the top on tap and refreshes at the top. Fit a source
or filter strip with `labelMedium` labels and `48 dp` targets plus one or two
trailing actions on the same line. Move excess actions into More.

**Pattern C — Detail / Conversation / Secondary** (Helm ChatPane and What
Helm knows, Scroll Thread and Profile, Layer Trash and Access). Use
`LayerTopBar` with `LayerIcons.Back`, an ellipsized one-line `titleLarge`
heading, optional `bodySmall` subtitle in `onSurfaceVariant`, and trailing
actions. Choose `56 dp` for dense conversations and readers or `64 dp` for
roomier secondary screens. Heights are minima so larger type can fit.

**Shared rules for all three patterns**

- Align the pill, text rows and composer to the same rails. Use `16 dp` on
  compact screens and **inside each half** of an unfolded 50/50 split,
  with no extra outer gutter. Use `24 dp` on a standalone medium pane
  (`>= 600 dp`). Inset the outside edge of a `48 dp` button by
  `gutter - 12 dp` so the `24 dp` glyph lands on the rail.
- Apply `statusBarsPadding()` once on an opaque, stationary parent above
  the moving surface. Keep each pane clipped below the clock and icons.
  Never translate the status inset with the header or let rows show through.
- Use [`:design`'s `ScrollAwayScaffold`](../android/design/src/main/java/dev/mandel/layer/design/ScrollAwayChrome.kt)
  for homes and long details. Pass the body's scroll state and use the
  measured `top` as its `contentPadding`. The header tracks actual movement
  1:1 both ways and starts returning on the first reverse scroll. Never
  stack static headers, animate list padding or copy a nested scroll
  connection into an app.
- Pass `pinned = focused || query.isNotEmpty()` for search. Touch exploration,
  a list that fits and a return to the top keep the header visible automatically.
  Keep streaming auto-follow steady and the composer outside the scaffold.
- **Spatial anchoring:** A control triggered from the top bar (`More`,
  `Settings`, overflow) opens either a compact anchored `DropdownMenu` at the
  tap point or a pushed screen — never a `ModalBottomSheet` at the opposite
  edge of the screen. Reserve `ModalBottomSheet` for bottom-triggered controls
  (composer pickers, `MiniPlayer`, bottom action bars) and contextual list-item
  sheets.

### Shape grammar

| Token | Geometry | Usage |
|---|---|---|
| `shape.art` | `RoundedCornerShape(25)` (25% of shorter side; `12 dp` at `48 dp`) | Issuer logos, episode/show art, square thumbnails |
| `shape.tile` | `RoundedCornerShape(16.dp)` | Home show tiles, cards, grouped settings containers |
| `shape.search` | `RoundedCornerShape(28.dp)` (`56 dp` height) | Top-level pill search field (`surfaceContainerHigh`, transparent indicator, zero border/shadow) |
| `shape.pill` | `RoundedCornerShape(50)` (full capsule) | Filter chips, `SegPill` (`42 dp` track inside `48 dp` touch target), count badges |
| Sheets & dialogs | `28 dp` top corners / `28 dp` all corners | `ModalBottomSheet`, `AlertDialog` |
| Icon buttons | `CircleShape` | All `48 dp` touch targets |

### Unified progress hairlines (`Indicator.Ambient` vs `Indicator.Timed`)

Unify Pods' `2 dp` `Hairline` and Codes/Pass's `3 dp` `TimeBar` into one draw-only component family (reads animation/progress exclusively inside `Canvas` draw scope — zero per-frame recompositions, always reserves its height from frame 0):

| Variant | Thickness | Track / Fill | Usage |
|---|---:|---|---|
| `Indicator.Ambient` | `2 dp` | Transparent or `surfaceContainerHighest` / `primary` (or `tertiary` for background cache) | Feed refresh, downloads, playback position/buffering |
| `Indicator.Timed` | `3 dp` | `surfaceContainerHighest` / `primary` (transitions to `error` only at genuine expiry risk) | TOTP 30 s countdowns in Codes & Pass (smooth drain + `0.45 s` ease-out cubic refill) |

---

## 5. Typography, numerals & motion

Use the Pixel system sans-serif family (no bundled custom fonts). The table
below is the default scale; Helm uses `LayerTypography`, described after it.

| Suite role | M3 mapping | Size / Line height | Weight | Usage |
|---|---|---|---:|---|
| Screen title | `headlineSmall` / `titleLarge` | `24–28 / 32–36 sp` | 400 | Titled secondary screens (`Trash`, `Apps with access`) |
| Section title | `titleMedium` | `16–20 / 24–28 sp` | 500 | Sheet titles, group headers |
| Row title | `bodyLarge` | `16 / 24 sp` | 400 (600 when tinted/active) | List items, accounts, episodes |
| Supporting | `bodyMedium` | `14 / 20 sp` | 400 (`onSurfaceVariant`) | Subtitles, issuers, metadata |
| Label | `labelLarge` | `14 / 20 sp` | 500 | Buttons, chips, section labels (`primary`) |
| Caption | `labelMedium` / `bodySmall` | `12 / 16 sp` | 500 / 400 | Count badges, offline status, timestamps |
| Primary TOTP code | Custom `FontFamily.Monospace` | `22–25 sp` (`28 sp` suggested) | 500 | Thin-space split (`123 456`), `-0.5 sp` tracking, damped above `1.3×` fontScale |
| Inline TOTP / fingerprint | `FontFamily.Monospace` | `13–20 sp` | 400–500 | Pass inline OTP, vault key fingerprints |

### Helm's scale (`LayerTypography`)

Weight carries hierarchy: **600** names a thing, **500** labels a control or a
title already read, and **400** is for reading. Styles ask for the device's
`google-sans-flex` and fall back to the system default where it is missing.

| Usage | Style | Size / Line height | Weight | Tracking |
|---|---|---|---:|---:|
| Markdown H1 | `headlineSmall` | `22 / 28 sp` | 600 | `-0.2 sp` |
| Screen and sheet titles, H2 | `titleLarge` | `18 / 24 sp` | 600 | `-0.1 sp` |
| Card title, H3 | `titleMedium` | `16 / 22 sp` | 600 | `0` |
| Small card title, H4 and below | `titleSmall` | `14 / 20 sp` | 600 | `0` |
| Chat prose, composer | `bodyLarge` | `16 / 25 sp` | 400 | `0` |
| Tables, card body, code | `bodyMedium` | `14 / 20 sp` | 400 | `0` |
| Top bar subtitle | `bodySmall` | `12 / 16 sp` | 400 | `0` |
| Buttons, tabs | `labelLarge` | `14 / 20 sp` | 500 | `0` |
| Pills, badges | `labelMedium` | `12 / 16 sp` | 500 | `0.1 sp` |
| Timestamps, counts | `labelSmall` | `11 / 16 sp` | 500 | `0.2 sp` |
| Row title, needs you or unread | `LayerText.rowStrong` | `15 / 20 sp` | 600 | `0` |
| Row title, read | `LayerText.row` | `15 / 20 sp` | 500 | `0` |
| Row second line | `LayerText.rowMeta` | `13 / 18 sp` | 400 | `0` |
| Tool step or work summary | `LayerText.trace` | `14 / 20 sp` | 400 | `0` |
| Section header | `LayerText.section` | `13 / 18 sp` | 500 | `0` |

Markdown tables use a 600-weight header, `1 dp` `outlineVariant` lines between
rows, and right-aligned `tnum` figures in columns that hold only numbers.

### Tabular numerals (`tnum`) vs monospace

- **Tabular sans (`fontFeatureSettings = "tnum"`):** Use for live playback positions (`12:34`, `−18:45`), sleep timer countdowns, download progress/MB counters, and changing badge counts so adjacent text never jitters horizontally as digits tick.
- **Monospace (`FontFamily.Monospace`):** Reserve for discrete secrets/codes meant to be read character-by-character or copied (TOTP codes, passwords, vault fingerprints, CLI commands).

### Motion & zero-dip transitions

- **Ordinary screen navigation:** `0 ms` (`EnterTransition.None togetherWith ExitTransition.None`) with opaque destination `Surface` — never crossfade whole screens ([UX_MANIFESTO.md §3](UX_MANIFESTO.md)).
- **A workspace changing its panes:** The one exception. Where the panes stay in view and only their arrangement changes, as when Helm opens a detail beside a chat, they move as one opaque strip for `240 ms` (`LayerMotion.Spatial`). No fades, and no slide on compact screens or across a hinge ([helm-navigation.md](helm-navigation.md)).
- **Micro-transitions:** Press feedback `<16 ms` (next frame); selection tint `100 ms`; icon state toggle `120 ms`; segmented pill slide `160 ms`; status-line expand/collapse `180 ms`; modal sheets `240 ms`. Use standard Material easing; zero elastic overshoot; honor system reduced-motion settings.

---

## 6. Adaptive & monochrome launcher icon family

### Sibling grammar: Solid instruments

Every app in the suite uses **one opaque `#FFFFFF` geometric silhouette (`evenOdd`) on a muted, mineral-toned solid background** — no inner frames, no shadows, no gradients, no translucent overlapping layers. Because each foreground is a single opaque compound silhouette, **the exact same vector serves as both `<foreground>` and `<monochrome>`**, guaranteeing clean, crisp Pixel Material You themed icons with zero alpha-overlap artifacts.

All foreground geometry fits comfortably inside the `108 × 108` adaptive canvas's central `66 dp` safe circle (`r ≤ 33`, optically tuned to `r ≤ 29–30` for uniform breathing room inside Pixel's `r = 36` circular mask).

| App | Silhouette | Background hex | Color name | White contrast |
|---|---|---|---:|---:|
| **Layer** | Two stacked isometric planes | `#456075` | Slate blue | `6.60 : 1` |
| **Codes** | Six rounded digit cells (`3 × 2`) | `#396B63` | Eucalyptus | `6.07 : 1` |
| **Pass** | Diagonal key with circular bow & stepped teeth | `#536438` | Moss | `6.47 : 1` |
| **Pods** | Rounded play triangle + paired broadcast arcs | `#57568C` | Muted indigo | `6.74 : 1` |
| **Scroll** | Vellum with two rolled ends | `#97492F` | Terracotta | `6.34 : 1` |
| **Nightstand** | Crescent moon + four-point star | `#484F70` | Twilight | `7.99 : 1` |
| **DingDong** | Solid bell with crown & detached clapper | `#934F44` | Fired clay | `6.10 : 1` |

### Adaptive XML wrapper

One file in `res/mipmap-anydpi-v26/ic_launcher.xml` (plus `ic_launcher_round.xml`) covers API 26–32 and API 33+ — older Android versions cleanly ignore `<monochrome>` (matching Pods' existing setup). Each app references its own `pl_launcher_bg_<app>` color and `pl_launcher_<app>` foreground/monochrome mark:

```xml
<!-- Example for Codes (android/totp/src/main/res/mipmap-anydpi-v26/ic_launcher.xml) -->
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/pl_launcher_bg_codes" />
    <foreground android:drawable="@drawable/pl_launcher_codes" />
    <monochrome android:drawable="@drawable/pl_launcher_codes" />
</adaptive-icon>
```

Each foreground vector uses this exact wrapper (`108 × 108 dp`, `fillColor="#FFFFFFFF"`, `fillType="evenOdd"`):
```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="#FFFFFFFF" android:fillType="evenOdd" android:pathData="..." />
</vector>
```

### Verified `108 × 108` launcher `pathData` (optically proofed)

- **Layer (`pl_launcher_layer.xml`, bg `#456075`):**
  ```text
  M51.36 31.12 Q54 29.36 56.64 31.12 L78.64 44.32 Q82.16 46.96 78.64 49.6 L56.64 62.8 Q54 64.56 51.36 62.8 L29.36 49.6 Q25.84 46.96 29.36 44.32 Z
  M29.36 56.64 Q27.6 58.4 30.24 61.04 L51.36 75.12 Q54 76.88 56.64 75.12 L77.76 61.04 Q80.4 58.4 78.64 56.64 L75.12 54.88 L56.64 66.32 Q54 68.08 51.36 66.32 L32.88 54.88 Z
  ```
- **Codes (`pl_launcher_codes.xml`, bg `#396B63`):**
  ```text
  M34.26 35.2 H38.02 Q42.72 35.2 42.72 39.9 V47.42 Q42.72 52.12 38.02 52.12 H34.26 Q29.56 52.12 29.56 47.42 V39.9 Q29.56 35.2 34.26 35.2 Z
  M52.12 35.2 H55.88 Q60.58 35.2 60.58 39.9 V47.42 Q60.58 52.12 55.88 52.12 H52.12 Q47.42 52.12 47.42 47.42 V39.9 Q47.42 35.2 52.12 35.2 Z
  M69.98 35.2 H73.74 Q78.44 35.2 78.44 39.9 V47.42 Q78.44 52.12 73.74 52.12 H69.98 Q65.28 52.12 65.28 47.42 V39.9 Q65.28 35.2 69.98 35.2 Z
  M34.26 55.88 H38.02 Q42.72 55.88 42.72 60.58 V68.1 Q42.72 72.8 38.02 72.8 H34.26 Q29.56 72.8 29.56 68.1 V60.58 Q29.56 55.88 34.26 55.88 Z
  M52.12 55.88 H55.88 Q60.58 55.88 60.58 60.58 V68.1 Q60.58 72.8 55.88 72.8 H52.12 Q47.42 72.8 47.42 68.1 V60.58 Q47.42 55.88 52.12 55.88 Z
  M69.98 55.88 H73.74 Q78.44 55.88 78.44 60.58 V68.1 Q78.44 72.8 73.74 72.8 H69.98 Q65.28 72.8 65.28 68.1 V60.58 Q65.28 55.88 69.98 55.88 Z
  ```
- **Pass (`pl_launcher_pass.xml`, bg `#536438`):**
  ```text
  M58.75 52.1 L75.85 69.2 Q77.75 71.1 75.85 73 L73 75.85 Q71.1 77.75 69.2 75.85 L65.4 72.05 L69.2 68.25 L65.4 64.45 L61.6 68.25 L52.1 58.75 A16.15 16.15 0 1 1 58.75 52.1 Z
  M52.1 44.5 A7.6 7.6 0 1 1 36.9 44.5 A7.6 7.6 0 1 1 52.1 44.5 Z
  ```
- **Pods (`pl_launcher_pods.xml`, bg `#57568C`):**
  ```text
  M48 41.5 Q45 39.75 45 43.5 V64.5 Q45 68.25 48 66.5 L64 56.5 Q68 54 64 51.5 Z
  M30.8 36.6 A29 29 0 0 0 30.8 71.4 A2.75 2.75 0 0 0 35.2 68.1 A23.5 23.5 0 0 1 35.2 39.9 A2.75 2.75 0 0 0 30.8 36.6 Z
  M77.2 36.6 A29 29 0 0 1 77.2 71.4 A2.75 2.75 0 0 1 72.8 68.1 A23.5 23.5 0 0 0 72.8 39.9 A2.75 2.75 0 0 1 77.2 36.6 Z
  M38.4 42.3 A19.5 19.5 0 0 0 38.4 65.7 A2.75 2.75 0 0 0 42.8 62.4 A14 14 0 0 1 42.8 45.6 A2.75 2.75 0 0 0 38.4 42.3 Z
  M69.6 42.3 A19.5 19.5 0 0 1 69.6 65.7 A2.75 2.75 0 0 1 65.2 62.4 A14 14 0 0 0 65.2 45.6 A2.75 2.75 0 0 1 69.6 42.3 Z
  ```
- **Scroll (`android/scroll/src/main/res/`).** Vellum uses one opaque white
  `evenOdd` path in `drawable/pl_launcher_scroll.xml` for both layers. Its
  maximum radius is 29.61 dp. Pair it with app-local `pl_launcher_bg_scroll`
  (`#97492F`). Keep terracotta on the launcher. Use `LayerTheme`, `pl_window_bg`
  and 2 dp `ic_scroll_*` outlines in the reader. The feed splits at 664 dp
  with 16 dp list gutters and 24 dp detail gutters. The reader splits at 600 dp.
  See the [launcher comparison](proposals/scroll-icon-sheet.png).
- **Nightstand (`pl_launcher_nightstand.xml`, bg `#484F70`):**
  ```text
  M54 26 A28 28 0 1 0 82 54 A20 20 0 1 1 54 26 Z
  M68 29 Q69.5 38.5 79 40 Q69.5 41.5 68 51 Q66.5 41.5 57 40 Q66.5 38.5 68 29 Z
  ```
- **DingDong (`pl_launcher_dingdong.xml`, bg `#934F44`):**
  ```text
  M50 28 A4 4 0 0 1 58 28 V31 C68 33 73 41 73 52 V57 Q73 61 78 65 Q81 68 78 71 Q77 72 74 72 H34 Q31 72 30 71 Q27 68 30 65 Q35 61 35 57 V52 C35 41 40 33 50 31 Z
  M46 76 H62 Q60 82 54 82 Q48 82 46 76 Z
  ```

---

## 7. Unified `24 × 24` in-app iconography specification

### Optical grid & stroke contract

| Property | Specification | Rationale |
|---|---|---|
| Viewport | `24 × 24 dp` | Native Android/Material grid |
| Optical padding | `2 dp` (painted live box `(2,2)..(22,22)`) | Consistent breathing room beside typography |
| Stroke centerline | `(3,3)..(21,21)` | Keeps `2 dp` stroke strictly inside the live box |
| Stroke width | **`2.0 dp`** | Scales cleanly to `1.5 dp` at `18 dp` badges (whereas `1.75 dp` drops to `1.31 dp` and thins out on metadata and skip numerals) |
| Caps & joins | `round` / `round` (`StrokeCap.Round`, `StrokeJoin.Round`) | Warm, tactile Pixel harmony without blobby thick fills |
| Rendered sizes | `24 dp` (standard), `20 dp` (compact row/chip), `18 dp` (status badge) | Always inside `>= 48 dp` interactive hit targets |
| Source tint mask | `#FF000000` inside XML; always tinted at call site via `MaterialTheme.colorScheme` | Zero hardcoded UI colors inside vector assets |

### Filled-active vs outlined-passive balance

- **Outlined (`S`):** Default for navigation, actions, utilities, and inactive toggle states (`Search`, `Settings`, `Refresh`, `Sync`, `Download`, `PinnedDownloadCheck`, `Lock`, `Key`, `Trash`, `Archive`, `Filter`, `Close`, `Back`, `Add`, `Check`, `Bell`, inactive `SleepMoon`).
- **Filled (`F` / `FE`):** Reserved for primary media transport (`Play`, `Pause`), compact high-contrast status/identity badges (`LayerMark`, `AutoCachedBolt`, `More`), and explicit active toggle states (`SleepMoonFilled`, expanded by `1 dp` outward vs outlined `SleepMoon` to match optical mass).
- **RTL mirroring:** Set `android:autoMirrored="true"` on directional navigation (`Back`). Do **not** mirror physical time-direction controls (`Play`, `SkipBack10`, `SkipForward30`).

### Path type notation

- **`S` (Stroke):** `fillColor="@android:color/transparent"`, `strokeColor="#FF000000"`, `strokeWidth="2"`, `strokeLineCap="round"`, `strokeLineJoin="round"`
- **`F` (Fill):** `fillColor="#FF000000"`
- **`FE` (Even-Odd Fill):** `fillColor="#FF000000"`, `fillType="evenOdd"`

### Verified `24 × 24` custom icon catalog (27 semantic glyphs / 28 variants)

All paths below have been visually rendered and inspected at `72 dp` (grid), `24 dp`, and `18 dp` on both light and dark surfaces.

| # | Name (`LayerIcons.*`) | Resource (`res/drawable/`) | Mode & Tint | Exact `24 × 24` `pathData` |
|---:|---|---|---|---|
| 01 | `LayerMark` | `pl_layer_mark.xml` | **F** · `primary` / `onSurface` | `M11 3.25 Q12 2.65 13 3.25 L21 8 Q22 8.6 21 9.2 L13 14 Q12 14.6 11 14 L3 9.2 Q2 8.6 3 8 Z M3.5 12 L11 16.5 Q12 17.1 13 16.5 L20.5 12 L21.5 14.4 L13 19.5 Q12 20.1 11 19.5 L2.5 14.4 Z` |
| 02 | `Play` | `pl_play.xml` | **F** · `primary` / `onPrimary` | `M6.5 4.5 Q6.5 2.5 8.25 3.5 L20.25 10.75 Q22.25 12 20.25 13.25 L8.25 20.5 Q6.5 21.5 6.5 19.5 Z` |
| 03 | `Pause` | `pl_pause.xml` | **F** · `primary` / `onPrimary` | `M6.5 4 H8.5 Q10 4 10 5.5 V18.5 Q10 20 8.5 20 H6.5 Q5 20 5 18.5 V5.5 Q5 4 6.5 4 Z M15.5 4 H17.5 Q19 4 19 5.5 V18.5 Q19 20 17.5 20 H15.5 Q14 20 14 18.5 V5.5 Q14 4 15.5 4 Z` |
| 04 | `SkipBack10` | `pl_skip_back_10.xml` | **S** (ring) + **F** (`1`) + **FE** (`0`) · `onSurface` | **S:** `M11 5 H12 A8 8 0 1 1 4 13 M13 3 L11 5 L13 7`<br>**F:** `M7 11 L9 9.5 H10.25 V16.5 H8.75 V11.5 L7.75 12.25 Z`<br>**FE:** `M14.25 9.5 C16 9.5 17 10.75 17 13 C17 15.25 16 16.5 14.25 16.5 C12.5 16.5 11.5 15.25 11.5 13 C11.5 10.75 12.5 9.5 14.25 9.5 Z M14.25 10.9 C13.45 10.9 13 11.65 13 13 C13 14.35 13.45 15.1 14.25 15.1 C15.05 15.1 15.5 14.35 15.5 13 C15.5 11.65 15.05 10.9 14.25 10.9 Z` |
| 05 | `SkipForward30` | `pl_skip_forward_30.xml` | **S** (ring) + **F** (`3`) + **FE** (`0`) · `onSurface` | **S:** `M13 5 H12 A8 8 0 1 0 20 13 M11 3 L13 5 L11 7`<br>**F:** `M7 10 Q7.85 9.5 9 9.5 C10.45 9.5 11.2 10.25 11.2 11.4 Q11.2 12.4 10.25 12.85 Q11.4 13.25 11.4 14.5 C11.4 15.8 10.45 16.5 9 16.5 Q7.65 16.5 6.75 15.8 L7.4 14.6 Q8.15 15.15 8.95 15.15 Q10.05 15.15 10.05 14.3 Q10.05 13.5 8.8 13.5 H8.25 V12.2 H8.8 Q9.9 12.2 9.9 11.5 Q9.9 10.85 8.95 10.85 Q8.25 10.85 7.55 11.25 Z`<br>**FE:** `M14.5 9.5 C16.1 9.5 17 10.75 17 13 C17 15.25 16.1 16.5 14.5 16.5 C12.9 16.5 12 15.25 12 13 C12 10.75 12.9 9.5 14.5 9.5 Z M14.5 10.9 C13.75 10.9 13.4 11.65 13.4 13 C13.4 14.35 13.75 15.1 14.5 15.1 C15.25 15.1 15.6 14.35 15.6 13 C15.6 11.65 15.25 10.9 14.5 10.9 Z` |
| 06a | `SleepMoon` | `pl_sleep_moon.xml` | **S** · `onSurfaceVariant` (inactive) | `M11 3.055728 A9 9 0 1 0 20.944272 13 A7.164801 7.164801 0 1 1 11 3.055728 Z` |
| 06b | `SleepMoonFilled` | `pl_sleep_moon_filled.xml` | **F** · `primary` (active) | `M12 2 A10 10 0 1 0 22 12 A7.45356 7.45356 0 1 1 12 2 Z` |
| 07 | `AutoCachedBolt` | `pl_auto_cached_bolt.xml` | **F** · `tertiary` (Smart Cache) | `M13.75 2.75 Q14.5 1.75 14.25 3.25 L13 10 H19 Q20.5 10 19.5 11.25 L10.25 21.25 Q9.5 22.25 9.75 20.75 L11 14 H5 Q3.5 14 4.5 12.75 Z` |
| 08 | `PinnedDownloadCheck` | `pl_pinned_download_check.xml` | **S** · `primary` (user-pinned) | `M10 3 V13 M6 9 L10 13 L14 9 M3 16 V19 Q3 21 5 21 H11 M14.5 17.5 L16.75 19.75 L21 15` |
| 09 | `Download` | `pl_download.xml` | **S** · `onSurfaceVariant` | `M12 3 V15 M7 10 L12 15 L17 10 M4 16 V19 Q4 21 6 21 H18 Q20 21 20 19 V16` |
| 10 | `Search` | `pl_search.xml` | **S** · `onSurfaceVariant` | `M17 10 A7 7 0 1 1 3 10 A7 7 0 1 1 17 10 Z M14.95 14.95 L21 21` |
| 11 | `Settings` | `pl_settings.xml` | **S** · `onSurfaceVariant` | `M18.79 10.31 L20.91 10.75 L20.91 13.25 L18.79 13.69 L18 15.61 L19.19 17.42 L17.42 19.19 L15.61 18 L13.69 18.79 L13.25 20.91 L10.75 20.91 L10.31 18.79 L8.39 18 L6.58 19.19 L4.81 17.42 L6 15.61 L5.21 13.69 L3.09 13.25 L3.09 10.75 L5.21 10.31 L6 8.39 L4.81 6.58 L6.58 4.81 L8.39 6 L10.31 5.21 L10.75 3.09 L13.25 3.09 L13.69 5.21 L15.61 6 L17.42 4.81 L19.19 6.58 L18 8.39 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12 Z` |
| 12 | `Refresh` | `pl_refresh.xml` | **S** · `onSurfaceVariant` / `primary` | `M20 8 A8.5 8.5 0 1 0 20 16 M20 3 V8 H15` |
| 13 | `Sync` | `pl_sync.xml` | **S** · `onSurfaceVariant` | `M4 9 A8.5 8.5 0 0 1 20 8 M20 3 V8 H15 M20 15 A8.5 8.5 0 0 1 4 16 M4 21 V16 H9` |
| 14 | `Lock` | `pl_lock.xml` | **S** · `onSurfaceVariant` / `primary` | `M7 10 V8 A5 5 0 0 1 17 8 V10 M6 10 H18 Q20 10 20 12 V19 Q20 21 18 21 H6 Q4 21 4 19 V12 Q4 10 6 10 Z M12 14 V17` |
| 15 | `Key` | `pl_key.xml` | **S** (bow/shaft) + **F** (aperture) · `onSurfaceVariant` | **S:** `M15 9 A6 6 0 1 1 3 9 A6 6 0 1 1 15 9 Z M13.243 13.243 L21 21 M16 16 L18.5 13.5 M19.5 19.5 L21 18`<br>**F:** `M9.45 8.25 A1.2 1.2 0 1 1 7.05 8.25 A1.2 1.2 0 1 1 9.45 8.25 Z` |
| 16 | `Trash` | `pl_trash.xml` | **S** · `onSurfaceVariant` (`error` when destructive) | `M4 6 H20 M9 6 V4 Q9 3 10 3 H14 Q15 3 15 4 V6 M6 6 L7 19 Q7.15 21 9 21 H15 Q16.85 21 17 19 L18 6 M10 10 V17 M14 10 V17` |
| 17 | `Archive` | `pl_archive.xml` | **S** · `onSurfaceVariant` | `M5 4 H19 Q21 4 21 6 V9 H3 V6 Q3 4 5 4 Z M5 9 V18 Q5 20 7 20 H17 Q19 20 19 18 V9 M9 13 H15` |
| 18 | `Filter` | `pl_filter.xml` | **S** · `onSurfaceVariant` | `M3 6 H21 M6 12 H18 M9 18 H15` |
| 19 | `Close` | `pl_close.xml` | **S** · `onSurfaceVariant` | `M5 5 L19 19 M19 5 L5 19` |
| 20 | `Back` | `pl_back.xml` | **S** (`autoMirrored="true"`) · `onSurface` | `M11 4 L3 12 L11 20 M3 12 H21` |
| 21 | `Add` | `pl_add.xml` | **S** · `onSurfaceVariant` / `primary` | `M12 4 V20 M4 12 H20` |
| 22 | `More` | `pl_more.xml` | **F** · `onSurfaceVariant` | `M13.5 5.5 A1.5 1.5 0 1 1 10.5 5.5 A1.5 1.5 0 1 1 13.5 5.5 Z M13.5 12 A1.5 1.5 0 1 1 10.5 12 A1.5 1.5 0 1 1 13.5 12 Z M13.5 18.5 A1.5 1.5 0 1 1 10.5 18.5 A1.5 1.5 0 1 1 13.5 18.5 Z` |
| 23 | `Check` | `pl_check.xml` | **S** · `primary` / `onSurface` | `M4 12.5 L9.5 18 L20.5 7` |
| 24 | `Bell` | `pl_bell.xml` | **S** · `onSurfaceVariant` / `primary` | `M12 3 V5 M12 5 C8.1 5 5.5 7.8 5.5 12 V14 Q5.5 16 3.5 17.5 Q3 18 4 18 H20 Q21 18 20.5 17.5 Q18.5 16 18.5 14 V12 C18.5 7.8 15.9 5 12 5 Z M10 20 Q12 22 14 20` |
| 25 | `Board` | `pl_board.xml` | **S** · `primary` / `onSurfaceVariant` | `M5 4 H19 Q21 4 21 6 V18 Q21 20 19 20 H5 Q3 20 3 18 V6 Q3 4 5 4 Z M9 4 V20 M15 4 V20` |
| 26 | `Clock` | `pl_clock.xml` | **S** · `primary` / `onSurfaceVariant` | `M21 12 A9 9 0 1 1 3 12 A9 9 0 1 1 21 12 Z M12 7 V12 L15.5 14` |
| 27 | `Sidebar` | `pl_sidebar.xml` | **S** · `onSurface` | `M5 4 H19 Q21 4 21 6 V18 Q21 20 19 20 H5 Q3 20 3 18 V6 Q3 4 5 4 Z M9 4 V20` |

### Dock

In Helm, one bar above the composer shows what's live in a chat, and its browser for as long as it has tabs. Whatever else is finished or only open has its place in Files, and its receipt in the thread. A browser nobody is using comes last, with its icon in place of a mark.

- **Bar:** `40 dp` to look at in a `48 dp` target, `surfaceContainer` with a `1 dp` `outlineVariant` stroke. One item has its whole label and a chevron. With more, the bar is split like the header's Files and More: the lead takes the width it's left and opens what it names, and a toggle that never shrinks shows `+N` and a chevron.
- **Order:** a call under way, a failed or stopped watch, whatever else waits for the owner, what's running (browser, live screen, agents, tasks), then what's set to run (a preview, a watch, the plan). A call to approve has its own card above the dock instead.
- **Attention:** the toggle has a mark only when something it hides needs the owner (circle) or failed (square). It's then also first in the tray. Shape and color say it together, never color alone.
- **Tray:** opens upward from the bar in `180 ms`, without overshoot, with everything but the lead in `48 dp` rows of one line. It's at most `216 dp` or 35% of the screen high, whichever is less, and scrolls. The transcript gives way, so nothing is drawn over it. It closes on a choice, on Back, when the keyboard comes up, and when there's nothing left for it. Opening it sends the keyboard away.
- **Speech:** the lead speaks up by itself only when it's urgent, and the toggle only when something it hides is ("2 more, Browser needs you"). Rows never do, and a call's clock isn't read out.
- **Over, but still beside the chat:** what was live when its pane was open stays named ("Cedar Dental · Ended") until the pane closes.
- A stopped watch opens a small sheet with why, Restart and Dismiss. A watch's next check draws near as a thin line at the lead's foot runs out, in the draw phase only. The button to the newest line sits beside the bar, never over the transcript.

### Receipts

A step that started something keeps a `48 dp` line under it: an icon, a few words and a chevron, in the thread's quiet ink. Agents have one from the moment they're spawned (`3 agents`, and `· 1 waiting` when none of them is running). A call has one once it was answered and is over (`Call · Cedar Dental · 4m`). It opens the board, or the call with its transcript. A receipt is part of its step's list item but outside the fold, so it stays when finished steps are folded.

### Tab cards

A page Helm shows or hands over is a card in the thread, like a deliverable: `surfaceContainer`, `TileShape`, one tap target, no picture. It has the page's title (`titleMedium`, two lines), its real host with how it stands (`Needs you`, `You're in control`, `Live`, `Reopens page`, or nothing), and Helm's note (`bodyMedium`, three lines). Only a card that needs the owner has the `1.5 dp` `attention` edge. It's under its step, then under the finished answer, outside the fold. The newest card of a tab is whole and the earlier ones are receipts.

### Chat and composer

- **Composer:** one `56 dp` row at rest; once focused or holding anything, the message with its actions under it. Send is a solid `primary` circle, Stop an `onSurface` circle.
- **Work:** two or more finished steps in a row are one `48 dp` line until opened. The step under way and any that failed stay outside it. Each entry still has its own list item, because the spine and every jump scroll to places in the path.
- **Width:** prose stops at `640 dp`, centered. Tables, code and deliverables use the whole pane.
- **Bars:** no line under a header until something has scrolled beneath it.

- **Words only:** where nothing can be attached, as in a side chat or a note to the agent on a call, `CompactComposer` is the same box in one row.
- **Swarm:** `AgentAvatar` gives each agent a `24 dp` monogram whose tint follows from its name. Only the avatar is tinted, in hues no signal has.

### Who has it: browser and live screen

A page and a phone screen that Helm drives share one frame (`Ownership.kt`). It's always `1.5 dp` wide, so nothing resizes as it changes hands.

| Driver | Frame | Says | Solid button |
|---|---|---|---|
| Helm | `accent` | Live · the site or app | **Take control** (page), **Take over** (screen) |
| Needs you | `attention` | The reason, on `attentionContainer` | **Take control** |
| You | `stroke` | The editable address, or "You're in control" | **Return to Helm**, neutral |

- There's one way to change hands at a time. Taking control answers the request, so it's never beside a second button that ends it.
- A page opened from a card while Helm isn't using it is on loan: the owner can use it, the frame stays Helm's, and it goes back when the pane closes or they send a message. **Take control** keeps it until **Return to Helm**.
- **Return to Helm** after a handoff also tells an idle chat "Done, back to you.", so Helm goes on by itself.
- The browser has one `52 dp` bar with `48 dp` targets. Back a page, Forward, Reload, Close tab and, with more than one, Close all tabs are in its overflow. Below `600 dp` the tabs are behind an "N tabs" button; from there up they're a strip.
- The live screen goes back to Helm a few seconds after the last touch, and says so.
- **Open screen**, under a miniature, does what tapping the miniature does: it shows the live screen inside Helm, which keeps working. **Move to phone** pauses Helm and moves the app to the phone's own display. It's in the live screen's controls, and replaces **Open screen** only when the preview is blocked and Helm keeps getting stuck.

### Calls

- The bar says `Live · 02:00 · Gemini Live`. Time counts from the answer; until then the bar and the dock say `Dialing`, `Ringing` or `Connecting` instead. Under it is the sound of the last few seconds, theirs going left in `ink` and Helm's right in `accent`. The engine, line, phase and bridge counters are in Call details.
- Who speaks is in weight 600. Notes and lookups are indented and `ink2`.
- A silence that was too long is a thin red rule with its length. Only one that's still going has `errorContainer`.
- To approve a call: "Call <name>?", its time limit or that it has none, what will be shared, the voice behind one row, then **Approve & dial** and **Deny**. A request left open when Helm restarts becomes one line, "Approval expired · Request again".

### Deck, routines and lists

- What needs the owner comes first. The first is a card with its action; the rest are rows. The card has the amber edge only when it waits on the owner, not when something failed.
- A running card opens on tap and has one Stop. Everything else about it is in its overflow.
- With nothing going on, one line in `ink2` says what's next. The health line shows only when something Helm depends on is missing.
- A routine's row has its cadence, its next run and small ticks for its last runs, red where one failed. The same failure several times in a row is one row with a count. Ages in lists are relative; the routine's own page has exact times.
- A routine's page leads with when it runs next, then **Run now** and **Pause**. What it runs with is under Setup. Its runs are one timeline, with the outcome first.
- Empty sections aren't shown. Paths and other internals are under Advanced.
- Settings are `16 dp` cards (`HelmGroup`) under quiet labels, with no lines between them.

### Artifacts

Prose, images and PDF pages are in the pane itself. Copy is the one icon in the bar. Unfolded, a comment is written under the document, whose passage stays marked in `primaryContainer`; folded, in a sheet. What's been written waits in a solid pill, `N comments · Send review`.

### Compose & View consumption (single source of truth)

**Android `VectorDrawable` XML is the one canonical authored format.**
- **Compose:** Consume via `Icon(painterResource(LayerIcons.Search), contentDescription = ..., tint = ...)` (or `ImageVector.vectorResource(LayerIcons.Search)` when an `ImageVector` type is required). Compose `Icon` automatically tints the `#FF000000` mask with `LocalContentColor.current`.
- **Android Views (DingDong, Nightstand Settings, Layer `MainActivity`):** Calling `setImageResource(LayerIcons.Search)` alone renders opaque black on dark surfaces — always apply a theme tint (`app:tint="?attr/colorOnSurfaceVariant"` in XML, or `ImageViewCompat.setImageTintList` / `Drawable.setTint(...)` in code).
- **Notifications & launcher shortcuts:** Notification small icons use alpha only, so `#FF000000` masks work directly. Pinned launcher shortcuts (e.g., Pods' `ic_shortcut_play.xml`) are **not** auto-tinted by the launcher and keep dedicated colored vector drawables.

```kotlin
// Inside android/design/src/main/java/dev/mandel/layer/design/LayerIcons.kt
object LayerIcons {
    @DrawableRes val LayerMark = R.drawable.pl_layer_mark
    @DrawableRes val Play = R.drawable.pl_play
    @DrawableRes val Pause = R.drawable.pl_pause
    @DrawableRes val SkipBack10 = R.drawable.pl_skip_back_10
    @DrawableRes val SkipForward30 = R.drawable.pl_skip_forward_30
    @DrawableRes val SleepMoon = R.drawable.pl_sleep_moon
    @DrawableRes val SleepMoonFilled = R.drawable.pl_sleep_moon_filled
    @DrawableRes val AutoCachedBolt = R.drawable.pl_auto_cached_bolt
    @DrawableRes val PinnedDownloadCheck = R.drawable.pl_pinned_download_check
    @DrawableRes val Download = R.drawable.pl_download
    @DrawableRes val Search = R.drawable.pl_search
    @DrawableRes val Settings = R.drawable.pl_settings
    @DrawableRes val Refresh = R.drawable.pl_refresh
    @DrawableRes val Sync = R.drawable.pl_sync
    @DrawableRes val Lock = R.drawable.pl_lock
    @DrawableRes val Key = R.drawable.pl_key
    @DrawableRes val Trash = R.drawable.pl_trash
    @DrawableRes val Archive = R.drawable.pl_archive
    @DrawableRes val Filter = R.drawable.pl_filter
    @DrawableRes val Close = R.drawable.pl_close
    @DrawableRes val Back = R.drawable.pl_back
    @DrawableRes val Add = R.drawable.pl_add
    @DrawableRes val More = R.drawable.pl_more
    @DrawableRes val Check = R.drawable.pl_check
    @DrawableRes val Bell = R.drawable.pl_bell
    @DrawableRes val Board = R.drawable.pl_board
    @DrawableRes val Clock = R.drawable.pl_clock
    @DrawableRes val Sidebar = R.drawable.pl_sidebar
}
```

---

## 8. Concrete zero-bloat rollout plan

### 8.1 Shared `android/design` Gradle module (`dev.mandel.layer.design`)

Add `:design` to `android/settings.gradle.kts` as a tiny, zero-bloat Android library (`minSdk = 30`, `resourcePrefix = "pl_"`):

```text
android/design/
  build.gradle.kts                  # Compose UI + Foundation + Material 3 ONLY (zero material-icons-*)
  src/main/
    java/dev/mandel/layer/design/
      LayerTheme.kt                 # Dynamic API 31+ / static #506682 fallback + MaterialTheme + tokens
      LayerTokens.kt                # space, shape, icon sizes, touch minimum, screenGutter(width)
      LayerIcons.kt                 # @DrawableRes semantic catalog (pl_*.xml)
      LayerChrome.kt                # PillSearch, LayerTopBar, LayerIconButton and progress hairlines
      ScrollAwayChrome.kt           # ScrollAwayState and ScrollAwayScaffold
    res/
      drawable/
        pl_*.xml                    # 25 canonical 24x24 UI vectors + 6 canonical 108x108 launcher marks
      values/pl_colors.xml          # Fallback light pl_window_bg (#F9F9FF) + 6 pl_launcher_bg_<app> hexes
      values-night/pl_colors.xml    # Fallback dark pl_window_bg (#111318)
      values-v31/pl_colors.xml      # @android:color/system_neutral1_10
      values-night-v31/pl_colors.xml# @android:color/system_neutral1_900
      values-v34/pl_colors.xml      # @android:color/system_surface_light (exact M3 light surface)
      values-night-v34/pl_colors.xml# @android:color/system_surface_dark (exact M3 dark surface)
```

**Strict hygiene rules for `:design`:**
- Zero direct `material-icons-core` or `material-icons-extended` dependencies in `:design` (note: Compose BOM `2024.09.03` / Material 3 `1.3.x` still pulls `material-icons-core` transitively until upgraded to Material 3 `1.4+`; the immediate big win is retiring `material-icons-extended` and all direct `Icons.*` imports).
- Zero runtime initialization, zero vault/sync/playback/network dependencies.
- Consumed directly via `implementation(project(":design"))` by `:app`, `:totp`, `:vault`, `:pass`, and (once ready) `:pods`.

### 8.2 Standalone XML sync for Nightstand & DingDong

`apps/nightstand` (pure Java Views, zero Compose/MDC) and `apps/dingdong` (Kotlin XML Views + MDC) live in independent Gradle builds outside `android/settings.gradle.kts` and must stay Compose-free. Keep them in lockstep with a tiny stdlib-only Python sync tool:

- **`tools/design-resources.json`** — explicit allowlist of canonical vectors + launcher mark + color subset for each standalone app (`nightstand`: `settings, back, check, close, sleep_moon` + `nightstand` launcher + framework colors; `dingdong`: `bell, settings, back, check, close, more, add` + `dingdong` launcher + M3 colors).
- **`tools/sync-design-resources.py`** — copies byte-identical canonical XMLs from `android/design/src/main/res/drawable/` into each standalone app's `res/drawable/` (and generates their `pl_colors.xml`), tracks generated files in a manifest, and supports `--check` for drift detection in CI/pre-commit.

### 8.3 Phased migration order (Pods-safe)

| Phase | Scope | Verification gate |
|---|---|---|
| **Phase 1 — Foundation** | Create `android/design` (`:design` in `android/settings.gradle.kts`) with the 25 UI vectors, 6 launcher marks, `pl_window_bg` (`v31` + `v34`) qualifiers, `LayerTheme`, `LayerTokens`, `LayerIcons`, `Hairline`, `PillSearch`, `TwoLineRow`. | `:design:assembleDebug` passes; zero direct `material-icons-*` deps in `:design` |
| **Phase 2 — Launchers everywhere (non-Pods)** | Wire single-file `mipmap-anydpi-v26` adaptive + monochrome launchers (`pl_launcher_bg_<app>` + `pl_launcher_<app>`) into `:app` (Layer), `:totp` (Codes), `:pass` (Pass), `apps/nightstand`, and `apps/dingdong` via `tools/sync-design-resources.py`. | All 5 icons render cleanly in Pixel circle + Material You monochrome on Fold |
| **Phase 3 — Codes, Vault, Pass, Layer** | Replace duplicated `dynamicDarkColorScheme` boilerplate with `LayerTheme`; wire `pl_window_bg` cold-start themes (keeping `Pass.Translucent` exempt); migrate `Icons.Filled.*` → `LayerIcons.*` and drop direct `material-icons-core`; unify Access/Trash `20 dp` → `16/24 dp` gutters and `MainActivity` surfaces. | Cold-start dark/light has zero flash; autofill overlay stays transparent; unit tests pass |
| **Phase 4 — DingDong & Nightstand Settings** | Migrate DingDong XML layouts and `EventLogActivity.kt` to `?attr/color*` (`colorPrimary`/`colorOnPrimary`, `colorError`/`colorOnError`, etc.) + `DynamicColors.applyToActivitiesIfAvailable`; switch Nightstand `SettingsActivity` to `Theme.DeviceDefault.DayNight`, replace hardcoded status colors, and apply `16/24 dp` rhythm (leaving `NightDream`/`PreviewActivity` OLED clock untouched). | DingDong passes Dark Mode + Material You check; Nightstand Settings readable in light & dark; OLED clock remains `#000000` |
| **Phase 5 — Pods (deferred)** | Once authorized: inventory remaining Pods `Icons.Rounded.*` references (e.g., `Tune`, `Speed`, `CloudDone`/`CloudOff`, `GridView`/`ViewList`, `AutoAwesome`, `Sort`, `QueueMusic`, `AddToHomeScreen`), add missing glyphs to `:design`, swap `PodsTheme`/`Hairline`/`PillSearch`/`TwoLineRow`/launcher to `:design`, and **delete `material-icons-extended` from `android/pods/build.gradle.kts`**. | Zero `material-icons-extended` references; APK/dex size drops; full Pods test suite green |

---

## 9. Review checklist

- [ ] Each pane uses one [canonical header](#top-chrome--header-grammar). Check both scroll directions, search, TalkBack and the status inset.
- [ ] No emoji or Unicode dingbats used as UI icons anywhere (`Text(...)` or XML). In Helm, `UiGrammarTest` fails on them, and on raw colors, stock `Card`, faded text, labels in capitals and rows with buttons in Home.
- [ ] Every clickable icon/chip/pill has a `>= 48 dp` interactive target even when visual chrome is smaller.
- [ ] `primary` is used for user action/active progress, `secondaryContainer` for selected segments/chips and calm counts, and `tertiary` for automatic/ambient state.
- [ ] All full-screen activities (explicitly exempting Pass `AutofillAuthActivity` translucent overlay and Nightstand `NightDream`/`PreviewActivity` OLED surfaces) bind `android:windowBackground` and `windowSplashScreenBackground` to `@color/pl_window_bg` (with `values-v34` exact system surface tokens).
- [ ] All Views rendering `#FF000000` vector masks apply explicit theme tinting (`app:tint` / `imageTintList`).
- [ ] All ticking clocks, playback timers, and live counters apply `fontFeatureSettings = "tnum"`.
- [ ] Every launcher icon defines `mipmap-anydpi-v26` (`ic_launcher.xml` + `ic_launcher_round.xml`) with `<monochrome>` pointing to one opaque `evenOdd` silhouette inside `r ≤ 33`.
- [ ] Every new `24 × 24` in-app glyph uses `2.0 dp` rounded stroke (or deliberate filled balance), `2 dp` optical padding, `#FF000000` tintable mask, and is visually proofed at `24 dp` and `18 dp` in both light and dark modes before merging.
