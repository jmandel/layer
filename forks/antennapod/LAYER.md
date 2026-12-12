# AntennaPod L: the layer fork

Upstream AntennaPod 3.13.0 (`git subtree`, squashed) with three additions:

- **Layer sync**: subscriptions, episode progress and the queue are kept in
  the layer (see the monorepo's DESIGN.md), so both phones and woodear share
  them.
- **User agent setting**: Settings → Downloads → User agent: AntennaPod
  default, none, or a desktop Chrome string. Some podcast hosts insert
  different (or fewer) ads depending on the user agent.
- **Media browser progress**: episode items from the media browser carry
  played state and position (below), for Nightstand and Android Auto.

It installs beside upstream AntennaPod: application id `dev.mandel.antennapod`,
name "AntennaPod L", provider authority `dev.mandel.antennapod.provider`.

## Build

AntennaPod needs JDK 21 and its own Gradle (9.x, AGP 9). From `forks/antennapod`:

    echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # once
    JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :app:assembleFreeDebug
    # → app/build/outputs/apk/free/debug/app-free-debug.apk
    JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :layer:sync:testFreeDebugUnitTest

Debug builds are the ones to install. Like every layer app, each APK is
re-signed with the layer key plus its rotation lineage by the
`dev.mandel.layer-signing` plugin (the monorepo's `docs/signing.md`); the
layer's provider only admits apps signed with that key. The build fails if
`~/.config/layer-signing` is missing. The free flavour has no Google services;
play works the same.

## What changed, file by file

New, fork-only:

| Path | What |
|---|---|
| `layer/client/build.gradle` | Builds `android/client` (the shared layer client library) from its sources in place, with this project's AGP 9 and built-in Kotlin. Its own build file targets the main `android/` build (AGP 8, separate Kotlin plugin), so the fork can't include it directly; only this build file is fork-specific, the code isn't copied. |
| `layer/sync/` | The sync bridge (Kotlin, package `dev.mandel.antennapod.layer`): `LayerSync` (passes, triggers, applying changes), `Merge.kt` (three-way merge, sort keys; pure, unit-tested), `Store.kt` (record ids, per-collection base files), `LayerSyncQueue` (hook, below), `Screens` (on-screen sync). |
| `layer/fork.gradle` | Application id, app name, provider authority, minSdk 29 (the client library's), debug signing for release (re-signed by the plugin anyway), and the `:layer:sync` dependency. |
| `net/common/.../UserAgentChoiceInterceptor.java` | The user-agent setting. |
| `LAYER.md` | This file. |

Upstream files touched (each a line or a few):

| File | Change |
|---|---|
| `settings.gradle` | `include ':layer:client'`, `include ':layer:sync'`; `includeBuild('../../tools/layer-signing')` in `pluginManagement` |
| `app/build.gradle` | `apply from: "../layer/fork.gradle"` at the end; plugin `dev.mandel.layer-signing` |
| `app/.../ClientConfigurator.java` | `SynchronizationQueue.setInstance(LayerSync.start(context, new SynchronizationQueueImpl(context)))` (+ import) |
| `net/common/.../AntennapodHttpClient.java` | adds `UserAgentChoiceInterceptor` as a network interceptor |
| `storage/preferences/.../UserPreferences.java` | `PREF_USER_AGENT`, `getUserAgentMode()` |
| `ui/preferences/res/xml/preferences_downloads.xml`, `res/values/arrays.xml` | the list preference and its values |
| `ui/i18n/res/values/strings.xml` | five English strings (no translations) |
| `playback/base/.../MediaItemAdapter.java` | progress extras on browse items (next section) |

## Media browser progress

Every episode the media browser lists (queue, episodes, downloads, a feed's
episodes, continue listening, search) gets these `MediaMetadata` extras,
added in `MediaItemAdapter.fromPlayable` for browse items only:

| Key | Value |
|---|---|
| `androidx.media.MediaItem.Extras.COMPLETION_STATUS` | int: 0 not played, 1 partly played, 2 played (Android Auto) |
| `androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE` | double 0..1 (1 when played; absent when the duration is unknown) |
| `dev.mandel.antennapod.PLAYED` | boolean |
| `dev.mandel.antennapod.POSITION_MS` | long, saved position |
| `dev.mandel.antennapod.DURATION_MS` | long |

Media3 copies `MediaMetadata` extras into the legacy `MediaDescription`
extras, so a framework `android.media.browse.MediaBrowser` client reads them
from `item.getDescription().getExtras()`. Children come at most 100 per page
(upstream's limit); clients page with `MediaBrowser.EXTRA_PAGE` /
`EXTRA_PAGE_SIZE` subscription options.

## Layer sync

### Where it hooks in

AntennaPod's own sync (gpodder.net / Nextcloud) has two halves:
`ISyncService`, a protocol for "changes since timestamp" run by a WorkManager
job, and `SynchronizationQueue`, the hook its database and player call when
something sync-worthy happens.

`ISyncService` is a poor fit for the layer, so it isn't used:

- It's a delta protocol with server timestamps; the layer is merged state
  with per-field last-writer-wins, and offers no "changes since".
- It carries no queue, and episode state only as gpodder PLAY actions in whole
  seconds; "played" is inferred from position near the end, and marking an
  episode unplayed doesn't travel.
- Incoming changes would only apply when its job runs (network constraints,
  20 s to 2 min debounce), not when the layer announces them.
- It is one provider at a time, selected in the sync settings UI, so it would
  replace gpodder.net rather than sit beside it, and need UI changes.

`SynchronizationQueue` is a good fit as a trigger: it's called exactly on
playback pause/stop/end (after the position is saved), on played marks, and on
subscribe/unsubscribe. `LayerSyncQueue` wraps the upstream instance, passes
every call through unchanged (gpodder.net/Nextcloud keep working), and asks
`LayerSync` for a pass. Queue and item changes that don't go through it are
picked up from AntennaPod's EventBus events (`QueueEvent`, `FeedItemEvent`,
`FeedListUpdateEvent`, `FeedUpdateRunningEvent`).

### Collections and shapes

Record ids are the first 16 hex digits of SHA-256, so URLs and GUIDs of any
length fit (`Keys`).

| Collection | Id | Fields |
|---|---|---|
| `antennapod.feed` | hash(feed URL) | `url`, `title`, `archived` (bool). Delete = unsubscribed. |
| `antennapod.ep.<feed id>` | hash("g:"+GUID), else hash("u:"+media URL) | `pos` (ms), `played` (bool), `playedAt` (ms, the history date). Never deleted. |
| `antennapod.queue` | `<feed id>.<episode id>` | `sort` (sort key), `title`, `podcast`. Delete = removed from queue. |

- Episodes are one collection per podcast so each `list` stays small (Binder
  calls are limited to 1 MB) and a change to one podcast only re-reads that one.
- Episodes nobody has touched (not played, position 0) have no record.
- `played` and `pos` are separate fields, so "marked played on one phone" and
  "listened further on the other" both survive. The inbox ("new") flag stays
  per device; an episode started elsewhere leaves the inbox here.
- The queue is one record per entry ordered by `sort` (strings over 0-9a-z,
  there is always room between two). Moving an episode rewrites only its own
  key; a reorder keeps the longest run of already-ordered keys.
- Trash names subscriptions by title/URL and queue entries by episode title /
  podcast (`LayerClient.describe`). Restoring one re-subscribes / re-queues it.

### How a pass works

Each pass runs on one background thread: 3 s after a local change (10 s at
most under a stream of changes), 0.3 s after the layer announces a change, and
a full pass at start and after every feed refresh. For each record it merges
three versions: AntennaPod's database (local), the layer (remote), and the
**base**, what both agreed at the end of the last pass, kept per collection in
`files/layer/<collection>.json`.

- A field that differs between local and base was changed here: it is written
  to the layer (only if the layer's value differs).
- Otherwise the layer's value is applied to the database. After that, local
  equals base equals remote, so nothing is written back: changes don't echo.
- A collection with no base file yet (first sync on this device, e.g. a new
  subscription) takes the layer's value wherever the layer has one, so
  importing old data on a second phone can't overwrite newer progress.
- Safety: a subscription missing from the layer only unsubscribes if the layer
  has a tombstone for it, and a missing episode record never resets progress,
  so a reset or empty layer re-seeds from the phone instead of wiping it.
- The episode that is playing keeps its local position.

Writes go out with `LayerClient.batch` (one segment per 200 records). Changes
are applied with AntennaPod's own `DBWriter` calls, which post its usual
events, so lists, queue and player screens update themselves:
`setItemList` (progress), `addQueueItemAt` / `removeQueueItem` /
`moveQueueItem` (queue), `deleteFeed` / `setFeedState` /
`FeedDatabaseWriter.updateFeed` + refresh (subscriptions).

While any AntennaPod screen is on, `Screens` holds a `LayerSession`, so the
layer syncs every 15 s; touches keep it going. In the background, changes go
out through the layer app's push-after-write and come in with its hourly sweep;
`LayerSync` observes the layer's provider app-wide, so they apply whenever
AntennaPod's process is alive (e.g. while playing).

## First run

Every device starts the same way: install AntennaPod L and open it. It
subscribes to everything in the layer, fetches the feeds (one refresh), and
applies positions, played marks and the queue as episodes appear.

**Don't use Database import to bring in upstream AntennaPod's data.** An
upstream database carries device-local state that the layer deliberately
doesn't sync: download records pointing at files in the other app's private
folder (AntennaPod L can't read them, and uninstalling upstream deletes
them), player state, inbox flags, settings. On 2026-12-11 that produced
"media file could not be played" errors on the phone that imported; the
phone built from the layer alone had none. Seed the layer instead, once: the
layer's records are only subscriptions, per-episode state and the queue.
(The first seeding was done by that import before it was reverted; the
records it wrote to the layer were correct. For a future fresh start, write
those records from an export on woodear rather than importing into the app.)

What a device built from the layer won't show: episodes a podcast no longer
lists in its feed. Their state stays in the layer and applies if they
reappear. Feeds a device can't reach (e.g. one served over Tailscale on a
phone without it) leave their queue entries pending on that device.

OPML import also works for subscriptions only (no progress).

## Updating from upstream

From the monorepo root:

    git subtree pull --prefix forks/antennapod https://github.com/AntennaPod/AntennaPod.git <tag> --squash

Conflicts can only be in the upstream files listed above. Then check:

- `SynchronizationQueue` still has the same abstract methods (`LayerSyncQueue`
  must override all of them), and is still called on pause/end and played marks.
- `DBWriter` / `DBReader` / `FeedDatabaseWriter` signatures used by `LayerSync`.
- `common.gradle` / `libs.versions.toml` changes that `layer/*/build.gradle`
  should follow (compileSdk, Java version, AGP Kotlin support).

## Open issues

- Seeking while paused isn't saved by AntennaPod until playback resumes or
  stops, so it isn't synced until then either.
- If the episode is loaded (paused) in the player when another phone's
  position arrives, the database is updated but the player may still hold its
  old position until the episode is reloaded. To verify on device.
- A podcast whose feed URL changes (permanent redirect) looks like an
  unsubscribe plus a new subscription: the other phone re-subscribes under the
  new URL (losing its downloads of that podcast); progress carries over from
  the phone that saw the redirect.
- Streaming playback (ExoPlayer) still uses AntennaPod's user agent; the
  setting covers feed refreshes, episode downloads and images.
- No in-app sync status or link to the layer's Trash yet.

## Verified on device (2026-12-11)

- Import on one phone, the other subscribes from the layer and fetches feeds
  (one refresh request; AntennaPod's manual refresh job replaces itself).
- Position handoff both ways. A phone with the episode loaded and paused is
  moved to the newer position through the player's media session
  (`Media3PlaybackService` in 3.13; the old `PlaybackService` is disabled), so
  it resumes there instead of writing its old position back. When both sides
  changed a position, the later `playedAt` wins.
