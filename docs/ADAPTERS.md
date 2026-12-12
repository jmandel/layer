# Adding an app to the layer

How to make an Android app keep its state in the layer: a new app built for
it (like Codes) or a fork of an existing one (like AntennaPod L and Voice L).
Everything below comes from building those three. Each rule names the
incident it came from.

## 1. Decide what to sync

Sync the state a person would be annoyed to redo on their other phone: their
subscriptions, positions, queue, accounts, bookmarks, settings that express
taste. Leave the rest per device:

- anything the network can recreate (feed contents, artwork, downloads),
- device-specific choices (storage paths, the "new" inbox in AntennaPod),
- caches and derived data.

If woodear can fetch something once for every device (logos, feeds), make it
a helper on woodear (see DESIGN.md, "Helpers on woodear") instead of having
each phone fetch it.

## 2. Shape the data for merging

The layer merges **per field, last writer wins** (hybrid logical clock). Two
phones editing different fields of one record both win. Two phones editing
the same field: the later edit wins. Choose shapes where that's the right
answer:

| Need | Shape | Example |
|---|---|---|
| User-edited attributes | one record, one field per attribute | `totp.account` {issuer, label, sealed}, `antennapod.ep.*` {pos, played, playedAt} |
| Values that must change together | write them together in the same change | `voice.position` {file, ms, playedAt}: never a file from one write and an offset from another |
| Counters, histograms, "how often" | one record per device, combined on read | `totp.usage/<account>~<device>` |
| Sets | one record per member; delete the record to remove it | `antennapod.feed`, `voice.bookmark` |
| Ordered lists | one record per member with a string sort key; a move rewrites only the moved key | `antennapod.queue` {sort} |
| Big collections | split by a natural owner so one `list` stays well under Binder's 1 MB limit | `antennapod.ep.<feed>` |
| Long or awkward natural ids | a short hash of the natural key | feed URL, episode GUID |
| The same thing on two phones with different local ids | an id derived from content, not from local paths or row ids | Voice: SHA-256 of the book's file names and sizes |

Name collections `<app>.<thing>`. Collections starting with `_` are the
layer's (`_meta.coll`); `test.*` is for tests and hidden from Trash.

## 3. Wire up the client

All access goes through `android/client` (`LayerClient`, `LayerSession`).
Never talk to the provider directly, never schedule syncs, never copy the
client's code.

- **Build.** Inside the `android/` build: `implementation(project(":client"))`.
  A fork has its own Gradle build, usually with a newer AGP and Kotlin, so it
  adds a small module that compiles the client's sources in place (see
  `forks/antennapod/layer/client/build.gradle` and Voice's `layer` module).
- **Identity.** Give a fork its own `applicationId` and name (`dev.mandel.*`,
  "… L") so it installs beside the upstream app, which stays as the fallback.
- **Signing.** Sign with the layer key, like every app here: add
  `includeBuild(".../tools/layer-signing")` to the build's settings
  `pluginManagement` and `id("dev.mandel.layer-signing")` to the app module's
  `plugins`, and keep minSdk ≥ 28. The plugin re-signs every APK with the key
  in `~/.config/layer-signing` plus its rotation lineage, and fails the build
  if the key is missing ([signing.md](signing.md)). The provider is guarded by
  a signature permission. The client's manifest requests it and declares
  package visibility.
- **On screen.** Attach a `LayerSession` to every activity, and call
  `session.active()` from `dispatchTouchEvent`. A fork can attach to every
  activity from `ActivityLifecycleCallbacks` without editing upstream
  activities. While the app is on screen, the layer syncs every 15 s.
  Touches keep that going; 2 minutes without a touch stops it.
- **Describe** collections people delete things from, once at startup:
  `LayerClient.describe(coll, app, titleFields, subtitleFields)`. The layer
  app's Trash then shows readable names.

### Access control

Each app reads and writes only its own collections unless the owner allows
more. The rules live in `core/access` and apply the same way on the phones
(the layer app's provider, principal = the calling package) and on woodear
(the CLI, principal = `$LAYER_PRINCIPAL`, e.g. `helper:fetch-logos`; unset =
the owner).

- **Declare your namespaces** in the app's manifest, as prefixes of
  `coll/id`: `totp.account/` is one collection, `antennapod.` every
  collection starting with that. Add `_meta.coll/<prefix>` so `describe`
  works:

  ```xml
  <meta-data android:name="dev.mandel.layer.namespaces"
             android:value="voice.,_meta.coll/voice." />
  ```

  A fork puts it in its own layer module's manifest. A declaration that
  overlaps another app's namespace, or a reserved one (`pass.`, `totp.`,
  `antennapod.`, `voice.` are kept for their apps), is refused. `test.` is
  open to everyone.
- **Anything else needs a grant.** `LayerClient.requestAccess(prefix, write,
  fields, reason)` records a request; the layer app notifies the owner and
  shows "Allow <app> to read <prefix> (<fields>)?" in *Apps with access*.
  Grants are per device and never synced. A grant with fields returns only
  those fields (the logo helper reads `totp.account` issuer and label, never
  the secret).
- Outside what an app may see, `get`/`set` fail with "access denied" and
  `list`/`ids`/`deleted` refuse the collection or leave those records out.
  Change notifications aren't filtered (they carry only the collection name).
- Open Trash with `LayerClient.openTrash(activity, colls)`: it shares the
  app's identity, so Trash shows what that app may read.
- Helpers on woodear get their namespaces and grants from
  `$LAYER_HOME/access.json` (defaults in `core/access`); `layer access` shows
  and edits it.

### Apps with secrets: use a vault

Layer encryption keeps records away from anything that isn't a member
device. On a member device, though, anything holding the layer device key
can read every record: the layer app, a helper, a bug in another layer app.
Access control limits which *app* sees which record, but it's a policy
check, not a key. If an app keeps real secrets (passwords, TOTP seeds, API
tokens, recovery codes), seal them with a **vault**, as Pass and Codes do:

- **One vault per app** (`core/vault` with a `Spec{Name, Prefix}`; on
  Android the `android/vault` module plus `vaultcore.aar`). A random vault key
  seals the secret fields (AES-256-GCM, bound to the record id). The key is
  wrapped to each member device's own identity (age hybrid ML-KEM-768 +
  X25519). On a phone that identity sits behind a Keystore key usable only
  through a biometric or PIN prompt with a `CryptoObject`. Membership is per
  vault: being in Pass's vault grants nothing in Codes'.
- **Split each record into what must stay readable without the key and the
  secret.** Keep names readable (path, issuer, label, logo) only where
  non-UI parts need them: helpers, Trash names, desktop listing, the
  waiting-for-access screen. Seal everything else that's sensitive.
- **Reuse the flow, don't rebuild it.** `VaultController` gives setup,
  request → key code → Allow / Later / Deny, review, revoke with rotation,
  and the access card, allow dialog and devices screen. `vaultCmd` gives
  the desktop's `layer <app> request/pending/approve/members/revoke`. The app
  provides its texts, its records, and a `reseal` for rotation (include
  records in Trash if they must stay restorable).
- **Make the app's existing prompt the unlock.** One `BiometricPrompt` with a
  `CryptoObject` opens both the screen and the key, held in the app's
  process for its window (`KeySession`). Every write path seals on write.
- **Migrating existing plaintext**: seal, verify in memory, write, read back
  and verify, and only then clear the plaintext, in a second batch. Seal
  trashed records too, re-deleting them in the same batch. Finally write a
  checkpoint (`LayerClient.compact`) so old segments leave the store. See
  [codes-vault.md](codes-vault.md) for the worked example, including where
  plaintext copies remain until compaction.

## 4. Writing

- Write when a change **settles**: on a finished edit, pause, stop, seek
  settle, chapter or episode end. Don't write every second. Each write is a
  signed, encrypted segment. The layer pushes about 3 s after a write and
  batches a burst.
- Use `LayerClient.batch` for bulk writes (imports, first sync). It makes one
  segment instead of one per record.
- Write a field only when it **differs** from what the layer holds.
- Write fields that belong together (§2) in one `set`.

## 5. Reading and applying changes

Register for changes (`LayerSession`'s callback, or a `ContentObserver` on
`LayerClient.uri(coll)` / the provider root for dynamic names) and re-read.
The observer also fires for the app's own writes, so applying must be
idempotent.

**An app that is its own store** (Codes): just reload and render. The layer
is the database.

**An app with its own database** (forks): keep a per-collection **base**, the
values app and layer last agreed on. Each pass merges three ways per field:

1. changed locally since base → write it to the layer;
2. otherwise, if the layer differs → apply the layer's value to the app;
3. save the new base.

Rules that kept the forks safe:

- **Missing is not deleted.** Treat a record the layer lacks as "the layer
  doesn't know yet", never as "deleted elsewhere". Only a tombstone
  (`LayerClient.deleted`) unsubscribes, removes or erases. Then a reset or
  empty layer re-seeds from the phone instead of wiping it.
- **First sync on a new device: the layer wins** where it has a value, so
  importing old data on a second phone can't overwrite newer progress.
- **Tolerance for continuous values.** Apply a position only if it's newer.
  Treat positions within ~1.5 s as equal, so a value the player rounds
  doesn't echo back as a new change (Voice).
- **Don't fight the user.** If the item is playing here, keep the local
  position; the other phone's value applies after pause, and the local one
  wins anyway within seconds (Voice, AntennaPod).
- **A loaded, paused player has its own copy of the position.** Updating the
  database isn't enough: the player resumes from memory and writes its old
  position back on the next pause, undoing the other phone's progress. Move
  the player itself through its media session (`MediaBrowserCompat` →
  `MediaControllerCompat.transportControls.seekTo`, the same command a headset
  sends), and only if that episode is loaded and not playing. Find the
  player service that's actually enabled: AntennaPod 3.13 ships two and
  disables the old one (AntennaPod L).
- **Use the app's own write paths** to apply changes (AntennaPod's `DBWriter`,
  Voice's repositories), so its screens, caches and events update as if the
  user did it.
- **Trigger what a user action would have triggered**, and know how the app
  queues that work. *Incident:* AntennaPod L subscribed the Fold to 79
  podcasts from the layer and requested a feed refresh for each. AntennaPod
  keeps a single manual-refresh job whose requests *replace* each other, so
  77 refreshes were dropped: no artwork, no episodes, no queue. Fix: one
  request for one feed, a full refresh for several.

## 6. Deleting

- Delete at once and offer **Undo** in the app (a snackbar). A confirmation
  dialog is for the irreversible step only.
- Everything deleted can be restored from the layer app's Trash for 30 days,
  and erased for good there (Delete forever / Empty). A "recently deleted"
  entry in the app opens it: `LayerClient.trashIntent(colls)`.

## 7. Seeding

People already have state in the upstream app. Give them a one-time path
**into the layer** that carries only the synced records. Don't import the
upstream app's own backup into the fork: it brings device-local state along.
*Incident:* AntennaPod L imported upstream's database and got download
records for files in upstream's private folder, so episodes "couldn't be
played"; the phone built from the layer alone was clean. Every device should
come up the same way, from the layer.

- AntennaPod: records written from an upstream export (subscriptions,
  per-episode state, queue), not a database import into the app.
- Voice: upstream's per-folder `.voice/sync-*.json` files carry places and
  bookmarks; adding the same folders imports them.
- Codes: Aegis export (plain or encrypted), Google Authenticator migration
  QR, `otpauth://` links.

Seed the layer **once**. Every device, including the first, then just opens
the app and receives it (with the "layer wins on first sync" rule above).
Expect a fresh device not to show items its source no longer lists (old
podcast episodes): their state waits in the layer.

## 8. Platform pitfalls we hit

- **Android 17 blocks network for background processes.** A content-provider
  call doesn't lend the caller's network access to the layer app, so the Fold
  couldn't sync while Codes was open ("no peer reachable"). `LayerSession`
  binds `WatchService` with `BIND_INCLUDE_CAPABILITIES` while the app is
  visible. Use `LayerSession`; don't re-implement it.
- **JobScheduler throttles quick repeated jobs.** A "push in 5 s" WorkManager
  job once took 45 s. The layer app now pushes from its own process 3 s after
  a write, with WorkManager as the fallback. Apps get this for free.
- **Kotlin-multiplatform AndroidX libraries can resolve to their desktop
  variants** when a fork adds built-in-Kotlin modules to an AGP 9 build.
  AntennaPod L crashed at startup (no `ReportFragment`). Fix: substitute the
  `-android` variants (`forks/antennapod/layer/fork.gradle`). Check
  `:app:dependencies` for `-desktop` artifacts after wiring a fork.
- **Gradle build scans.** Some upstream builds publish a scan to gradle.com
  by default, which includes local paths. Turn it off in the fork and build
  with `--no-scan`.
- **Manifest merging.** A `<provider>` query in the client's manifest
  clashed with library providers in AntennaPod; the `<package>` query covers
  it.
- **Unit tests don't catch runtime classpath or packaging problems.** Install
  and launch every build on a phone before calling it done.

## 9. Testing

- **Merge logic**: unit tests on the JVM for the three-way merge, sort keys,
  ids and tolerance rules (both forks have them).
- **End to end**: `tools/e2e-sync <phone A> <phone B>` times a change from
  A → woodear → B through the real layer apps (debug builds). Rerun it after
  any change to the layer app or core.
- **On device, every time**: launch the app; check the first sync on the
  second phone (artwork, lists, counts against the first phone); make one
  edit on each phone and watch it arrive on the other with the app open and
  closed; delete, Undo, restore from Trash; check at 115% and 200% text.
- **Screenshots** of an app with `FLAG_SECURE`: debug builds can allow them
  (Codes: `adb shell run-as <package> touch files/allow-screenshots`, remove
  afterwards).

## Checklist

- [ ] What syncs, what stays per device, what's a woodear helper
- [ ] Collections and shapes (§2); ids stable across devices
- [ ] Client wired, own app id, layer signing plugin, `LayerSession` on every activity
- [ ] Namespaces declared in the manifest (with `_meta.coll/<prefix>`)
- [ ] Secrets (passwords, TOTP seeds, tokens) sealed with a vault, not just layer encryption (§3)
- [ ] `describe` for deletable collections; Undo in the app
- [ ] Writes on settle, batched, only when different
- [ ] Three-way merge with base; missing ≠ deleted; layer wins on first sync
- [ ] Applying uses the app's own write paths and triggers its follow-up work
- [ ] Seeding path documented in the fork's `LAYER.md`
- [ ] Unit tests for the merge; `tools/e2e-sync` passes; on-device checks done
