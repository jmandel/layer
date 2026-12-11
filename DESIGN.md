# personal-layer

An experiment in personal software: one layer that owns keys, encryption and
sync for app state, plus thin forks of existing open-source apps that keep their
state through it. Not aimed at upstream; aimed at a clean architecture, a
post-quantum security story, and good UX across a few devices.

## Goals

- **Post-quantum for anything that leaves a device.** Ciphertext stored anywhere
  is assumed copied forever ("harvest now, decrypt later").
- **No servers to run.** Storage is a dumb folder (SFTP to a home machine over
  Tailscale; later maybe a bucket). It never sees plaintext, names, or keys and
  cannot forge changes.
- **Generalizes across apps.** One data model and one sync engine; each app adds
  only an adapter. First apps: AntennaPod (podcasts), Voice (audiobooks), then
  TOTP — different enough to prove the model.
- **Small forks.** An app fork only reads and writes through the layer, so its
  patch stays easy to rebase.

## Shape

```
 forked app ──(Android IPC)──▶ layer app ──▶ core (Go, gomobile) ──▶ store
                                       woodear: core as CLI/daemon ──▶ store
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

- `antennapod.position / <episode guid> / {ms, played, updated}`
- `voice.position / <book id> / {chapter, ms}`
- `totp.account / <random id> / {issuer, label, secret, digits, period}`

## Storage layout and sync

```
roster.json                       signed list of member devices (public keys only)
logs/<device-id>/<seq>.seg        one device's changes, append-only
```

- Each device appends only to its own folder, so no two devices ever write the
  same file and the store needs no locking or merging.
- A segment is: header (device, seq) + changes, signed (Ed25519 + ML-DSA-65),
  then age-encrypted to every device in the roster at write time.
- Sync = list each device's folder, fetch unseen segments, verify, merge.
- Folder and file names are opaque IDs and counters; the store learns only the
  number of devices, segment sizes and timing.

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
