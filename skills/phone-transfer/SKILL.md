---
name: phone-transfer
description: Playbook for setting up or replacing an Android phone (Pixel) over adb — adding a second phone, cataloging sideloaded apps, moving APKs, app state and permissions, driving in-app exports by UI automation, re-keying per-phone OpenPGP keys for pass, and (experimental) joining the phone to the layer. Use when a phone is added, replaced, or needs adb-driven app/state extraction.
---

# Android phone setup and transfer (adb-driven)

Proven end to end on 2026-08-19 (Pixel 10 Pro XL → Pixel 11 Pro XL, Android 17 / SDK 37).
Used again 2026-12 to add a second phone (Pixel 11 Pro Fold) next to the main one.
Current device set: two phones plus the always-on desktop (woodear).

Personal identifiers (key emails, fingerprints, the pass remote, device serials) are NOT in
this file — this repo is public. They live in the private notes at
`~/.password-store/skills/phone-transfer/NOTES.md`; read them when a step needs them.

Helper scripts sit next to this file: `ui.py`, `vh.py`, `voice_scan.py` (serial via
`$ANDROID_SERIAL` or argv[1]), `perm-transfer.sh OLD NEW PKGFILE`,
`restore-to-new-phone.sh NEW STAGING_DIR`.

## Which case is this?

- **Replacing a phone**: Google's phone-to-phone transfer, then the adb steps below for
  whatever it misses, then re-key.
- **Adding a phone (or comparing two live phones)**: diff the two phones first; most
  of the work is installing the same non-Play apps, giving the new phone its own key, and
  joining it to the layer. State that the layer syncs should come from the layer, not adb.

Diff two connected phones:

```bash
for s in A B; do adb -s $SER_$s shell pm list packages -3 -i </dev/null \
  | sed 's/package://; s/ *installer=/ /' | LC_ALL=C sort > $s.pkgs; done
cut -d' ' -f1 A.pkgs > a.n; cut -d' ' -f1 B.pkgs > b.n
LC_ALL=C comm -3 a.n b.n          # apps on only one phone (LC_ALL=C or comm/join choke)
# then compare versionName/versionCode of every non-Play app, and signers (see layer section)
```

## The layer (experimental, WIP)

This repo's layer syncs app state between the phones and woodear. It is still in
development: check `STATE.md` for what is verified before relying on it, and treat anything
marked `[~]` as possibly not working on real phones. Keep the classic adb/export path below as
the fallback.

What it covers (per `STATE.md`; verify): AntennaPod L (`dev.mandel.antennapod`: subscriptions,
positions, queue), Voice L (`dev.mandel.voice`: audiobook positions, bookmarks), Codes
(`dev.mandel.layer.totp`: TOTP accounts, sealed in its vault), Pass L (`dev.mandel.layer.pass`:
prototype, test vault only). DingDong and Nightstand are built here but don't sync yet.
These replace stock Aegis / AntennaPod / Voice / NewPipe on the current phones.

Adding a phone to the layer:

1. **Install layer-signed builds only**, one at a time with `adb install -r`, never uninstall:
   the layer app `dev.mandel.layer` first, then Codes, Pass L, AntennaPod L, Voice L, DingDong,
   Nightstand ([docs/signing.md](../../docs/signing.md)). Build commands are in `STATE.md`.
   Check `adb shell dumpsys package <pkg> | grep signatures=` shows `version:3` and the
   layer signer. Once an app is on the layer key, a debug-signed build can't be installed over
   it: `INSTALL_FAILED_UPDATE_INCOMPATIBLE` means stop, don't uninstall (that loses its data
   and Keystore keys).
2. **Join**: `layer invite` on woodear gives a `layer://join` link; open it on the phone.
   Roster changes need woodear reachable. Confirm the phone appears in the layer app's
   devices list and that a `test.ping` written on one device shows up on the others.
3. **Vault apps** (Codes, Pass L): the new phone requests access; an existing member
   approves (phone or `layer codes approve` / `layer pass approve` on woodear). See
   [docs/codes-vault.md](../../docs/codes-vault.md).
4. Then open each synced app and check its data arrived instead of copying anything.

Not yet verified on the phones as of 2026-12-17: Bluetooth phone-to-phone sync, sync over
Tailscale away from home, the Codes vault migration, AntennaPod L / Voice L sync. If one of
these fails, fall back to the per-app export/import below and note the failure in `STATE.md`.

woodear's `layer` CLI may be behind a YubiKey (`device.keyguard`): commands prompt for the
FIDO2 PIN and a touch. That is the owner's job — don't feed it a PIN.

## Strategy for a replacement — what transfers by itself vs what you must do

Google's phone-to-phone setup transfer handles: **Play Store apps** (and often their data via
Android backup), **settings**, and **all of shared storage EXCEPT hidden dotfiles**. Verified
misses in 2026: `Documents/Obsidian/.obsidian/` (real loss — copy manually), `.thumbnails`,
`.stfolder` syncthing markers (junk). Verify with file-list diffs, don't assume:

```bash
adb -s OLD shell 'find /sdcard/DIR -type f' | LC_ALL=C sort -u > old.s
adb -s NEW shell 'find /sdcard/DIR -type f' | LC_ALL=C sort -u > new.s
comm -23 old.s new.s   # missing on new
```

What adb must cover: **non-Play APKs**, **app private state** (layer sync, in-app exports,
`run-as` for debuggable builds), **permissions/appops**, **keys**.

## Wireless adb pairing

- Phone: Developer options → Wireless debugging → "Pair device with pairing code".
- The pairing port + code only live while that dialog is ON SCREEN, and rotate each time it
  opens. Get code + port from the owner, `adb pair IP:PAIRPORT CODE` immediately, then
  `adb connect IP:CONNECTPORT` (connect port is on the main wireless-debugging page).
- `adb mdns services` lists phones with Wireless debugging on, with their connect
  IP:port — useful to find a phone, but connecting fails until this computer is paired.
- "protocol fault (couldn't read status message)" during pair = the dialog closed; ask again.
- With two phones attached, use `adb -s SERIAL` (or `ANDROID_SERIAL`) everywhere.
- Re-pairing weeks later works; only the ports/code are fresh each time.

## Catalog & pull (old phone)

```bash
adb shell pm list packages -3 -i | sort        # installer=com.android.vending → Play (skip)
# installer null/packageinstaller/Files = sideloaded; org.fdroid.fdroid = F-Droid
# org.chromium.webapk.* = installed web apps: do NOT pull; get their URLs and reinstall from Chrome:
#   adb shell dumpsys package PKG | grep -A2 Schemes      (shows the site authority), or
#   uvx --from androguard androguard axml base.apk | grep -oE 'startUrl" android:value="[^"]*"'
adb shell pm path PKG   # then adb pull each apk (check for splits; install-multiple if >1)
```

**adb-in-loop gotcha**: `adb shell` eats the loop's stdin — every adb call inside a
`while read` loop needs `</dev/null`, or use a `for` loop, or only the first iteration runs.

App private data without root: `adb backup` is dead on modern Android. **Debuggable builds**
(including this repo's apps) allow `run-as`:

```bash
adb exec-out "run-as PKG tar cf - --exclude=./cache --exclude=./code_cache -C /data/data/PKG ." > PKG-data.tar
# restore: install same APK, launch once, force-stop, then push + run-as tar xf (restore-to-new-phone.sh)
```

For layer apps prefer layer sync over run-as copies: a copied data dir carries the old
phone's local layer state. Never copy the layer app's own data (its device key is in the
Android Keystore and doesn't move). Release builds: private data is not transferable — say so.

## UI automation toolbox (driving in-app exports/imports)

`ui.py` (uiautomator dump → "(x,y) class text=... id=... CLICK" lines), `vh.py` (fallback
parser for `dumpsys activity` view hierarchy with absolute-coordinate math).

- `uiautomator dump` FAILS with "could not get idle state" on screens with constant animation
  (e.g. TOTP countdown bars). Fallback: `adb shell dumpsys -t 30 activity PKG/.FullActivityName`
  contains "View Hierarchy" with per-node RELATIVE coords — vh.py accumulates parent offsets.
  No text, but resource-ids are usually enough. Plain `dumpsys activity top` times out — target
  the component.
- **Stale-dump gotcha**: `rm -f /sdcard/uidump.xml` before dumping; a failed dump + cat
  silently serves the previous screen. (ui.py handles this, prints DUMP_FAILED.)
- FLAG_SECURE blanks `screencap` but does NOT block uiautomator/dumpsys hierarchy dumps.
- Opening a popup menu can make uiautomator succeed where the base screen failed.
- **Gesture nav**: a swipe from the left edge is BACK, not "open drawer". Temporarily
  `adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton`
  (check: `cmd overlay list | grep navbar`; restore `...navbar.gestural` after).
- **Foldables**: coordinates depend on which screen is active. Check
  `dumpsys device_state | grep mCommittedState` (CLOSED / OPEN) and `wm size` before tapping,
  and ask the owner to keep the phone in one posture while automating. Re-dump after any fold.
- `input text`: `%s` for spaces. Watch for keyboard AUTOCORRECT mutating input — re-dump and
  fix with `input keyevent 123` (END) + `67` (DEL).
- Verify state after every tap (`dumpsys window | grep mCurrentFocus` + a dump). No blind chains.
- Biometric prompts / password fields / YubiKey PINs are the owner's job: trigger the prompt,
  then wait for "done". Never have a password sent through chat.
- Keep screen awake: `settings put system screen_off_timeout 600000` (save + restore old value).
- Launch: `am start -n PKG/.Activity` for exported activities; otherwise
  `monkey -p PKG -c android.intent.category.LAUNCHER 1`.

## Per-app state for apps outside the layer (check what's installed this time)

- **Aegis** (if still used): vault may arrive via Android backup. Fallback: Settings → Import &
  export → Export (encrypted JSON). Blocks screenshots; main screen breaks uiautomator (vh.py).
  Codes can import Aegis exports.
- **AntennaPod (stock)**: More → Settings → Backup & restore → Database export/import.
- **NewPipe**: drawer → Settings → Backup and restore → Export/Import database (.zip; import
  settings too).
- **Android Password Store (dev.msfjarvis.aps)** + **OpenKeychain**: see key section.
- **Voice (stock, de.ph1b.audiobook)**: positions DB rides Google's transfer — re-add the SAME
  folder roots (same modes as the old phone) and positions re-link by path. `voice_scan.py`
  enumerates the library (remaining time + % per book, by section) for a before/after diff.
- **Syncthing-Fork**: not really used — skip. **Obtainium**: check it tracks anything first.
- SAF file pickers: save defaults to Downloads; open → "Show roots" → Downloads; search may be
  scoped to Recent and miss adb-pushed files — browse instead.

## App state that already transferred — check BEFORE reconstructing

Google's transfer moves more app data than expected (Aegis's vault and Voice's position DB
both arrived in 2026). A transferred DB only re-links when files sit at their ORIGINAL paths
(Voice showed every book "Not started" against a staged copy, all positions against the
original path).

- Configure apps against the same paths first and see what re-links. Don't stage copies.
- Transferred state is a snapshot from transfer day: diff against the old phone's live values
  and patch only the drift. Land playback positions slightly EARLY, never late.
- Mute media while driving players: `cmd media_session volume --stream 3 --set 0` (0..25).

## Installing on the new phone

`restore-to-new-phone.sh NEW STAGING_DIR` installs `apks/*`, pushes export files, restores
run-as tars. For layer apps use the signed install order in the layer section instead.

- **Play Protect** may block an install with a dialog that HANGS `adb install` — read it
  (uiautomator), tap through. "Unsafe app blocked" + "Got it" = declined.
- **Installer attribution**: plain adb install → installer=shell, which breaks F-Droid's silent
  updates. Fix: `adb push a.apk /data/local/tmp/x.apk && adb shell pm install -r -i org.fdroid.fdroid /data/local/tmp/x.apk`.
- **Permissions**: `perm-transfer.sh OLD NEW pkgs.txt` copies granted runtime permissions,
  "allow" appops and battery exemptions.

## Keys: per-phone OpenPGP keys for pass

**Rule: a phone's secret key never leaves the phone.** No OpenKeychain "Backup key", no
`.sec.pgp` files off the device, no backup codes stored anywhere. A lost phone is handled by
re-keying, not by restoring a backup. (An earlier version of this playbook pushed encrypted
secret-key backups to the pass remote; the keys were rotated and the history cleared.)

Scheme: one key per phone, RSA-4096 throughout (OpenKeychain can't do P-384; its P-521 fails
in GnuPG; P-256/Curve25519 avoided after a Dec 2026 advisory): primary sign+certify, an
encrypt subkey, an authentication subkey (Password Store's SSH login to the pass remote).
Never publish to keyservers. Naming pattern, current recipients and the remote are in NOTES.md.
pass `.gpg-id` lists the desktop key, the YubiKeys, and each phone key **by fingerprint**.

The layer's Pass/Codes vaults are a possible future replacement (prototype, test vault only).
Until `STATE.md` says otherwise, pass + OpenKeychain is what holds real passwords.

1. **Create the key on the phone**: OpenKeychain ⋮ → Manage my keys → CREATE MY KEY → name,
   email → (Publish on keyservers UNCHECKED) → ⋮ Change key configuration: primary → RSA 4096,
   Sign; tap the Curve25519 encrypt subkey (tapping an unsaved subkey removes it); Add Subkey →
   RSA 4096 Encrypt; Add Subkey → RSA 4096 Authentication → SAVE → CREATE KEY (~1 min).
2. **Public key to woodear without touching the secret**: key → "Share key via clipboard" →
   paste into a text field another app exposes to uiautomator (e.g. Codes' search box) → read
   the armored block from a dump (OpenKeychain hides its own text fields) → clear the field.
   Check in a temp GNUPGHOME: `--list-secret-keys` empty, 3 RSA-4096 parts; then import to the
   real keyring, ownertrust `FPR:6:`.
3. **Each phone imports the other phones' public keys** (push .asc to Download → OpenKeychain
   FAB → Import from File; decline its media permission prompt). Delete the pushed file after.
4. **Re-encrypt on woodear** (YubiKey in; cache PIN with one test decrypt): `pass init <all
   recipients from NOTES.md>`, then check every entry's recipients with `gpg --list-packets`
   (expect exactly one encryption subkey per recipient). Update `.public-keys/`, push.
5. **SSH**: `gpg --export-ssh-key <phone FPR>` on woodear → the owner adds it at the pass
   remote's SSH settings and removes any retired phone's key.
6. **Phone Password Store**: Settings → Clear remembered OpenKeychain SSH Key ID → Delete
   repository → Clone remote repo (auth OPENKEYCHAIN) → pick the new key → verify by opening
   the `testpass` entry.
7. **Retire an old key** on each phone: key → ⋮ Delete key → "Delete only" (never "Revoke and
   Upload"). Remove its public key elsewhere too.

## Wrap-up

- Replacement: keep the old phone ~1 week before wiping; confirm nothing is missing.
- **Shred transit files on woodear** (`shred -u`): pulled APKs, app-data tars, exports.
  Keep scripts, runbooks, inventories, public keys in use. Clear transit files from the
  phone's Download too.
- Record layer failures/successes in this repo's `STATE.md`; personal facts in NOTES.md.
- Restore anything changed on the phones: nav mode overlay, screen timeout, media volume.

## Staging convention

Work in `~/hobby/.agent-scratch/<task>/` (NOT /tmp — quota). Layout: `apks/PKG/*.apk`,
`app-data/` (`PKG-data.tar`, `exports/`), package lists, `TODO.md`, `MIGRATION.md`.
