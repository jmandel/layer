# Password manager: prototype

Status: prototype, 2026-12-11, for trying the interfaces, permissions and UX
of [the plan](password-manager.md). **Test data only.** Nothing here reads,
imports or touches `~/.password-store`, gpg or OpenKeychain: there is no
import command, every record written carries `test: true`, the app shows a
TEST VAULT banner, and sample entries are obviously fake (`example/bank`,
generated passwords, the RFC 6238 test secret).

## What's built

| Part | Where | State |
|---|---|---|
| Vault crypto and records | `core/vault` (shared with Codes) + `core/pass` (entries) | seal/open, member wraps (age hybrid), YubiKey wraps (FIDO2 hmac-secret), approve, revoke + rotate, wipe; Go tests |
| Pass app | `android/pass` (`dev.mandel.layer.pass`, "Pass (test)") | list + search, view, copy, live TOTP, edit, generate, new, delete with Undo, Trash, devices with access, approve/deny, revoke + rotate, sample entries, wipe; JVM tests |
| Pass crypto on the phone | `core/vaultmobile` → `android/vault/libs/vaultcore.aar` (shared with Codes), plus the `android/vault` module (identity, prompts, approval flow, access card, devices screen) | the same Go code, in the Pass process |
| Autofill | `android/pass/.../autofill` | minimal: match by app package or web domain, biometric unlock, fill username + password |
| Desktop CLI | `layer pass` (`core/cmd/layer/pass.go`) | request, init, pending, approve (code + y/N), members, revoke, yubikey add, ls, find, show [-c[N]], otp [-c], insert [-m], generate [-n] [-c], rm, samples, wipe; tests with fake unlock and clipboard |
| Access control | `core/access`, enforced by `LayerProvider` and the CLI | namespaces, grants, field filtering, no name leaks, access log; "Apps with access" screen in the layer app; Go tests |

APKs (debug): `android/pass/build/outputs/apk/debug/pass-debug.apk`,
`android/app/build/outputs/apk/debug/app-debug.apk` (the layer app, with the
access control), `android/totp/build/outputs/apk/debug/totp-debug.apk`
(Codes, now declaring its namespaces). Build: `android/build-core.sh`, then
`cd android && ./gradlew :app:assembleDebug :pass:assembleDebug :totp:assembleDebug`.

## Records

As in the plan, plus member records:

```
pass.entry/<random id>    {path, url, body, prev, changed, test}
pass.wrap/<member id>     {kind: phone|desktop|yubikey, vault, blob, member, name, by, created, test}
                          yubikey also {credential, salt, rp}
pass.member/<member id>   {name, kind, recipient, created, removed, test}
```

- `pass.member` is a device's *pass identity*, public half: what it
  publishes to ask for access. The member id is random per install (the
  Pass app can't see the layer device id; it doesn't need to).
- A device has access when a `pass.wrap` for the current vault names its
  member id. **Pending** = a member with no wrap.
- The **current vault** is the vault id with the most wraps (oldest on a
  tie), so two phones that each created a vault while apart converge; bodies
  sealed under the other key show as unreadable until someone re-saves them.
- `describe` names `pass.entry` by `path`/`url` for Trash.

## Crypto

All of it is `core/vault` (vault name "pass"; Codes has its own vault with the same code, see [codes-vault](../codes-vault.md)) plus `core/pass` for entries, compiled for the phone with gomobile
(`core/vaultmobile`, arm64 + x86_64) so the app and `layer pass` share one
implementation and one format.

| Thing | Construction |
|---|---|
| Vault key | 32 random bytes; id = first 8 bytes of HMAC-SHA256(key, "layer pass vault id") |
| Body | `pass1.<vault id>.<base64url(nonce ‖ AES-256-GCM)>`, AAD = entry id + vault id (a body can't be moved to another entry) |
| Phone and desktop wraps | age hybrid **ML-KEM-768 + X25519** to the member's pass identity, the same recipients the layer uses for devices |
| Phone identity at rest | AES-256-GCM key in the Android Keystore (StrongBox if present), `setUserAuthenticationRequired`, timeout 0, biometric strong **or** device PIN; used only through `BiometricPrompt` with a `CryptoObject` (one decrypt per prompt) |
| YubiKey wrap | AES-256-GCM(HKDF-SHA256(hmac-secret, salt, "layer pass vault wrap"), vault key), `fido2-cred`/`fido2-assert` from libfido2 |
| Unlocked window | the vault key stays in the Pass process 2 minutes after a prompt (shared with autofill); lock, screen off or the window closing zeroes it |

Why this shape: the vault key never exists outside a device that unwrapped it,
and the layer app never sees it (crypto runs in the Pass process, not behind
a layer-provider `seal`/`open` call), so holding a layer device key still
isn't enough to read a password, as the plan requires. Phone-side wraps are
post-quantum like the rest of the layer; no gap there.

Gaps against the plan:

- **Desktop identity**: with key protection ([key-protection](../key-protection.md))
  woodear's pass identity is sealed in `device.keyguard` under the same data
  key as the device key (own salt), so one PIN + touch per command opens
  both, inside a non-dumpable process. Without it (scratch homes, tests) it
  is a plaintext 0600 file (`$LAYER_HOME/pass/identity`,
  `vault.TestIdentityFile`), labelled as test-grade wherever it's used.
  `LAYER_PASS_UNLOCK=fido2` (a YubiKey wrap of the vault key itself, a
  second assertion) is still tested only with a fake authenticator.
- **Memory hygiene**: Kotlin zeroes the identity and vault-key byte arrays,
  but the Go side copies the identity into an immutable string. Fine for
  test data; for real use, pass `[]byte` through age's parser or keep the
  identity in a Go-side buffer that's wiped.
- **Device PIN unlocks too** (as the plan says), so the key isn't invalidated
  by a new fingerprint. If the Keystore does invalidate it, the app resets
  the phone's identity and it asks for access again.
- **Revocation** rotates the vault key and re-seals every body in one batch,
  but a revoked device keeps what it already read, and layer history (old
  segments until the next checkpoint, Trash) still holds old-key bodies.
  YubiKey wraps can't be redone from a phone, so rotation drops them (the app
  says which).
- **Concurrent edits** to one entry: last writer wins; `prev` keeps the
  previous body the writer saw.

## Permission model

Two independent gates, both on by default:

1. **Layer access control** (`core/access`, every device): which app may see
   which records at all. Apps declare namespaces in their manifest
   (`dev.mandel.layer.namespaces`): Pass owns `pass.` and
   `_meta.coll/pass.`; Codes `totp.account/`, `totp.usage/`, `totp.wrap/`, `totp.member/`; AntennaPod L
   `antennapod.`; Voice L `voice.` (each with its `_meta.coll/…`). These
   prefixes are also *reserved*, so another app can't claim them first.
   Anything outside an app's namespaces needs a grant the owner gives on that
   phone (*Layer → Apps with access*), optionally limited to fields. Listings
   are filtered, so other apps can't even learn entry names. The layer app is
   the admin (Trash across apps, devices). Woodear: the CLI enforces the same
   policy for helpers (`LAYER_PRINCIPAL=helper:<name>`, set by
   `layer helpers`), from `$LAYER_HOME/access.json`.
   Default grants: the logo helper reads `totp.account` issuer + label and
   owns `totp.logo`; Codes reads `totp.logo`.
2. **Vault membership** (Pass): which device may decrypt bodies. A new device
   publishes its member record; an unlocked member sees *"Allow <device> to
   open the vault?"* with a short key code that the asking device shows too.
   Allow wraps the vault key for it; Deny or Remove marks its member record `removed: true` (kept, not deleted), so that device shows *No access* with *Ask for access* instead of asking again by itself; only a device whose record vanished (a wipe) re-asks automatically when a vault appears.

Unknown packages (signed with the layer key but declaring nothing) get only
`test.*` and the non-data calls (`sync`, `watch`, `status`).

Caveats: on woodear, helpers run as the same user, so the policy is a guard
against mistakes, not against a hostile helper (with key protection they
no longer hold the device key, but a helper could still act as the owner
through a running unlock agent).
On Android 14+ Trash learns who opened it only when the caller shares its
identity (`LayerClient.openTrash` does); otherwise it shows nothing to other
apps. Change notifications aren't filtered (collection names only).

## How to try it (two phones)

Install the three debug APKs on both phones (layer app first; both already
joined to the layer). Then:

1. **Phone A**, open *Pass (test)*. The card says *Set up this phone*: tap
   *Set up*, confirm with fingerprint or PIN. Then *No vault yet → Create
   test vault*.
2. ⋮ → *Add sample entries*: 12 fake entries in `example/`, `social/`,
   `work/`, `2fa-test/`, `wifi/`, `apps/`, `misc/`.
3. Search ("vpn", "example bank"): no prompt needed. Open an entry: *Unlock
   to show* prompts once; for 2 minutes after, others open directly. Copy
   password (clipboard marked sensitive, cleared after 45 s), Show/Hide,
   `2fa-test/example-totp` shows a live code.
4. Edit an entry (body: first line is the password), *Generate password*
   (length and character kinds), Save. New entry with +. Delete → Undo;
   delete again → ⋮ → Trash → Restore.
5. **Phone B**, open Pass: *Set up*, then the card says *Waiting for access*
   with a code like `4F2A-91C3-07BD`.
6. **Phone A** (after a sync, ~15 s with the app open): unlocked, it shows
   *Allow <Phone B> to open the vault?* with the same code. Locked, the card
   says *1 device asking* → *Unlock to review*; after *Later* (or Back) an unlocked A keeps the card with *Review*, which reopens the dialog. Allow (or Deny: B's card
   returns to *Ask for access*).
7. **Phone B**: entries open after its own prompt.
8. ⋮ → *Devices with access*: both phones, who allowed whom, key codes.
   *Remove…* on B rotates the vault key; B shows *No access* (with *Ask for access*, not an automatic new request) and
   can't open bodies; A still can.
9. **Layer app → Apps with access**: Pass owns `pass`, Codes `totp.account`
   and `totp.usage`, and so on; *Recent access* lists reads per app. To see a
   refusal from adb (debug layer app; evaluates the policy for a package,
   reads no values):

   ```
   adb shell am broadcast -n dev.mandel.layer/.E2eReceiver --es op acl \
     --es pkg dev.mandel.layer.totp --es method list --es coll pass.entry
   # → data="denied: access denied: dev.mandel.layer.totp may not read pass.entry"
   # with --es pkg dev.mandel.layer.pass → data="allowed (N records visible)"
   ```

   Unit test: `TestProviderRefusesPassListingForOtherApps` in
   `core/mobile/access_test.go`.
10. ⋮ → *Wipe test vault* when done: deletes every test entry, wrap and
    member, and this phone's Pass key.

Check at 115% and 200% text: the list rows, the access card and the dialogs
use flowing rows so buttons wrap instead of clipping.

Also check a font-size change, fold/unfold and rotation with an entry open,
mid-edit and with a dialog up: the screen, the edit text and the dialog stay
(state lives in a ViewModel and `rememberSaveable`), and so does the unlock
window (process-scoped, like Codes). The one-time code has Codes' thin
draining bar, no seconds text, and the next code in its last 5 s. *Other
lines* leaves out lines already shown as fields (username/login/user/email,
url, otpauth).

**Woodear and phones approve each other the same way.** Woodear runs as the
owner (admin principal) against its normal `LAYER_HOME`. Its pass identity
is sealed in `device.keyguard` once key protection is set up, else a
test-grade 0600 file; every command that opens the vault says which on
stderr ("vault opened with YubiKey-protected identity" / "test identity,
not YubiKey-protected").

Woodear asks, a phone allows:

```
layer sync
layer pass request --name woodear  # prints "Key code: XXXX-XXXX-XXXX"
layer sync                         # the phones see it on their next sync
#   Phone (Pass open, unlocked): "Allow woodear to open the vault?" + the same code → Allow
layer sync
layer pass members                 # woodear listed "(this desktop)"
layer pass show example/bank
```

A phone asks, woodear allows:

```
#   Phone B: Pass → Set up → "Waiting for access", code shown
layer sync
layer pass pending                 # code, kind, name of each waiting device
layer pass approve <name or code>  # shows the code, asks "Allow? [y/N]"; -y skips the question
layer sync                         # phone B can open the vault after its next sync
```

Everything else:

```
layer pass init --name woodear     # only on a layer with no vault: creates it here
layer pass samples; layer pass ls; layer pass find bank
layer pass show -c example/bank    # xclip, cleared after 45 s
layer pass otp 2fa-test/example-totp
layer pass generate -n work/example-vpn 20
layer pass revoke <name or code>   # shows the code, asks y/N (-y skips); remove + rotate
layer pass wipe
```

Emulators: the gomobile AARs carry arm64 and x86_64 (`android/build-core.sh`),
so the layer app and Pass run on x86_64 emulators too.

**Autofill**: Settings → Passwords & accounts → Autofill service → *Pass
(test)*. Make an entry whose url is a test site's domain (e.g.
`https://example.com` has no login form; use any local test page with a
username + password form, or an app whose package you put in url, like the
sample `apps/example-android` → `com.example.android`). Tapping the field
offers matching entries by path; choosing one prompts (unless unlocked),
then fills. Switch the service back afterwards (only one can be active).

## Not built / stubbed

- Autofill: no inline suggestions (API 30+ keyboard chips), no "save login",
  no search for entries that don't match, no OTP field fill. The parser's
  `fillWith` helper didn't resolve from Kotlin 1.9, so username/password are
  filled directly.
- No `layer pass edit`, `mv`, `history`, `grep`, `passmenu` shim or `pass`
  shim; no import/export (deliberately, for the test-data rule).
- No YubiKey NFC unlock on the phones; the desktop FIDO2 path is untested
  against a real key.
- No release signing key (still the debug keystore).
- Access requests show as a notification plus the *Apps with access*
  screen; there's no in-app flow for an app to wait for the answer.
- Not run on a device yet: the coordinator does device testing.
