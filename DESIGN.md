# personal-layer: design

One layer owns keys, encryption and sync for app state on a few personal
devices. Apps keep their state through it: some are built for it (Codes,
Pass), others are small forks of open-source apps (AntennaPod L, Voice L).
This document describes the design as built; [STATE.md](STATE.md) tracks
what's verified, and the linked docs go deeper.

## Goals

- **Post-quantum for anything that leaves a device.** Ciphertext stored or
  sent anywhere is assumed copied forever ("harvest now, decrypt later").
- **No servers to run or trust.** Every device is a peer with its own copy.
  woodear (the desktop) is the peer that's usually on. Peers relay data they
  can't forge.
- **One model for every app.** One data model and one sync engine; each app
  adds only an adapter ([docs/ADAPTERS.md](docs/ADAPTERS.md)).
- **Secrets need a person.** Reading a password or 2FA secret needs a
  fingerprint or PIN on a phone, or a YubiKey on the desktop, not just a
  device key.
- **Small forks.** A fork only reads and writes through the layer, so its
  patch stays easy to rebase.
- **Instant, honest UI.** Our own apps answer every tap within a frame, show what
  they already know before refetching, and never flash blank or black; the
  rules and review checklist are in [docs/UX_MANIFESTO.md](docs/UX_MANIFESTO.md),
  and the shared visual grammar, custom vector iconography, and adaptive launcher
  family live in [docs/VISUAL_LANGUAGE.md](docs/VISUAL_LANGUAGE.md).

## Shape

```
 app ──(ContentProvider call)──▶ layer app ── core (Go, gomobile) ── local copy
                                                │ sync: HTTP (LAN / Tailscale), Bluetooth between phones
 woodear: `layer serve` (keyless relay, holds the copy) ◀── `layer` CLI + helpers (key per command)
```

| Part | Path | Role |
|---|---|---|
| core | `core/` | Go: device keys, roster, segments, merge, checkpoints, peer sync, access policy, vaults, `layer` CLI. Same code on Android (gomobile AAR) and the desktop |
| layer app | `android/app` | Owns the phone's device key, the provider apps call, sync scheduling, "Waiting for you", Trash, "Apps with access", devices |
| client library | `android/client` | `LayerClient` (calls) and `LayerSession` (on-screen sync, change notifications); every app links it |
| vault library | `android/vault` | Shared by Pass and Codes: per-device vault identity, prompts, approval flow, access card |
| apps | `android/totp` (Codes), `android/pass` (Pass, test vault), `forks/antennapod` (AntennaPod L), `forks/voice` (Voice L) | |
| other apps | `apps/dingdong`, `apps/nightstand` | Our apps that don't use the layer yet (DingDong, Nightstand) |
| desktop | `deploy/`, `tools/` | system unit for the keyless `layer serve`, user units for helpers, install and rollback scripts; helpers; the end-to-end sync test |

## Data model

Everything is **collections of records with fields**:
`collection / record id / field → value`.

- Each field is **last-writer-wins**, ordered by a hybrid logical clock with
  the device id breaking ties. Two devices editing different fields of one
  record both win.
- Deleting a record writes a **tombstone**. It hides the fields written
  before it, but keeps their last values so the record can be restored from
  Trash. **Purge** ("Delete forever") writes a delete over every field.
- Collections are named `<app>.<thing>`; `_meta.*` belongs to the layer
  (e.g. `_meta.coll` describes collections for Trash), and `test.*` is open
  to every app.
- Examples:
  - `antennapod.ep.<feed hash> / <episode hash> / {pos, played, playedAt}`
  - `voice.position / <book id> / {file, ms, playedAt}`
  - `totp.account / <random id> / {issuer, label, sealed, digits, period, algo}`

Shapes that merge well (one record per set member, per-device counters,
string sort keys for ordered lists) are in [docs/ADAPTERS.md](docs/ADAPTERS.md).

## Crypto

Two layers. The outer one protects everything from anyone who isn't a member
device. The inner one protects secrets from member devices that haven't been
unlocked by a person.

### Outer: segments and checkpoints

1. Each segment (one batch of a device's changes) gets a new random 128-bit
   key. The contents are encrypted once with it (age: ChaCha20-Poly1305).
2. That key is encrypted separately to each member device's public key
   (age hybrid: **ML-KEM-768 + X25519**), and the copies go in the header.
3. A device decrypts its copy with its private key, then the contents.
4. Every segment is signed by its author with **Ed25519 and ML-DSA-65**;
   both must verify, so a relay can't inject or alter changes.

### Inner: vaults (Codes, Pass)

1. Each vault has one random 256-bit **vault key**. Each secret (a 2FA
   secret, a password entry's body) is encrypted with it (AES-256-GCM) and
   stored in an ordinary field (`sealed`, `body`).
2. The vault key is encrypted separately to each member's **vault identity**
   (age hybrid ML-KEM-768 + X25519), one wrap record per member.
3. A phone's vault identity is stored encrypted by an Android Keystore key
   that works only after a fingerprint or PIN (`AUTH_BIOMETRIC_STRONG |
   AUTH_DEVICE_CREDENTIAL`; not invalidated by enrolling new fingerprints).
4. Names (issuer, label, path, url) stay outside the inner layer, so listing,
   search, logos and Trash work without unlocking.

Each vault has its own key and its own members: being in Pass's vault grants
nothing in Codes'. Details: [docs/codes-vault.md](docs/codes-vault.md),
[docs/proposals/password-manager-prototype.md](docs/proposals/password-manager-prototype.md).

### Keys at rest

| Key | Where | Protection |
|---|---|---|
| Phone device key | layer app | encrypted by an Android Keystore (StrongBox if present) key; usable without the user, so background sync works |
| Desktop device key | `device.keyguard` in `~/.local/share/layer` on woodear (`core/keyguard`) | sealed (AES-256-GCM) under a data key wrapped once per enrolled YubiKey by HKDF of its FIDO2 `hmac-secret` (PIN + touch), plus an optional recovery code. Unwrapped only inside a short-lived, non-dumpable `layer` command (or an optional `layer unlock --for` agent); `layer serve` is a keyless relay run as the `layer` system user. A plaintext `device.key` (0600) remains for scratch homes and until `layer key migrate` ([docs/key-protection.md](docs/key-protection.md)) |
| Phone vault identity | Pass / Codes | encrypted by a Keystore key that needs fingerprint or PIN |
| Desktop vault identity | `device.keyguard`, one per vault | sealed under the same data key as the device key, each with its own HKDF salt and label, so the command's one PIN + touch opens both. In memory only inside that command, or, opt-in, in a `layer unlock --for N --vaults` agent (mlocked, non-dumpable, owner-only socket, refused to helpers, wiped at expiry or `layer lock`); a plain `layer unlock` never holds them. Without `device.keyguard` (scratch homes, tests): a test-grade 0600 file, labelled as such |

### Post-quantum

| Primitive | Used for | Status |
|---|---|---|
| ML-KEM-768 + X25519 (hybrid) | every key encrypted to a device or vault member | PQ; hybrid so a flaw in the young ML-KEM still leaves X25519 |
| ML-DSA-65 + Ed25519 (both required) | segment, checkpoint and roster signatures | PQ |
| AES-256-GCM, 256-bit keys | vault contents | PQ (Grover leaves 128-bit security) |
| ChaCha20-Poly1305 from a 128-bit age file key | segment contents | NIST's lowest PQ category; adequate |
| Keystore / StrongBox keys, FIDO2 `hmac-secret` | keys at rest | symmetric and local |
| WireGuard (Tailscale), TLS | transport | classical, but carries only the ciphertext above |

No current YubiKey does ML-KEM, so woodear's post-quantum private keys (its
device key and vault identities) are in memory while a command (or an unlock
agent; vault identities only with `--vaults`) uses them; at rest they are wrapped only with symmetric crypto
(AES-256-GCM under HKDF-SHA256 of the 256-bit `hmac-secret`). FIDO2's PIN
protocol runs ECDH P-256 over USB inside woodear, never on a network.
Revisit when PQ-capable YubiKeys ship.

## Devices and the roster

```
roster/<version>.json     signed list of member devices (public keys only)
```

- A new device joins with a `layer://join` link naming the pinned first
  device (woodear) and a peer; an existing device adds its public card to the
  roster. Each roster version is signed by a device in the previous one.
- **Roster changes only while woodear is reachable.** Two devices changing it
  while apart would fork it; replication detects that and reports it instead
  of merging.
- **Removing a device** stops new segments being encrypted to it. Data it
  could already read stays readable to it. Vault secrets are protected
  further: removing a vault member makes a new vault key, re-encrypts every
  secret and wraps the key only for the remaining members.

## Storage and sync

Every device keeps a **local copy**:

```
logs/<device-id>/<seq>.seg          one device's changes, append-only, immutable
checkpoints/<device-id>/<seq>.ckpt  a signed, encrypted snapshot of all state
```

- Each device writes only its own folder, so no two devices write the same
  file. Names are opaque ids and counters; a non-member learns only the
  number of devices, sizes and timing.
- **Sync with a peer = copy the files each side lacks**, then apply the
  segments not yet applied. Order doesn't matter: each change carries its
  stamp, so late segments merge the same way, and devices track exactly
  which segments they've applied.
- **Checkpoints (compaction).** A checkpoint covers each device's log up to
  a sequence number. Devices adopt it, delete the covered segments and stop
  exchanging them. On woodear any keyed command writes one when 200 segments
  are uncovered (the keyless relay can't); `layer compact` (or a phone, after
  the Codes migration) writes one on demand. The relay stores a phone's
  checkpoint unread; woodear's next keyed command adopts it and prunes the
  covered segments from the relay. Old values (e.g. a secret before it was sealed) disappear from a
  device once it adopts a checkpoint that covers them.

### When sync happens (no background listening on phones)

| Trigger | What | Detail |
|---|---|---|
| A write | push to woodear 3 s later, from the layer app's process | bursts batch into one segment; WorkManager retries after 60 s if that fails |
| An app on screen | sync every 15 s | `LayerSession` holds a 2-minute lease, renewed by touches; binds the layer app's `WatchService` so Android 17 lets it use the network |
| An app opens | sync at once | |
| Background | hourly WorkManager sweep | |
| Other phone | Bluetooth RFCOMM, nightly at 03:00 while charging, or a button | bridges the same HTTP protocol over the Bluetooth link; no Tailscale needed |

Apps learn about changes through a `ContentObserver` on
`content://dev.mandel.layer.provider/<collection>`, and about sync status
through `_sync`. Phones never hold a listener open in the background.

## Access control

Any app signed with our key can reach the provider (signature permission
`dev.mandel.layer.ACCESS`); the policy in `core/access` then decides what it
may touch, the same way on phones and the desktop.

- **Namespaces.** Each app declares the collection prefixes it owns in
  manifest meta-data `dev.mandel.layer.namespaces` (e.g. `totp.`, `pass.`)
  and reads and writes them freely. A declaration overlapping another app's
  namespace or a reserved prefix is refused.
- **Grants.** Explicit, per device, never synced: `{principal, prefix,
  write, fields}`, given by the owner in the layer app's "Apps with access".
  Field-scoped grants return only those fields (the logo helper reads only
  `issuer` and `label` of `totp.account`).
- **Principals.** On a phone, the calling package. On the desktop,
  `$LAYER_PRINCIPAL` (each helper gets one); unset means the owner at the
  terminal, who is admin. The layer app is admin on a phone.
- Listings are filtered, so names outside a principal's view don't leak.
  Each device keeps a local access log.

## Trash

Layer-wide, in the layer app. Apps describe their deletable collections
(`LayerClient.describe` writes `_meta.coll`), delete with an in-app Undo, and
link to Trash. Trash lists tombstoned records with readable names, restores
them, purges them ("Delete forever", "Empty"), and drops them after 30 days.
Vault secrets stay sealed in Trash.

## Waiting for you

The layer app's main screen starts with what's waiting on the owner, shown
only when there is something, one row each:

- **A device asking to open a vault**: its name and kind, and its key code
  (the same `vault.Fingerprint`, through the gomobile core). Vaults are found
  by their record layout, any prefix P with both `P+wrap` and `P+member`
  collections, so a new vault app needs nothing here. A request is what the
  vault app itself counts (`Requests` in `android/vault`, over `Access.pending`):
  a member record, not removed, with no wrap for the current vault key; none
  before a vault key exists. *Review* opens the app that declares those
  records (`dev.mandel.layer.namespaces`) with the extra
  `dev.mandel.layer.vault.ALLOW` = member id; Codes and Pass unlock as usual
  and then show that member's Allow dialog. Approval stays in the vault app:
  only a member can wrap the key, and the layer app holds no vault identity.
- **An app asking for access**: *Review* opens "Apps with access".
- **Sync with woodear failing for over a day** (once it has worked): *Retry*.

The layer app is admin and already syncs when opened, so a request shows a
moment after that sync, without the vault apps syncing more often. The
section recomputes after the on-open sync and on any provider change
notification while on screen.

## Apps

| App | Package | Layer use |
|---|---|---|
| Codes | `dev.mandel.layer.totp` | its own store; 2FA secrets in the Codes vault; logos from a woodear helper |
| Pass L | `dev.mandel.layer.pass` | password-manager prototype (test vault only); the layer version of `pass` and Password Store |
| AntennaPod L | `dev.mandel.antennapod` | subscriptions, per-episode position and played state, queue; three-way merge with its database; exposes progress on its media browser |
| Voice L | `dev.mandel.voice` | audiobook positions and bookmarks, ids from file names and sizes |
| DingDong, Nightstand | `com.dingdong`, `com.jmandel.nightstand` | none yet; Nightstand reads AntennaPod L's media browser |

## Helpers on woodear

Small jobs that fill records from the network for the phones (logos today)
run on woodear as ordinary layer clients with their own principal.

- An executable in `tools/helpers/` using the `layer` CLI: idempotent, cheap
  when nothing changed, one line per change, non-zero on failure, state under
  `$LAYER_HOME/helpers/`.
- `layer helpers` runs each as principal `helper:<name>`, through an unlock
  agent, so they never hold the device key. The `layer-helpers` user units
  run `layer helpers --if-unlocked` about 20 s after a phone uploads (the
  relay stamps `/run/layer/received`) and hourly; that does nothing unless a
  `layer unlock --for` agent is running, since a unit can't enter a PIN.
  Otherwise run `layer helpers` by hand (one PIN + touch). Adding a helper
  is dropping an executable in `tools/helpers/`.

## App signing

Every app is signed with one key, the layer key (EC P-256, in
`~/.config/layer-signing` on woodear), so the provider's signature permission
holds. Apps were first signed with woodear's Android debug key; each APK now
carries an APK Signature Scheme v3 lineage from the debug key to the layer
key, so installed apps update in place and apps on either key keep the
permission. AGP can't add a lineage, so every build applies the
`dev.mandel.layer-signing` Gradle plugin (`tools/layer-signing`), which
re-signs each APK and fails the build if the key is missing. The key is a
file so agents can build unattended: its password sits next to it, which is
obfuscation, not protection. Backup, restore and rotation:
[docs/signing.md](docs/signing.md).

## Open questions and ideas

- YubiKey NFC on a phone to unlock a vault, or to enroll a new phone in one.
- A travel mailbox (an untrusted bucket) for syncing away from woodear.
- Pass: autofill, import from `pass`, cutover
  ([docs/proposals/password-manager.md](docs/proposals/password-manager.md)).
- PipePipe L: YouTube subscriptions and history through the layer
  ([docs/proposals/newpipe.md](docs/proposals/newpipe.md)).
