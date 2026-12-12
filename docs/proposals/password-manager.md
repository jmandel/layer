# Plan: a password manager on the layer

Status: plan, 2026-12-11. Nothing built yet. Builds on
[key-protection](../key-protection.md) (FIDO2-wrapped device key, keyless
relay, key in memory only during a command).

## Goal

Replace `pass` + GitLab + Android Password Store (APS) + OpenKeychain with
passwords kept in the layer, without being worse than today on any of:

- **Reading a password needs a person.** Today: fingerprint/PIN on a phone
  (OpenKeychain), PIN + touch on woodear (YubiKey OpenPGP). Same bar after.
- **No third party holds anything.** Today GitLab holds the encrypted store
  and its entry names. After: only member devices hold anything.
- **Post-quantum at rest and in transit.** Today: RSA-4096 / P-384
  (classical). After: ML-KEM-768 hybrid and symmetric crypto only.
- **Works on the phones without woodear**, including autofill.
- **Desktop muscle memory keeps working**: `pass show -c`, `passmenu`.

## Shape

```
pass.entry/<random id>          one record per password
  path     "bank/example"       readable without unlocking: listing, search, autofill matching
  url      "example.com"        optional; for autofill and icons
  body     sealed(vault key, the full pass-format text: password line, key: value lines, otpauth://)
  prev     the previous sealed body (one level of history)
  changed  last edit time

pass.wrap/<wrapper id>          how each unlocker recovers the vault key
  kind     "phone" | "yubikey"
  vault    vault key id
  blob     phone:   age hybrid (ML-KEM-768+X25519) to that phone's pass identity
           yubikey: {credential id, salt, AES-256-GCM(HKDF(hmac-secret), vault key)}
```

- **Two locks, both needed to read a password.** Layer encryption gets the
  record onto a member device; the **vault key** opens the body. Holding a
  layer device key (a running layer process, a helper, another layer app)
  is not enough to read any password.
- **The vault key** is one random 256-bit key. It's never stored unwrapped.
  It's wrapped:
  - for each **phone**, to that phone's *pass identity*: a separate age
    hybrid keypair whose private half is wrapped by an Android Keystore key
    that needs biometric or device PIN (`setUserAuthenticationRequired`,
    unlocked via `BiometricPrompt` with a CryptoObject);
  - for each **YubiKey**, by FIDO2 `hmac-secret` (PIN + touch). On woodear
    this is the same mechanism as the device key, with its own salt, so one
    assertion can unlock both for a command. Wraps live in the layer, so any
    YubiKey unlocks the vault on any device; YubiKey NFC on a phone works
    later.
- **Names stay readable without unlocking** (`path`, `url`) inside the
  layer's encryption, so listing, search, `passmenu` and autofill matching
  work as they do with pass. Unlike pass, they never leave member devices.
- **One record per entry, body as one field.** Exact round-trip with pass
  format. Two phones editing the same entry at once: last writer wins; the
  other edit survives in `prev` if that device had seen it. Rare enough.
- **Delete** goes to the layer Trash like any record (restorable 30 days,
  bodies stay sealed there).

## Desktop (woodear)

`layer pass` with pass's subcommands and flags, plus a `pass` shim
(`exec layer pass "$@"`) so existing habits keep working:

| Command | Unlock needed |
|---|---|
| `ls [prefix]`, `find TERM` | layer device key only (one touch, or an open `layer unlock` window) |
| `show [-c[LINE]] PATH`, `otp [-c] PATH`, `grep` | + vault (same touch: one FIDO2 assertion yields both keys) |
| `insert [-m]`, `edit`, `generate [-c] [-n]`, `rm`, `mv`, `history` | + vault |

- Each command runs in its own short-lived process: unwrap, act, wipe,
  exit (key-protection rules: non-dumpable, no core dumps, mlocked).
  `layer unlock --for 10m` covers bursts; `layer lock` ends it.
- **Clipboard:** `xclip`, cleared after 45 s if it still holds what we put
  there (`PASSWORD_STORE_CLIP_TIME` honoured). `edit` uses a 0600 file in
  `/dev/shm`, shredded afterwards.
- **`otp`** computes TOTP/HOTP from the `otpauth://` line in Go (no oathtool).
- **`passmenu`** changes one line: list with `layer pass ls --flat` instead
  of globbing `~/.password-store`.

## Android: "Pass", a small layer-native app

Not an APS fork: upstream APS is archived and built on files, git and PGP
throughout, so a fork would mean replacing its core while owning ~20k lines
of unmaintained code. A layer-native app follows Codes' patterns:

- **List and search** (no unlock), **view, copy, OTP** (biometric unlock of
  the vault, then a short in-memory window like Codes' 2-minute lock),
  **edit and generate**, Undo after delete, Trash link.
- **Autofill:** port APS's autofill service onto its `autofill-parser`
  library (LGPL; ~1.5–2k lines incl. inline suggestions on API 30+). Match
  the requesting app or web domain against `url`/`path` without unlocking;
  datasets require authentication, which unlocks the vault with biometrics,
  decrypts the one body and fills. "Save login" writes a new entry.
  Only one autofill service can be active: switch from APS when this one
  is ready.
- **Enrolling a phone:** it creates its pass identity and publishes the
  public half; any unlocked device adds `pass.wrap/<phone>`. No bodies are
  re-encrypted.

### Layer changes this needs

1. **Collection access control in the provider.** Today any layer app
   (signature permission) can read every collection. Add a per-package
   allowlist of collection prefixes in `LayerProvider`, with `pass.*` only
   for the Pass app (and Trash in the layer app). The vault key already
   keeps bodies safe; this keeps even names private to Pass.
2. **A real release signing key** for all layer apps, replacing
   `~/.android/debug.keystore` (whose password is well known), kept per the
   key rule: secret keys stay where they're used, never in git or backups
   of the repo.

## Removing a device or rotating

- **Lost YubiKey:** remove its `pass.wrap` (and its key-protection slot).
  The vault key never left anything, so no re-encryption is needed unless
  you suspect it was used.
- **Lost or replaced phone:** remove it from the roster, generate a new
  vault key, re-encrypt every body (one batch, ~300 records, one segment),
  rewrap for the remaining phones and YubiKeys. Old ciphertext disappears
  from the store at the next checkpoint. Then rotate what matters, as with
  any lost device.

## Migration

1. **Import on woodear** (YubiKey in, gpg PIN cached; check the OpenPGP
   card's decrypt touch policy first so it isn't one touch per entry):
   `layer pass import ~/.password-store` decrypts each entry with gpg in
   memory, writes all entries in one batch, then re-reads and compares every
   body before reporting success. Re-runnable: updates changed entries by
   path, leaves the rest.
2. **Shadow period:** pass + GitLab stay canonical; use `layer pass` on
   woodear and the Pass app on the phones read-only; re-import after edits.
3. **Cutover:** final import; the layer becomes canonical; stop pushing to
   GitLab (remove the remote on woodear, turn off APS sync); keep the GitLab
   project read-only as a fallback for a while, then delete it.
4. **Rollback at any point:** `~/.password-store` and `/usr/bin/pass` stay
   on woodear untouched; `layer pass export DIR` writes pass-format files
   gpg-encrypted to `.gpg-id` for anything changed since cutover.
5. Work through the password rotation backlog (kept in the store itself).

## Phases

| # | What | Done when |
|---|---|---|
| 0 | Key protection deployed on woodear (built, incl. the desktop vault identities in `device.keyguard`; runbook in `docs/key-protection.md`) | `layer get` on woodear needs PIN + touch; phones sync through the keyless relay |
| 1 | Vault key with YubiKey wraps; `layer pass ls/find/show/otp`; import + verify; `pass` shim; `passmenu` switch | daily desktop use from the layer, pass still canonical |
| 2 | Pass app: list, search, view, copy, OTP; phone pass identities and wraps; provider collection ACL; release signing key | both phones read every entry with biometrics |
| 3 | Writes everywhere (CLI insert/edit/generate/rm/mv/history; app editor + generator); cutover | the layer is canonical; GitLab read-only |
| 4 | Autofill; YubiKey NFC unlock on phones; delete GitLab project | APS and OpenKeychain uninstalled |

Each phase ends with on-device checks (ADAPTERS.md §9) and the e2e sync
test; phase 2+ at 115% and 200% text.

## Decisions (recommendations marked)

1. **Second lock on password bodies:** vault key behind user presence
   (**recommended**), vs. layer encryption only (like Codes — any process
   holding a layer key could read passwords; worse than today).
2. **Vault unlock on woodear:** per command, with optional `layer unlock
   --for N` (**recommended**, matches key protection), vs. a standing window.
3. **Phone unlock window after biometric:** 2 minutes like Codes
   (**recommended**), vs. every view.
4. **Readable without unlocking:** path and url (**recommended**), vs. also
   username (nicer autofill labels), vs. nothing (no listing or autofill
   matching before unlock).
5. **History:** one previous version per entry (**recommended**), vs. last N.
6. **Codes vs. `2fa/` entries:** import `2fa/` as ordinary entries; Codes
   stays the 2FA app (**recommended**), vs. merging them.
   *Decided 2026-12-11:* Codes stays separate and gets **its own vault**,
   with the same design and approval flow as Pass's (shared code:
   `core/vault`, `android/vault`), so its TOTP secrets need the second lock
   too instead of layer encryption alone. Being a member of one vault grants
   nothing in the other. See [codes-vault](../codes-vault.md).
