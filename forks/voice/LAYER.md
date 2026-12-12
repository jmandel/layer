# Voice L: Voice with the layer

This is [Voice](https://github.com/PaulWoitaschek/Voice) (GPL-3.0, see LICENSE.md),
imported with `git subtree --squash` from release tag `26.12.5-5449966`. It keeps
each book's place, playback speed and bookmarks in the layer, so the other phone
continues where this one stopped.

It installs beside the upstream Voice as **Voice L** (`dev.mandel.voice`), signed
with the layer key like the other layer apps (the `dev.mandel.layer-signing`
plugin re-signs every APK; see the monorepo's `docs/signing.md`).

## Changes to upstream files

Keep these few, so `git subtree pull` merges cleanly. Each is marked `layer fork`.

| File | Change |
|---|---|
| `settings.gradle.kts` | at the end: `include(":layer")`; build scans never published (they carry local paths); `includeBuild("../../tools/layer-signing")` in `pluginManagement` |
| `app/build.gradle.kts` | `applicationId = "dev.mandel.voice"`; `implementation(projects.layer)`; plugin `dev.mandel.layer-signing` |
| `app/src/main/res/xml/shortcuts.xml` | launcher shortcut targets `dev.mandel.voice` |

## New files

| File | What |
|---|---|
| `app/src/main/res/values/layer.xml` | `app_name` = "Voice L" (app resources win over `:core:ui`'s, also in debug) |
| `layer/build.gradle.kts` | the `:layer` module; compiles `android/client` sources from the monorepo |
| `layer/src/main/kotlin/voice/layer/Plan.kt` | the merge, as pure functions |
| `layer/src/main/kotlin/voice/layer/Records.kt` | layer record fields |
| `layer/src/main/kotlin/voice/layer/LayerSync.kt` | reads Voice's books and bookmarks, runs the merge, writes both sides |
| `layer/src/main/kotlin/voice/layer/LayerSyncInitializer.kt` | `AppInitializer` (Metro `@ContributesIntoSet`): starts the sync, `LayerSession` per activity, observers |
| `layer/src/test/kotlin/voice/layer/PlanTest.kt` | merge tests |
| `LAYER.md` | this file |

### The layer client library

`:layer` doesn't include `android/client` as a Gradle project. That module builds
with the layer's AGP 8.5 / Kotlin 1.9, Voice with AGP 9.5 / Kotlin 2.5 and isolated
projects, and one build file can't serve both. Instead `layer/build.gradle.kts` adds
`../../android/client/src/main/java` as a source folder and uses the client's
`AndroidManifest.xml` (the `dev.mandel.layer.ACCESS` permission and visibility of
the layer app). The client stays one copy; `android/client` is unchanged.

## Book identity

Voice knows a book by the URI of its folder or file, which differs between phones
(other storage roots, other SAF tree URIs). The layer key of a book is upstream
Voice's own `List<Chapter>.syncKey()` (`core/data/api/.../FileFingerprint.kt`):
SHA-256 over the book's audio files in order, each as `file name / file size`.
Upstream's folder sync (below) uses the same key.

- Independent of where the book is: storage root, folder names, tree URI, and of
  how the folder was added.
- Two phones get the same key as long as the files are byte-identical in name and
  size, and Voice orders them the same (it sorts by name).
- Renaming a file, re-tagging it (size changes) or adding a file gives a new key:
  the book starts fresh and its old record stays in the layer. Rare for a library
  that is copied between phones.
- Not used: durations (each phone parses them, and parsers change between Voice
  versions; sizes are exact), folder paths (differ), content hashes (reading every
  file of a library is slow).
- No key, so not synced: books whose storage provider reports no file size or no
  file name (cloud providers), and Audiobookshelf books (they sync with the server).
- Two copies of the same book on one phone share the key; the copy played last is
  the one that is read, and both are updated.

A chapter is the index of its file in that list. The key fixes the list, so the
index means the same file on every phone. (Chapter marks inside a file need nothing
extra: the offset is in the file.)

## Records

| Collection / id | Fields | Shape |
|---|---|---|
| `voice.position/<book key>` | `file`, `ms`, `playedAt`, `book` (name, for reading) | last writer wins; the four are always written together, so a place never mixes two writes |
| same record | `speed` | written on its own when the speed changes |
| `voice.bookmark/<bookmark uuid>` | `book` (key), `file`, `ms`, `title`, `kind`, `addedAt`, `bookName` | one record per bookmark; delete = layer delete |

Bookmark ids are Voice's own UUIDs, so a bookmark has the same id on both phones.
`voice.bookmark` is described for the layer app's Trash (title, else book name), so
deleted bookmarks can be restored there.

## When it writes

A pass runs 3 s after Voice saved anything about a book or a bookmark, or after the
play state changed. Voice itself saves the place on play/pause, on a seek, on a
chapter change, and every 30 s while playing. A pass writes a place:

- at once when the book is not playing (pause, a seek while paused, a takeover);
- while playing, only when the chapter changed, the place jumped more than 10 s from
  where it should be by now (a seek), or a minute has passed since the last write.

So a book that plays writes about once a minute, and every pause writes once.

## Changes from the other phone

The layer app notifies `content://dev.mandel.layer.provider/voice.*` when changes
arrive. Voice L observes that for the whole process (so a Voice playing in the
background also hears it), and on screen it also holds a `LayerSession` (sync every
15 s; touches renew it). A pass then compares three values per book: Voice's,
the layer's, and the **base** (what the two last agreed on, in
`no_backup/layer-sync.json`).

- The layer's place changed since the base and was played later than Voice's: take
  it over, as upstream's folder sync does: update the book in the database, and if
  it is the loaded book, seek the player (`ListeningEvent.Source.OtherDevice`).
- **The book plays here**: nothing is taken over. Within 30 s Voice saves a newer
  place, which then goes to the layer. A pause first and a play later on the other
  phone is the normal hand-over, and that takes over.
- Speed: a speed changed here goes out, one changed there comes in (not while
  playing).
- After a takeover the player's seek lands a few ms off; places within 1.5 s count as
  the same, so a takeover is never written back. Records this phone wrote also
  match the base. That breaks the feedback loop.
- Bookmarks: added on one side → added on the other; deleted on one side (gone
  there but in the base) → deleted on the other; changed on one side → the change
  goes over. Bookmarks of books not on this phone (an SD card that is out) are left
  alone.

The base is not backed up: a restored or cleared phone starts again by comparing
`playedAt` (newer wins) and adding bookmarks both ways.

## Seeding from the upstream Voice

Upstream Voice has no export, but it has **folder sync**: it writes each book's
place, speed and bookmarks to `.voice/sync-<device>.json` inside every audiobook
folder it may write to (its folder picker asks for write access). Voice L keeps
that feature. So:

1. Update the upstream Voice on each phone and open it once, with its library
   folders added. It writes its `.voice` files.
2. Install Voice L, add the same folders (same mode, e.g. "every folder is a book").
3. After the scan, Voice L's folder sync takes over the places and bookmarks from the
   upstream Voice's file (it reads it as another device), and the layer sync sends
   them to the layer. The phone whose places are newer wins per book.

If the upstream Voice only had read access to a folder, it has no file there; then
the first play in Voice L sets the place.

Folder sync stays on in Voice L. It also syncs the book names and hidden books that
the layer doesn't carry, and both use "played last wins", so they agree. If a sync
tool like Syncthing copies the `.voice` folders between phones as well, that is a
second, slower path to the same result.

## Updating from upstream

```sh
git subtree pull --prefix forks/voice https://github.com/PaulWoitaschek/Voice.git <new tag> --squash
```

Conflicts can only come from the three files in the table above. Then check that
`syncKey()`, `BookRepository`, `BookmarkRepo`, `PlayerController.setPosition`,
`PlayStateManager` and `AppInitializer` still exist with the same meaning, build,
and run the tests:

```sh
cd forks/voice
./gradlew :layer:testDebugUnitTest :app:assembleFossDebug
# APK: app/build/outputs/apk/foss/debug/app-foss-debug.apk
```

Voice's build needs JDK 25 (Gradle's toolchain resolver downloads it) and the
platform in `gradle/libs.versions.toml` (`sdk-compile`).

## Not done

- Playing straight from the notification or a headset after listening on the other
  phone doesn't pull first: the place comes over when the layer app next syncs
  (Voice on screen, a push from woodear, or the hourly sweep), and then only once
  the book is paused.
- Book names, hidden books and series are not in the layer (folder sync has them).
- A file renamed or re-tagged on one phone splits the book (new key).
