# personal-layer

An experiment in personal software: one layer that owns keys, encryption and
sync for app state, plus thin forks of existing open-source apps that keep their
state through it. Not aimed at upstream; aimed at a clean architecture, a
post-quantum security story, and good UX across a few devices.

## Goals

- **Post-quantum for anything that leaves a device.** Ciphertext stored anywhere
  is assumed copied forever ("harvest now, decrypt later").
- **No servers to run.** Every device is a peer with its own copy; woodear is
  the peer that's usually on (Tailscale only). No peer sees plaintext, names or
  keys, and none can forge changes.
- **Generalizes across apps.** One data model and one sync engine; each app adds
  only an adapter. First apps: AntennaPod (podcasts), Voice (audiobooks), then
  TOTP — different enough to prove the model.
- **Small forks.** An app fork only reads and writes through the layer, so its
  patch stays easy to rebase.

## Shape

```
 forked app ──(Android IPC)──▶ layer app ── core (Go, gomobile) ── local copy
                                                     │ sync: HTTP over Tailscale / Bluetooth
                                  woodear: core as CLI + `layer serve` ── local copy
```

- **core** (Go): keys, envelope, signed per-device logs, merge. Same code on
  Android (gomobile AAR) and the desktop (native binary).
- **layer app** (Android): owns the device key, unlock UX, the IPC surface for
  forks, sync scheduling, and the devices list.
- **forks**: AntennaPod, Voice, a TOTP app; installed side by side with the
  F-Droid builds under their own application IDs.

## Crypto

| Purpose | Scheme | Notes |
|---|---|---|
| Encryption to devices | age `mlkem768x25519` (ML-KEM-768 + X25519 hybrid) | every recipient is post-quantum; no classical recipients |
| Authorship of changes | Ed25519 **and** ML-DSA-65, both must verify | the store can't inject or alter changes |
| Device key at rest, phone | wrapped by an Android Keystore / StrongBox AES key | symmetric, hardware-bound, PQ-safe |
| Device key at rest, desktop | wrapped by a YubiKey FIDO2 `hmac-secret` | symmetric, needs touch + PIN, PQ-safe |

Trade-off accepted: no current YubiKey does ML-KEM, so the post-quantum private
key is in memory while unlocked (vs. today's OpenPGP card keys, which never
leave the card). Revisit when PQ-capable YubiKeys ship.

## Data model

Everything is **collections of records with fields**:
`collection / record id / field → value`. Each field is last-writer-wins,
ordered by a hybrid logical clock, with the device ID breaking ties. Deleting a
record writes a tombstone. Examples:

- `antennapod.ep.<feed> / <episode> / {pos, played, playedAt}`
- `voice.position / <book id> / {chapter, ms}`
- `totp.account / <random id> / {issuer, label, secret, digits, period}`

## Storage layout and sync

Every device keeps a **local copy** of the files below; there is no central
store. woodear is just a peer that's usually on.

```
roster/<version>.json             signed list of member devices (public keys only)
logs/<device-id>/<seq>.seg        one device's changes, append-only
```

- Each device appends only to its own folder, so no two devices ever write the
  same file. Files are immutable once written.
- A segment is: header (device, seq) + changes, signed (Ed25519 + ML-DSA-65),
  then age-encrypted to every device in the roster at write time.
- **Sync with any peer = copy the files each side is missing**, then apply
  every not-yet-applied segment. Peers relay each other's segments without
  being trusted: readers verify the author's signature themselves.
- Arrival order doesn't matter. Each change carries the stamp from when it
  was made (hybrid logical clock + device ID), and each field keeps the highest
  stamp, so a late or out-of-order segment merges the same way. Devices track
  exactly which segments they've applied, so gaps are fine.
- Folder and file names are opaque IDs and counters; a peer that isn't a member
  learns only the number of devices, segment sizes and timing.
- **Roster changes (add/remove device) only while woodear is reachable.** Two
  devices changing the roster while apart would fork it; replication detects
  that (same path, different bytes) and reports it instead of merging.

### When sync happens (no background listening on phones)

| Peer | When | How |
|---|---|---|
| woodear | after a change (~5 s debounce), when an app opens, background sweep (~60 min, battery not low) | HTTP over Tailscale; one quick attempt, give up if unreachable |
| other phone | nightly at a fixed time while charging; or the "sync with other phone" button | Bluetooth RFCOMM between phones paired once in Android settings; lower device ID listens, the other connects |

Phones never hold a listener open in the background. The nightly window is a
few minutes while plugged in, started by an exact alarm (needed for Android to
allow background Bluetooth). Later options: a bucket as a travel mailbox; Wi-Fi
Aware when both apps are on screen.

## Adding an app

An app (new, or a fork) talks to the layer only through `android/client`.

- **Build**: depend on `android/client`. In the `android/` build that's
  `project(":client")`. A fork with its own Gradle build adds a small module
  that compiles the client's sources in place with the fork's AGP/Kotlin
  (see `forks/antennapod/layer/client/build.gradle`); don't copy the code.
  Sign with the same key as the layer app (debug keystore today): the
  provider is guarded by a signature permission, which the client's manifest
  requests.
- **On screen**: attach a `LayerSession` to each activity (a fork can do it
  for every activity from `ActivityLifecycleCallbacks` without touching
  upstream activities) and renew it on touches. Never schedule syncs.
- **Changes in**: observe `LayerClient.uri(coll)` (or the provider root with
  descendants, for dynamic collection names) and reload or apply. The
  observer also fires for the app's own writes, so applying must be idempotent.
- **Changes out**: write when the user's change settles (pause, stop, a
  finished edit), not on every tick. Use `LayerClient.batch` for bulk writes
  (one segment per batch instead of one per record).
- **Echo**: write a field only when it differs from what the layer holds. A
  fork whose app keeps its own database keeps a per-collection *base* (what
  app and layer agreed last time) and merges three ways: changed locally since
  base → write; else take the layer's value (see the AntennaPod fork).
- **Destructive merges need evidence**: treat a missing record as "the layer
  doesn't know", not "deleted", unless there's a tombstone
  (`LayerClient.deleted`), so a reset layer re-seeds from the app instead of
  wiping it.
- **Trash**: call `LayerClient.describe` for collections users delete records
  from, so the layer's Trash can name them.

Data shapes that merge well under last-writer-wins per field:

| Need | Shape | Example |
|---|---|---|
| User-edited attributes | one record, one field per attribute | `totp.account`, `antennapod.ep.*` {pos, played, playedAt} |
| Counters, histograms | one record per device, summed on read | `totp.usage/<id>~<device>` |
| Sets | one record per member; delete = remove | `antennapod.feed`, `antennapod.queue` |
| Ordered lists | one record per member with a string sort key; a move rewrites one key | `antennapod.queue` {sort} |
| Big collections | split by a natural owner so each `list` stays well under Binder's 1 MB | `antennapod.ep.<feed>` |
| Long or odd ids | a short hash of the natural key | AntennaPod feed URL, GUID |

## Helpers on woodear

Small jobs that fill records from the network for the phones (logos today;
podcast feeds and artwork later) run on woodear as ordinary layer clients.

- A helper is an executable in `tools/helpers/` that uses the `layer` CLI
  (honouring `LAYER_HOME`). It must be idempotent, cheap when nothing changed,
  print one line per thing it changed (nothing when idle), exit non-zero on
  failure, and keep any local state under `$LAYER_HOME/helpers/`.
- `deploy/layer-helpers` runs every helper, with output prefixed by its name
  into the journal (`journalctl --user -u layer-helpers`).
- It runs ~20 s after a peer uploads data (`layer serve` rewrites
  `$LAYER_HOME/received` on each accepted upload; `layer-helpers.path` watches
  it), and hourly (`layer-helpers.timer`). If more data arrives during a run,
  it runs again. Phones get the results on their next pull.
- Adding a helper is dropping an executable in `tools/helpers/`; no new unit.

## Devices

- Roster versions are signed by a device already in the previous version; the
  first device is pinned when a new device joins (QR code with its fingerprint).
- Adding a device: an existing device adds it to the roster and writes a
  snapshot encrypted to the new set, so the new device can read current state.
- Removing a device: drop it from the roster; new segments stop being
  encrypted to it. Like pass, old segments it could already read stay readable,
  so rotate real secrets (e.g. TOTP seeds) if a device is lost.

## UX ideas to try

- Tap the YubiKey (NFC) on the phone to unlock the layer for a chosen window.
- Pick up where you left off on the other device (podcast and audiobook
  positions, video queue).
- One place that shows which app read or wrote what, and when.
- Add a device by scanning a QR code; remove one with a re-key.
