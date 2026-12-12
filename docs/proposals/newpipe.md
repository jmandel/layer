# Proposal: PipePipe L (layer-aware NewPipe)

Status: proposal, no code yet. Explored 2026-12-11 against PipePipe v5.6.2
(client `dev` @ 7cdb1ff, 2026-12-10) and NewPipe v0.29.3 / `dev` @ 2026-12-08.

Goal: subscriptions, watch history, resume positions and playlists shared
between the two Pixels (and woodear), following [ADAPTERS.md](../ADAPTERS.md).

## What "NewPipe Enhanced" is

The package `InfinityLoop1309.NewPipeEnhanced` is **PipePipe**
(github.com/InfinityLoop1308/PipePipe, GPL-3.0, F-Droid and IzzyOnDroid under
that id). It's a hard fork of NewPipe from 2022 that never merged back:

- Three repos: `PipePipe` (meta repo: release tags, F-Droid metadata, wiki) pins
  `PipePipeClient` (the app, branch `dev`) and `PipePipeExtractor` (`main`) as
  submodules. Release tags exist only on the meta repo; the client and
  extractor are pinned by SHA (v5.6.2 → client `bd446b9`, extractor `60fbf00`).
  The client build includes the extractor as `includeBuild('../PipePipeExtractor')`.
- Divergence from NewPipe: of 631 Java/Kotlin files in PipePipe's app, 293
  share a path with NewPipe's and 65 are byte-identical. Database schema is
  version 902 (own numbering after NewPipe's 6) vs NewPipe's 9; backups aren't
  interchangeable (PipePipe ships a separate Backup-Converter). The tables he
  cares about (`subscriptions`, `streams`, `stream_history`, `stream_state`,
  `playlists`, `playlist_stream_join`, `remote_playlists`) still have the same
  shape in both.
- Services beyond YouTube are plugins since 5.6.0. A plugin's service id is a
  hash of its plugin id (built-ins keep 0–4), so `service_id` is the same on
  both phones.
- The author is experimenting with his own sync: `sync/DebugSync.kt` (debug
  settings only, 2026-12) row-diffs the whole SQLite database against a private
  server. Not usable for us (whole-DB, plaintext, his server), but it may grow
  into a feature; watch for it on each upgrade.

## Decision 1: which base

| | PipePipe (what he uses) | NewPipe upstream | Tubular |
|---|---|---|---|
| Features he'd keep | all | loses SponsorBlock, RYD, login, BiliBili/NicoNico, keyword/channel filters, sleep timer, danmaku, search-in-playlists, plugins | SponsorBlock + RYD only |
| Activity (last 6 months) | client 552 commits, extractor 248 | app 282, extractor 154 | last push 2026-07, last release 0.28.4 (2026-03) |
| Stable releases 2026 | 22 (every 2–3 weeks); ~7 were "YouTube stopped playing" hotfixes | 12 | 3 |
| Toolchain | Gradle 9.5.1, AGP 9.2.1, Kotlin 2.3.21 (separate plugin, `android.builtInKotlin=false`, kapt), Java 25 target, Room 2.8.4, ExoPlayer 2.18.7 | Gradle 9.9.1, AGP 9.5.2, Kotlin 2.4.21, Room 3 | NewPipe 0.28 |
| Structural churn | steady feature work in one Android app | `dev` is mid-rewrite to Kotlin Multiplatform (`shared/`, `desktopApp/`, `iosApp/`), Room 3 | — |
| Data migration from his phones | none (same schema) | needs the converter | needs the converter |

**Recommendation: fork PipePipe.** He'd lose features otherwise, his data
seeds without conversion, and NewPipe's own tree is being restructured under
us. Tubular is stale. The cost is PipePipe's release rate: when YouTube breaks
playback, the fork has to follow within days (see Maintenance).

Build: JDK 25 is already in `~/.gradle/jdks` (Voice uses it); the system JDKs
are 17/21/27. The unmodified client builds here in 6 min (see "Build check").

## Integration seam

Everything he wants lives in Room (`NewPipeDatabase.getInstance(ctx)`,
`newpipe.db`). The writes:

| Data | Written by | When |
|---|---|---|
| Resume position | `HistoryRecordManager.saveStreamState` ← `PlayerHistoryController` | pause, seek (also while paused), next/prev, queue jump, track change, end (progress = duration+1 s). Only stored if > threshold or > ¼ of the video. |
| Watched mark | `HistoryRecordManager.markAsWatched` (feed, long-press menu) | sets progress = duration, adds a history row with count 0 |
| Watch history | `HistoryRecordManager.onViewed` | each view: replaces the stream's latest `stream_history` row with `access_date = now`, `repeat_count + 1`, so in practice one row per stream |
| Subscriptions | `SubscriptionManager` (insert/upsert/delete) | subscribe, unsubscribe, imports, channel-info refresh |
| Local playlists | `LocalPlaylistManager` (`createPlaylist`, `appendToPlaylist`, `updateJoin`, `renamePlaylist`, `deletePlaylist`, `updatePlaylistDisplayIndex`) | user edits; `updateJoin` rewrites a playlist's whole join list |
| Saved remote playlists | `RemotePlaylistManager` (`onBookmark`, `deletePlaylist`, `updatePlaylists`) | bookmark / remove / reorder |

**Observing changes: Room's `InvalidationTracker`.** Register an observer on
`subscriptions, streams, stream_history, stream_state, playlists,
playlist_stream_join, remote_playlists` and schedule a pass (3 s debounce, 10 s
max, as in AntennaPod L). It sees every write, whichever code path made it, so
no upstream call sites need hooks. Our own applies also fire it; the next pass
finds nothing to do (base = local = layer), as ADAPTERS §5 expects.

**Reading** for a pass: plain SQL over Room's `openHelper.readableDatabase`
(a few queries joining `streams` with `stream_state` / `stream_history`). 10k
rows is milliseconds. Raw reads depend only on the schema, which is versioned
in `app/schemas/*.json` and easy to diff on upgrade.

**Applying** goes through the app's DAOs/managers, in one `runInTransaction`
per batch, so Room's Flowables refresh every list and the player's "resume
from" lookup sees it:
`streamDAO().upsert(StreamEntity)` → stream uid, then
`streamStateDAO().upsert`, `streamHistoryDAO().insert/delete`,
`subscriptionDAO().insert/deleteSubscription` (no network needed: the record
carries name and avatar), `LocalPlaylistManager.updateJoin/renamePlaylist/…`,
`RemotePlaylistManager.updatePlaylists`.

Follow-up work a user action would trigger: a new subscription only needs the
feed to refresh. PipePipe's `FeedLoadService` loads a whole group (default:
all subscriptions) in one job, and a channel with no `feed_last_updated` row is
always due, so one refresh covers any number of new channels (the AntennaPod
refresh-replacement incident doesn't apply). Confirm on device.

**Cross-device identity.** `streams`, `subscriptions` and `remote_playlists`
are unique on `(service_id, url)`, the extractor's canonical URL. Record id =
first 16 hex of SHA-256(`"<service_id>:<url>"`), with `service` and `url` as
fields. If an extractor upgrade ever changes a canonical URL form, that item
starts fresh (its old record stays). Local playlists have no natural key:
they get a random 16-hex id, mapped to the local `uid` in the base file.

## Data shapes

Collections (all under `newpipe.`; ids as above):

| Collection | Id | Fields | Notes |
|---|---|---|---|
| `newpipe.sub` | hash(service:url) | `service`, `url`, `name`, `avatar` | set; delete = unsubscribed. `notification_mode` stays per device. |
| `newpipe.s.<0-f>` | hash(service:url) | metadata: `service`, `url`, `title`, `uploader`, `uploaderUrl`, `dur`, `thumb`, `type`, `uploaded`; position: `pos`, `posAt` (written together); history: `seenAt`, `n.<install>` | one record per stream, bucketed by the id's first hex digit |
| `newpipe.pl` | random | `name`, `sort`, `thumb` | local playlists; delete = deleted |
| `newpipe.pl.<playlist id>` | hash(stream id + "#" + k) | `stream` (its `newpipe.s` id), stream metadata, `sort` | ordered list with sort keys; k = the k-th copy of that video in the playlist |
| `newpipe.bm` | hash(service:url) | `service`, `url`, `name`, `uploader`, `thumb`, `count`, `sort` | saved remote playlists; set + order |

Why these shapes:

- **Positions: LWW, newer wins.** `pos` and `posAt` go in one `set`. Apply the
  layer's value when its `posAt` is newer than local's (local `posAt` lives in
  the base, since `stream_state` has no timestamp). Within 1.5 s = equal.
  "Watched" needs no field of its own: NewPipe stores it as progress ≥
  duration − 60 s.
- **History: last-watched LWW + one view counter per device.** `seenAt` is the
  latest view (newest wins; equal to field LWW since stamps follow wall time).
  Each install writes only its own `n.<install>` field (a random 8-hex id kept
  in `no_backup`; the client exposes no device id), so the counters never
  conflict, and the app's `repeat_count` is their sum. A per-device
  record (ADAPTERS' `~<device>` shape) would double the record count of the
  largest collection; per-device *fields* in one record give the same merge.
- **Metadata in the record** so the other phone can create the `streams` row
  and show history and playlists offline, without the extractor.
- **One record carries position and history**, so the biggest collection is
  listed once per pass, and deleting from history (which in NewPipe removes
  both) is one tombstone. Clearing only one side ("clear watch history" keeps
  positions; "clear resume positions" keeps history) writes `seenAt`/`pos` as
  null instead of a tombstone.
- **Size.** A record is ~300–450 bytes of JSON. The 1 MB Binder limit then holds
  ~2,500 records per `list`; 16 buckets hold ~40k streams. The seed tool's dry
  run prints his real count first. If it's over ~25k, either use two hex digits
  (256 buckets) or don't sync streams last seen more than 2 years ago with no
  position: missing ≠ deleted, so retention just means "not in the layer", and
  the phone keeps its own rows. Choose before the first seed; changing buckets
  later is a migration.
- **Playlists like `antennapod.queue`**: moving a video rewrites only its key;
  the merged order is applied with `updateJoin(playlistId, streamIds)`.
  Duplicates in a playlist get distinct ids through `k`, the same on every
  phone.

Not synced: search history, feed/new-video state (`feed`, `feed_last_updated`),
login cookies, downloads, settings, plugins, SponsorBlock whitelist. Channel
groups (`feed_group*`) are a later phase.

## Player: the paused-player position (ADAPTERS §5)

PipePipe's `Player` keeps the ExoPlayer instance alive while paused (main,
popup, background, the mini player under the detail screen), and each queue
item keeps a "recovery" position. Pressing play continues from memory and the
next pause writes that old position back, undoing the other phone's progress.

Plan, same rule as AntennaPod L and Voice L:

- The stream that is **playing** here keeps its local position; the other
  phone's value applies after it pauses (and the local one wins anyway on the
  next pause, being newer).
- If an incoming position is for the stream that is **loaded and paused**, move
  the player: in-process via `PlayerHolder.getInstance().getPlayer()`, check
  `getCurrentStreamInfo()` matches and `isPlaying()` is false, then `seekTo(ms)`
  on the main thread. The sync runs inside PipePipe's process, so no
  `MediaBrowserCompat` round trip is needed. PipePipe saves on seek, so the
  database and the player agree afterwards.
- Other queue items keep their in-memory recovery position until played. Leave
  it (rare: they were played on this phone and then elsewhere while queued
  here); note it as a known gap.

These four Player methods are the only player API used; check them on every
upgrade.

## Seeding (from his current PipePipe, never into the fork)

PipePipe's Backup → Export writes a zip with `newpipe.db` (SQLite),
`newpipe.settings` (serialized Java map) and `preferences.json`. 5.6.0 added
scheduled backups, so a fresh export may already be on each phone.

- `tools/seed-newpipe` (Python, stdlib `zipfile` + `sqlite3`), run on woodear,
  reads one or two exports and prints JSONL `{coll, id, fields}`; a new generic
  `layer import <file.jsonl>` writes them with `Set` and `Flush` every 200
  records (the CLI's `set` is one segment per call), skipping fields that
  already match. Both stay small and idempotent. `--dry-run` prints counts and
  the largest bucket size.
- Two phones, both with history: union subscriptions and bookmarks; for each
  stream take the position from the export whose `access_date` is newer;
  `seenAt` = max, each export's counts go in its own `n.seed1` / `n.seed2`; `posAt`
  = that stream's `access_date` (or 1 if never in history), so any real
  change on a phone beats a seeded value. Playlists: the primary phone's, plus
  the other phone's playlists with names not already present.
- The fork never imports the zip (ADAPTERS: seed the layer only). On both
  phones PipePipe L starts empty and fills from the layer ("layer wins on first
  sync"). Settings can be carried over with PipePipe's settings-only import
  (`preferences.json`), which doesn't touch the database.
- The original PipePipe stays installed as the fallback; turn off its "open
  supported links" so YouTube links go to PipePipe L.

## Maintenance and rebasing

Layout mirrors the two upstream repos so `includeBuild('../PipePipeExtractor')`
resolves unchanged:

```
forks/pipepipe/LAYER.md
forks/pipepipe/update.sh              # tag → pinned SHAs → two subtree pulls → build → tests
forks/pipepipe/PipePipeClient/        # subtree --squash of PipePipeClient @ pinned SHA
forks/pipepipe/PipePipeClient/layer/  # fork-only: client/, sync/, fork.gradle
forks/pipepipe/PipePipeExtractor/     # subtree --squash, unmodified
```

Upstream files touched: **two**, one line each.

| File | Change |
|---|---|
| `settings.gradle` | `include ':layer:client', ':layer:sync'` |
| `app/build.gradle` | `apply from: "../layer/fork.gradle"` (app id `dev.mandel.pipepipe`, name "PipePipe L", minSdk 29, debug-key release signing, debug without the `.debug` suffix, `:layer:sync` dependency) |

Startup without touching `App.java`: `:layer:sync` contributes an
`androidx.startup` `Initializer` (WorkManager already depends on androidx.startup and its
manifest doesn't remove the provider) that
posts `LayerSync.start()` to the main looper, so it runs after
`App.onCreate()` has initialised services; it also registers
`ActivityLifecycleCallbacks` for `LayerSession` on every activity. If that
proves fragile, fall back to one line in `App.onCreate()` (a third file).

`:layer:client` compiles `android/client` in place, like AntennaPod L, but for
PipePipe's setup: the separate `org.jetbrains.kotlin.android` plugin (AGP's
built-in Kotlin is off), Java 25 target. Check `:app:dependencies` for
`-desktop` KMP artifacts (ADAPTERS §8).

Upgrade, per PipePipe release (every 2–3 weeks; within days when YouTube
breaks): `update.sh v5.6.3` reads the meta repo's submodule SHAs for the tag,
runs `git subtree pull --squash` for both, builds, runs `:layer:sync` unit
tests. What to diff each time: `app/schemas/…/<new version>.json` (columns we
read), the DAO/manager signatures listed above, `PlayerHolder`/`Player`
methods, and whether `DebugSync` became a user-facing feature.

Risk accepted: when YouTube breaks, PipePipe L is broken until the update is
pulled and built; the original PipePipe (auto-updated from F-Droid) covers the
gap, without sync.

## Phases

1. **Subscriptions + resume positions** (smallest useful slice). Collections
   `newpipe.sub`, `newpipe.s.*` with metadata + `pos`/`posAt` only. Module,
   fork.gradle, initializer, InvalidationTracker trigger, merge + base files,
   player seek-when-paused, `describe` for `newpipe.sub`. Seed tool and
   `layer import` for these two. Unit tests: merge, ids, tolerance, buckets.
   On device: seed, install on both phones, compare counts, hand a video over
   both ways with the player paused on the receiving phone.
2. **Watch history**: `seenAt`, `n.<install>`, clears and tombstones, Trash
   description (title / uploader) and an Undo path for "remove from history".
3. **Local playlists + saved remote playlists**: sort keys, duplicates, rename,
   delete with Undo; `newpipe.pl`, `newpipe.pl.*`, `newpipe.bm`.
4. Later: channel groups; maybe search history.

## Open questions (recommendation first)

1. **Base**: PipePipe (rec.) / NewPipe / Tubular. See Decision 1.
2. **Seed from one phone or both?** Both, merged by `access_date` (rec.), or
   only the phone he uses most (simpler, loses the other's history).
3. **History size policy**: decide after the dry run: 16 buckets if under ~25k
   streams (rec.), else 256 buckets, or a 2-year retention.
4. **Notification mode per channel**: per device (rec.: a phone you don't want
   buzzing) or shared.
5. **Startup hook**: `androidx.startup` initializer, two upstream files (rec.),
   or a line in `App.java`, three files but no ordering subtlety.
6. **App name/id**: "PipePipe L" / `dev.mandel.pipepipe` (rec., matches
   "AntennaPod L") or "NewPipe L".

## Build check

Unmodified PipePipeClient `dev` @ 7cdb1ff (v5.6.2) with PipePipeExtractor
`main` beside it: `JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-25-amd64-linux.2
./gradlew --no-daemon --no-scan :app:assembleDebug` succeeded in 6 min on a
cold Gradle 9.5.1 (it downloaded Android platform 37.0 for `compileSdk 37`).
Output: four per-ABI debug APKs of ~62 MB each (ABI splits are on; the fork
only needs `arm64-v8a`). No other setup was needed.
