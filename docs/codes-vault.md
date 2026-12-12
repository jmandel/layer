# Codes: its own vault

Status: built 2026-12-11; migration run end to end on two API 37 emulators
against a scratch layer (see "Emulator run" below), not yet on the phones. Codes (`android/totp`)
used to keep each account's TOTP secret as a plain field in `totp.account`,
with a fingerprint prompt that was only a screen gate. Anything holding a
layer device key could read every secret. Now the secrets are sealed with
Codes' own vault key, with the same design and approval flow as Pass's vault
and the same code (`core/vault`, `android/vault`). It is a separate vault:
being a member of Pass's vault grants nothing here, and the reverse.

## Records

```
totp.account/<id>   {issuer, label, sealed, algo, digits, period, added, icon}
                    sealed = "codes1.<vault id>.<base64url(nonce ‖ AES-256-GCM(secret))>",
                    AAD binds the account id and vault id
                    secret = "" (held the base32 secret in plaintext before the vault)
totp.wrap/<member>  the vault key wrapped to a member's identity (core/vault)
totp.member/<member> a device's Codes identity, public half (asking for access)
totp.usage/...      unchanged
totp.logo/...       unchanged (logo helper on woodear)
```

Issuer, label and logo stay readable without the vault key. That's only for
the parts that don't hold it: the logo helper (its grant is still issuer and
label only), Trash names, `layer codes ls`, and the waiting-for-access and
no-access screens, which show account names without codes. Digits, period
and algorithm stay plain. Codes owns `totp.wrap/` and `totp.member/` (manifest
namespaces, reserved in `core/access`), and no other app can list or read
them (`TestProviderRefusesTotpForOtherApps`).

## Unlocking

Codes still asks for the fingerprint at startup, and that one prompt is the
vault unlock: a `BiometricPrompt` with a `CryptoObject` decrypts this phone's
Codes identity (an age hybrid ML-KEM-768 + X25519 key, wrapped by a Keystore
key that needs biometric or device PIN, one use per prompt). The identity
unwraps the vault key, and the vault key opens every secret. The key stays in
the Codes process for the existing window: until screen-off or 2 minutes
away. Locking zeroes it and drops the opened secrets. The list, bar, rows and
grouping are as before. Adding accounts (QR scan, QR image, otpauth link,
manual, Aegis, Google Authenticator export) seals each secret as it's written.
Undo after a delete writes back the sealed record from Trash.

A phone not in the vault yet (no Codes key, or waiting for approval) gets
the old plain prompt. It then shows the access card and the account names,
with dots in place of codes. Accounts that aren't sealed yet still show
codes, so nobody loses 2FA during the switch.

The access card appears only when there's something to do:

| Card | When | Button |
|---|---|---|
| Set up this phone | no Codes key on this phone | Set up (fingerprint; makes the key, asks for access) |
| Seal your codes | key made, no Codes vault anywhere | Create Codes vault |
| Waiting for access | asked, not allowed yet | none; shows the key code to compare |
| No access | removed or denied | Ask for access |
| N devices asking for access | someone is waiting | Review (opens Allow / Later / Deny with their code) |

*Devices with access* sits at the foot of the list, next to Trash. It shows
who has access, who allowed whom and the key codes, and has *Remove…*, which
rotates the key.

## Migration (the owner's real accounts)

Before starting, update the layer app and Codes on **both** phones. An older
Codes can't read sealed accounts (its list goes empty), and if it re-imports
accounts it writes plaintext again. That plaintext gets sealed at the next
unlock on a phone in the vault, but it sits in a new segment until a later
checkpoint.

**First phone (say the Pixel):**

1. Open Codes: plain prompt, codes as before, card *Set up this phone*.
2. *Set up*: fingerprint. Codes makes this phone's key and publishes its
   member record. The card says *Seal your codes*.
3. *Create Codes vault*. Codes first syncs with woodear and refuses if it
   can't ("Connect first, so two phones don't each make a vault"). Then it
   creates the vault key, wraps it for this phone, and seals every account:
   1. it seals each plaintext secret, live and in Trash, in memory, and
      opens it again to compare;
   2. one batch writes `sealed` for all of them. A trashed account gets a
      fresh delete in the same batch, so it stays in Trash and isn't
      restored;
   3. it reads everything back from the layer (list and Trash) and opens
      each `sealed` value. If any value doesn't match its plaintext, it stops
      here: no plaintext is removed, and the message names the accounts;
   4. a second batch sets `secret` to `""` for each verified account
      (trashed ones re-deleted again);
   5. it reads back once more and reports anything still in plaintext;
   6. it syncs and writes a checkpoint (provider call `compact`), so the
      segments that held the plaintext leave this phone at once.
4. The snackbar says how many accounts it sealed and whether the checkpoint
   was written. From then on the startup prompt opens the vault.

The same seal-and-verify pass (the `Sealer`) runs at each unlock on any phone
in the vault, whenever it finds a plaintext secret (for example one written
by an older Codes) or a secret sealed under another Codes vault that this
phone also holds a key for. If a run fails, it doesn't retry until the next
unlock, so it can't loop writing segments.

**Second phone (the Fold):**

1. Open Codes: plain prompt. The rows show names and logos with dots for
   codes, and the card says *Set up this phone* ("Each account's secret is
   sealed with the Codes vault key…").
2. *Set up*: fingerprint. The card turns to **Waiting for access**: "Codes
   are sealed; this phone shows them once a device with access allows it…"
   with its key code, for example `4F2A-91C3-07BD`.
3. On the Pixel, open the **Layer app**: after its on-open sync, *Waiting for
   you* lists "Fold (phone) asks to open Codes" with the same code. *Review*
   opens Codes, which unlocks (fingerprint) and shows *Allow Fold to open the
   vault?*. Choose Allow. (Codes open and unlocked shows the same dialog after
   its own sync, about 15 s on screen. If the Pixel is locked, the card says
   *1 device asking for access*, and *Review* reopens the dialog after Later.)
4. On the Fold, after its next sync: one fingerprint prompt opens the vault
   and the codes appear. If that prompt is dismissed, tapping a row brings it
   back.

Woodear can be a member too (`layer codes request`, then Allow on a phone:
the request shows in the Layer app's *Waiting for you* too), or can approve
phones (`layer codes approve`).

### Waiting for you (Layer app)

Codes only sees a request when it syncs while on screen. The Layer app syncs
whenever it's opened and can read every collection, so its main screen lists
devices waiting for any vault (DESIGN.md, "Waiting for you"): name, kind and
key code, and *Review*, which opens Codes with the extra
`dev.mandel.layer.vault.ALLOW` = the member id. Codes then unlocks as usual
(its startup prompt) and shows that member's Allow dialog
(`VaultController.allowFrom`). A request already answered by then gives
"That request was already answered". The Layer app can't approve: it has no
Codes identity. Tests: `RequestsTest` (android/vault), `WaitingTest`
(android/app). Not yet run on emulators.

## Trash

Before the migration, Trash held deleted accounts' last values, including
the plaintext `secret`. The migration seals those too and clears their
plaintext (steps 3.2 and 3.4). The record is re-deleted in the same batch,
so it stays in Trash. Side effect: its deletion time becomes the migration
time, so the 30-day expiry starts again. Restore writes the sealed record
back. Rotation (Remove…) re-seals trashed accounts under the new key, so they
stay restorable.

## Where plaintext can remain afterwards, and how to purge it

The current state holds no plaintext secret after the migration, live or in
Trash. Older copies remain in history:

| Where | What | Until |
|---|---|---|
| The migrating phone | segments it hadn't applied when it wrote the checkpoint (normally none) | the next checkpoint |
| woodear's store (`layer serve`) | old segments, and its older checkpoint (a full snapshot taken before the migration) | it adopts the phone's checkpoint. That happens when the phone pushes it (the upload handler syncs and prunes covered segments and dominated checkpoints), a few seconds after the migration if woodear is reachable, otherwise at the phone's next sync |
| the other phone's store | the same old segments and checkpoint | its next sync with woodear (opening any layer app, or the hourly sweep) or the nightly Bluetooth sync |
| any segment written after the checkpoint with a plaintext secret (an older Codes re-importing) | that write | the next checkpoint (`layer serve` writes one at 200 uncovered segments) |
| outside the layer | Aegis exports, Aegis/Google Authenticator themselves, any backup of a layer store directory | until you delete them |

To purge by hand on woodear (as the owner, normal `LAYER_HOME`). With key
protection woodear's copy is the relay, so the phone's checkpoint is already
there; any keyed command below adopts it and prunes the relay:

```
layer sync        # without key protection: pull the phone's checkpoint if it hasn't arrived
layer compact     # checkpoint everything this copy has; deletes covered segments and older checkpoints
layer codes ls    # every account should say "sealed"; "plaintext" lists any left
layer trash totp.account   # Trash: every "secret" should be ""
```

The phones then drop their old copies when they adopt that checkpoint at
their next sync. If the layer app on a phone predates the `compact` call,
Codes says "no checkpoint (…); run `layer compact` on woodear", and woodear's
compaction does the same job a little later.

As with any lost device: a device that already read a secret keeps it.
Rotation (Remove…) protects new seals, not secrets already copied, so reset
2FA on the accounts that matter if a phone is lost.

## Desktop

`layer codes` shares the device commands with `layer pass`
(`core/cmd/layer/vaultcmd.go`) on Codes' vault. With key protection
([key-protection](key-protection.md)) woodear's Codes identity is sealed in
`device.keyguard` and opens with the same PIN + touch as the device key;
`request` and every command that opens the vault say "YubiKey-protected
identity". Without `device.keyguard` (a scratch home, or woodear before
`layer key migrate`) it is a test-grade 0600 file
(`$LAYER_HOME/codes/identity`), and they say "test identity, not
YubiKey-protected". `layer key migrate` moves an existing file into the
keyguard, keeping the membership.

```
layer codes request [--name woodear]   # publish woodear's Codes identity; prints its key code
layer codes pending                    # devices waiting, with key codes
layer codes approve [-y] NAME|CODE     # shows the code, asks y/N, wraps the key for it
layer codes members                    # who has access, who's waiting
layer codes revoke [-y] NAME|CODE      # remove and rotate (re-seals every account, live and in Trash)
layer codes ls                         # accounts and how each secret is kept (no unlock)
layer codes otp ISSUER[/LABEL]         # current code (opens the vault)
```

There's no `layer codes init`: the vault is created on a phone, which seals
the existing accounts.

To try it without touching the real layer, use a scratch home:

```
export LAYER_HOME=~/hobby/.agent-scratch/codes-test
layer init --name scratch
layer set totp.account a1 issuer=Example label=me secret=JBSWY3DPEHPK3PXP
layer codes ls          # plaintext Example/me
layer codes otp example # works, warns it isn't sealed
```

## Two vaults made while apart

The sync before *Create* makes this unlikely. If it happens anyway, the
vault with more wraps (the older one on a tie) is current. A phone that also
holds a key for the other vault re-seals those accounts under the current
key at its next unlock. Rotation refuses while any account is still sealed
under another vault key, because rotation drops that vault's wraps and those
accounts would be lost.

## Code

| Part | Where |
|---|---|
| Vault (key, identities, wraps, approvals, rotation), shared with Pass | `core/vault`, gomobile `core/vaultmobile` → `android/vault/libs/vaultcore.aar` |
| Codes records, rotation incl. Trash, `ls`/`otp` | `core/codes`, `core/cmd/layer/codes.go` |
| Shared Android flow (identity, prompts, controller, card, dialog, devices screen) | `android/vault` |
| Seal / verify / clear, sweep, rotation writes | `android/totp/.../Sealer.kt` |
| Checkpoint from a phone | `Node.Checkpoint` (`core/mobile`), provider `compact`, `LayerClient.compact` |
| Tests | `core/vault`, `core/codes` (migration writes and checkpoint on the real layer), `core/cmd/layer` (`TestCodesCLI`), `core/mobile` (`TestProviderRefusesTotpForOtherApps`), `android/totp` `SealerTest` (fake layer with tombstones and Trash) |

## Emulator run (2026-12-11)

Two API 37 x86_64 emulators (A, B) on a scratch layer served from the
desktop, seeded the way an old Codes writes: four live plaintext accounts
and one in Trash.

- A, fresh Codes: plain prompt, codes shown, *Set up* → fingerprint →
  *Seal your codes* → *Create Codes vault*. Afterwards `layer codes ls`
  showed all four `sealed`. `layer get totp.account acct1` had
  `"secret": ""` and a `codes1.` value in `sealed`. `layer trash
  totp.account` still listed acct5, sealed, with `"secret": ""`.
- A's checkpoint reached the desktop, which adopted it and pruned every
  segment from before the migration. Both phones' stores then held only that
  checkpoint and the segments written after it.
- B: plain prompt, names with dots, *Set up* → *Waiting for access* with
  its key code. A showed *Allow … to open the vault?* with the same code →
  Allow. B opened the vault prompt by itself; after the fingerprint its four
  codes matched A's at the same moment.
- A cold start: the one startup prompt opens the vault and the codes.
- Desktop `layer compact` then folded the eight newer segments into its own
  checkpoint. Grepping the stores for a base32 secret finds nothing, but
  that proves little, since every file is encrypted. What matters is which
  files from before the migration are left, and none were.

The first run found a bug: on a phone not in the vault, the plain prompt
succeeded but Codes stayed on "Codes is locked". Reading the session key
with none held ran `lock()`, which also ended the plain unlock. Fixed in
`KeySession`; `SessionTest` covers it, and it fails on the old code.

## Allowed while the prompt is up (2026-12-12)

Seen on a phone: it was waiting for access and came back to Codes (screen
on), and only then did the sync bring its wrap. Codes picked the startup
prompt from the access it had loaded before that sync, so it showed the
plain prompt. Touching it left every code hidden, and the vault prompt that
should have come next never appeared. On an emulator pair the same steps
gave two prompts in a row: the logs show the first one without a Keystore
operation (`operationId=0`), and only the second opened the vault.

Now a phone that has an identity always gets the identity prompt, whether
it's in the vault or still waiting (`VaultController.open`). What that
prompt opens is decided when it succeeds, from the access loaded by then
(`Opener`). If the wrap is there, the same prompt opens the vault; if not,
the phone stays on the plain unlock. Only a phone that isn't set up gets the
plain prompt (`Prompt.plain`). All prompts share one guard, because a
second BiometricPrompt takes over the first one's callback. Checked on two
emulators: screen off while waiting → allow → screen on gave one app
prompt, and it opened the codes. A cold start while waiting gave one
prompt and the waiting card. Allowed while open gave one prompt, then the
codes. `SessionTest` covers the change.
