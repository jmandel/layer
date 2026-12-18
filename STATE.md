# State

## Plan

1. **core** (Go): device keys, signed + encrypted segments, roster, merge,
   directory store; tests for merge, tamper, unknown signer, removed device.
2. **CLI + `layer serve` on woodear**: `layer init / set / get / ls / devices /
   add / remove / sync`; `serve` is the peer-sync endpoint over HTTP on the LAN
   and Tailscale addresses (systemd user service).
3. **layer app** (Android): gomobile AAR, Keystore-wrapped device key, IPC for
   forks, devices list, sync status. Initial sync peers: woodear (LAN or
   Tailscale, automatic) and the other phone over Bluetooth (nightly while
   charging + a button). No bucket/Wasabi for now.
4. **AntennaPod fork**: positions + subscriptions through the layer.
5. **Voice fork**: audiobook positions.
6. **Codes (TOTP)**: layer-native app, `android/totp`.
7. **Unlock UX**: YubiKey NFC `hmac-secret` on phone, FIDO2 on woodear.

## Status

- [x] 1. core — `core/` (Go 1.27, age v1.4.0 hybrid keys, stdlib crypto/mldsa).
  `go test ./core/...` covers: concurrent edits converge (LWW per field),
  delete then re-create, new device gets a snapshot, removed device can't read
  new segments and its later writes are rejected, store tamper / replay /
  outsider segments rejected, roster chain must start at the pinned device and
  each version be signed by a prior member.
  Compaction (core/checkpoint.go): a checkpoint is a signed, encrypted
  snapshot covering each device's log up to a seq; devices adopt it, delete
  covered segments, and stop exchanging them. Written when 200 segments are
  uncovered (by any keyed `layer` command on woodear; the keyed `layer serve`
  still running there does it until 2b is deployed) or by `layer compact`.
  First run 2026-12-11:
  69 segments → 1 checkpoint on woodear and both phones.
  Known gap: a removal cutoff is the remover's last-seen seq, so sync before
  removing.
- [x] 1b. peer sync — every device keeps a local copy; `Replicate` copies
  missing files both ways; applied segments tracked as a set so out-of-order
  arrival and gaps are fine; roster forks detected (`ErrRosterFork`). Tests:
  sync through woodear, relay phone→fold→woodear, out-of-order, roster fork.
- [x] 2. CLI + serve — `core/cmd/layer`, `core/http.go`. Every request is
  signed by a member device (Ed25519 + ML-DSA-65, ±5 min clock window); the
  server only answers LAN/Tailscale/loopback addresses, validates paths, and
  verifies uploaded roster versions and segments before storing them. Tests:
  HTTP sync with an unreachable first URL, non-member rejected, junk and
  renamed segments rejected, path traversal refused.
  **Live on woodear**: `deploy/install-woodear.sh` built `~/.local/bin/layer`,
  `layer init --name woodear` (woodear is the pinned first device), and
  `layer-serve.service` (systemd user) listens on :7321; answers on
  its LAN and Tailscale addresses. State in `~/.local/share/layer`; its
  `device.key` is plaintext (0600) until the key-protection runbook (2b) is
  run there.
  Join another desktop: `layer join --name X --pinned <woodear id> --peer URL`,
  then `layer add <card>` on woodear, then `layer sync` there.
- [~] 2b. Key protection on woodear — built and tested, **not yet deployed**;
  runbook in [docs/key-protection.md](docs/key-protection.md).
  `core/keyguard`: `device.keyguard` holds the device key sealed under a data
  key wrapped per enrolled YubiKey by HKDF(FIDO2 `hmac-secret`, PIN + touch)
  plus an optional recovery code, and woodear's Pass and Codes vault
  identities sealed under the same data key (own salt each), so one
  assertion per command opens both. Keys live only in short-lived,
  non-dumpable commands (optional `layer unlock --for` agent, same-uid
  socket, carries `LAYER_PRINCIPAL`; with opt-in `--vaults` it also holds
  the vault identities and serves `pass`/`codes`/`trash` to the owner, not
  helpers). `layer serve` is a keyless relay run
  as the `layer` system user from `/var/lib/layer` (accepts segments and
  checkpoints, phone-written ones included, from known non-removed authors
  unread; only woodear's device may prune). `layer key
  migrate/enroll/list/remove/recovery-code/unwrap`, `unlock/lock/status`,
  `helpers [--if-unlocked]`; `deploy/install-woodear.sh` (system unit,
  sysusers, helper user units), `deploy/rollback-woodear.sh`. Migrate moves
  existing test-grade vault identities into the keyguard (same member);
  unwrap writes them back. Tests with a fake authenticator
  (`keyguardtest`): `core/keyguard`, `core/relay_test.go`, `TestCLIThroughRelay`,
  `TestAgent` (incl. helper principal through the agent),
  `TestHelpersRunUnlockedOnce`, `TestVaultsWithKeyguard`,
  `TestMigrateMovesTestIdentity`. Scratch end to end 2026-12-12 with a soft
  FIDO2 tool standing in for libfido2 (relay on a scratch port, a second
  scratch home as the phone): migrate, enroll 3 keys, one touch per command,
  Codes and Pass request/approve/open with the keyguard identity, helpers as
  `helper:fetch-logos` through an agent, phone checkpoint relayed and then
  pruned by woodear, unwrap. **Not verified**: a real YubiKey (libfido2
  output parsing, the silent `up=false` probe, UV `hmac-secret`), the
  system unit's sandboxing, the user path unit watching `/run/layer`.
- [~] 3. layer app (Android) — `android/` (AGP 8.5.2, Kotlin 1.9.25, Gradle 8.9).
  Build: `android/build-core.sh && (cd android && ./gradlew assembleDebug)`.
  Go side: `core/mobile` (gomobile). App: Keystore-wrapped device key
  (StrongBox if available), `layer://join` link (`layer invite` on woodear),
  WorkManager push ~5 s after a change + hourly sweep, sync on app open,
  ContentProvider `call()` API for forks (signature permission
  `dev.mandel.layer.ACCESS`), Bluetooth RFCOMM sync that bridges to the same
  HTTP protocol (nightly 03:00 alarm while charging + a 2-minute button),
  test.ping records on the main screen.
  Sync pattern for every app (android/client): `LayerSession` on the
  activity → the layer app syncs every 15 s while it's on screen (2-min lease,
  renewed on touch), notifies `content://dev.mandel.layer.provider/<coll>` when
  other devices' changes arrive, and `_sync` after every attempt. Apps never
  schedule syncs. Writes push from the layer process 3 s later (WorkManager
  60 s fallback). `tools/e2e-sync A B` measures it (debug builds): 2026-12-11
  push 3.6–4.3 s, on screen ~16 s, on open 0.6 s, both directions.
  Verified 2026-12-11 on both phones over home Wi-Fi: test.ping records
  written on each phone and on woodear appear on all three. Not yet verified:
  Bluetooth phone-to-phone sync; sync over Tailscale away from home.
- [~] 4. AntennaPod fork — `forks/antennapod` (upstream 3.13.0 subtree,
  `dev.mandel.antennapod`, "AntennaPod L"); details in its LAYER.md. Syncs
  subscriptions (`antennapod.feed`), per-episode position / played / history
  date (`antennapod.ep.<feed>`) and the queue with sort keys
  (`antennapod.queue`) by a three-way merge against a per-collection base;
  hooks AntennaPod's `SynchronizationQueue` + EventBus events. Plus a
  User-Agent setting for feeds, downloads and streaming, default no header
  with one retry as AntennaPod on HTTP errors / HTML (simplecast/NPR then
  serve the ad-free file; libsyn and buzzsprout refuse without one); MP3
  inserted-audio removal after download (`layer/adcut`, three all-or-nothing
  rules: reservoir-free runs for Omny, header fingerprint for simplecast,
  reset-bounded pre/post-roll for Acast/art19 checked against the feed's
  duration; TLEN rewritten. Validated against 5-copy truth on 18 episodes:
  exact on simplecast and Omny, pre/post-roll only on Acast/art19, zero
  programme frames cut). Streamed MP3s get the same cut: the episode is
  fetched once into a cache file the player reads, analysed whole when
  complete, and served as the cut file's bytes (playback holds up to 10 s
  for the analysis, else starts uncut and reloads at the mapped position),
  so streamed positions and duration are programme time like a cut
  download. Episode records carry `dur` and positions
  only apply between files within ±60 s. Build: JDK 21, `./gradlew
  :app:assembleFreeDebug`. Unit tests cover the merge (incl. the duration
  guard), sort keys, list ordering, the cutter, the stream fetch/serving
  (chunked, seeks, resume) and the user-agent fallback. Ad removal (download
  and stream) and no-UA default not yet tried on a phone. The client gained
  `LayerClient.batch` (provider method `batch`; falls back to per-record calls
  on an older layer app). Not yet verified on device.
- [~] 5. Voice L — `forks/voice` (subtree of Voice 26.12.5, `dev.mandel.voice`,
  AGP 9.5 / Kotlin 2.5 / JDK 25 toolchain). Module `:layer` syncs
  `voice.position/<book key>` {file, ms, playedAt, speed} and
  `voice.bookmark/<uuid>`; book key = upstream `syncKey()` (SHA-256 of file
  names + sizes). Merge in `layer/.../Plan.kt` (three-way against a local base,
  unit-tested); a playing book never takes over. Seeding through upstream's
  `.voice` folder-sync files. Details and upgrade steps: `forks/voice/LAYER.md`.
  Build: `cd forks/voice && ANDROID_HOME=~/Android/Sdk ./gradlew --no-scan
  :layer:testDebugUnitTest :app:assembleFossDebug`. Not yet verified on phones.
- [x] 6. Codes — `android/totp` (dev.mandel.layer.totp). Unlocks
  with face/fingerprint (or PIN), reads/writes `totp.account`, per-phone
  `totp.usage` (hour-of-week histogram → top-3 suggestions), `totp.logo`.
  Imports: QR scan, QR image, otpauth link, manual, Aegis export (plain or
  encrypted), Google Authenticator migration. `Names.tidy` cleans issuer/label.
  Logos: layer `totp.logo` first (fetched on woodear by `tools/helpers/fetch-logos`, run
  automatically after phone uploads and hourly (DESIGN.md "Helpers");
  `layer set totp.logo <key> domain=|url=` to steer it), then the bundled
  aegis-icons pack (`totp/tools/build-icons.sh`), then a letter.
  Debug-only UI review: `adb shell run-as dev.mandel.layer.totp touch
  files/allow-screenshots` lifts FLAG_SECURE (remove it afterwards).
  Delete is immediate with Undo; "Recently deleted" restores from the layer's
  history (State.Deleted). Offline line when sync has failed for 30 min.
- [~] 6b. Codes vault (2026-12-11; [docs/codes-vault.md](docs/codes-vault.md)) —
  secrets sealed with Codes' own vault key (`sealed`, AES-256-GCM bound to the
  account id); issuer/label/logo stay plain. The startup fingerprint prompt
  is the vault unlock (CryptoObject); the key stays for the existing window.
  Shared with Pass: `core/vault` (key, identities, wraps, approvals,
  rotation), `core/vaultmobile` → `android/vault/libs/vaultcore.aar`, and the
  `android/vault` module (identity, prompts, `VaultController`, access card,
  allow dialog, devices screen); separate vaults, separate membership.
  Migration on the first phone to create the vault: seal live and trashed
  accounts, verify in memory, write, read back and verify, then clear the
  plaintext and write a checkpoint (new provider call `compact`,
  `Node.Checkpoint`). `layer codes request/pending/approve/members/revoke/ls/otp`
  (shares `vaultcmd.go` with `layer pass`; woodear's Codes identity is a
  test-grade 0600 file until key protection (2b) seals it in
  `device.keyguard`). Codes owns `totp.wrap/`, `totp.member/`. minSdk 30.
  Go tests (`core/vault`, `core/codes` incl. checkpoint, `TestCodesCLI`,
  `TestProviderRefusesTotpForOtherApps`) and JVM `SealerTest`, `SessionTest`.
  Migration run end to end on two emulators against a scratch layer
  (codes-vault.md "Emulator run"); not yet on the phones. Update the layer app and Codes on both phones before
  migrating.
- [~] 8. Access control — `core/access`: apps own the collection prefixes
  they declare (manifest meta-data `dev.mandel.layer.namespaces`; helpers in
  `$LAYER_HOME/access.json`), reserved prefixes for the known apps, per-device
  grants (optionally field-scoped), filtered listings, a local access log.
  Enforced by `LayerProvider` (principal = calling package) and the CLI
  (`LAYER_PRINCIPAL`, set per helper by `layer helpers`, also through the
  unlock agent; `layer access`). Layer app: "Apps with access" (requests, grants, log); Trash
  shows other apps only what they may read. Codes, AntennaPod L, Voice L and
  Pass declare their namespaces. Go tests; verified on both phones and on
  emulators (2026-12-11/12): each app reads only its own collections, Codes
  is refused `pass.entry` (`E2eReceiver op=acl`).
- [~] 9. Pass prototype (TEST VAULT, test data only) — plan in
  `docs/proposals/password-manager.md`, what's built and how to try it in
  `docs/proposals/password-manager-prototype.md`. `core/pass` (vault key,
  sealed bodies, age-hybrid member wraps, FIDO2 wraps, rotate), `layer pass`,
  `android/pass` (`dev.mandel.layer.pass`, crypto via `core/vaultmobile`),
  minimal autofill. Go + JVM tests; approvals phone↔phone, phone→woodear,
  woodear→phone and revoke-with-rotation verified on two emulators
  (2026-12-11); installed on both phones.
- [ ] 10. `apps/dingdong` and `apps/nightstand` — DingDong (alerts, quiet during Do Not Disturb and
  Bedtime) and Nightstand (screensaver), moved here from github.com/jmandel/dingdong with
  their history (2026-12-12) and promoted to separate top-level apps. Neither uses the layer yet. Nightstand reads
  played state, position and duration live from AntennaPod L's media browser
  extras (paged, 100 per page); emulator-verified with a debug-only
  `files/fake-headphones` flag. Build: `cd apps/dingdong && ./gradlew :app:assembleDebug`
  and `cd apps/nightstand && ./build.sh` (or `./gradlew assembleDebug`).
- [~] 11. App signing — every app is signed with the layer key (EC P-256,
  `~/.config/layer-signing` on woodear) plus an APK v3 rotation lineage from
  the old debug key, by the `dev.mandel.layer-signing` Gradle plugin
  (`tools/layer-signing`) in all five builds; builds fail without the key.
  DingDong minSdk 26 → 28 (v3-only APKs). Emulator-verified 2026-12-12:
  updates in place in both orders (Layer first, Codes first), Keystore keys
  and data kept, `dev.mandel.layer.ACCESS` held across keys, debug-signed
  downgrade refused, fresh installs fine. Not yet on the phones (install the
  layer app first). Key backup to `pass` not done yet. See
  [docs/signing.md](docs/signing.md).
