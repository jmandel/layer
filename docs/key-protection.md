# Protecting woodear's keys

woodear's layer device key is an age ML-KEM-768 + X25519 identity plus
Ed25519 and ML-DSA-65 signing seeds. Whoever holds it can read every record
the devices share and forge changes as woodear. Its Pass and Codes vault
identities (age hybrid keys, one per vault) open the vault keys that seal
passwords and 2FA secrets. Before this change the device key sat in
`~/.local/share/layer/device.key` in plaintext, the vault identities in
`~/.local/share/layer/{pass,codes}/identity` (also plaintext, "test-grade"),
and the long-running `layer serve` held the device key in memory.

Now:

1. **The keys are wrapped at rest.** `~/.local/share/layer/device.keyguard`
   holds the device key sealed with AES-256-GCM under a random data key. The
   data key is wrapped once per enrolled YubiKey, under HKDF-SHA256 of that
   key's FIDO2 `hmac-secret` output, and optionally under a recovery code.
   The YubiKey computes the `hmac-secret` only after the PIN and a touch.
   The vault identities are sealed in the same file under keys derived from
   the same data key, each with its own salt, so **one PIN + touch per
   command opens the device key and the vault identity together**.
2. **The server has no key.** `layer serve` runs as the `layer` system user
   from `/var/lib/layer` (mode 0700). It relays the roster, segments and
   checkpoints for the phones and for woodear's own CLI, and never loads or
   receives a key.
3. **Keys are in memory only while a command runs.** Each `layer` command
   that needs the key:
   1. makes its own process non-dumpable and turns off core dumps;
   2. unwraps the key with a YubiKey (PIN + touch);
   3. works through the relay's signed HTTP API, which only moves encrypted
      files;
   4. wipes the key and exits.

   `PR_SET_DUMPABLE=0` and Yama `ptrace_scope=1` keep the owner's other
   processes from attaching to it. Root still can, while it runs.

Code: `core/keyguard` (file format, vault identities, FIDO2 via libfido2's
tools; `keyguardtest` is a fake authenticator), `core/http.go` (keyless
relay), `core/cmd/layer` (`key`, `unlock`, `helpers`, keyless `serve`),
`deploy/` (system unit, sysusers, helper user units, install and rollback
scripts). The Pass and Codes vaults themselves are `core/vault`.

Scratch homes and tests (anything without `device.keyguard`) keep the
plaintext `device.key` and the test-grade identity files; every command that
opens a vault with one prints "vault opened with test identity, not
YubiKey-protected".

## Threats

| Threat | Before | After |
|---|---|---|
| Disk stolen while powered off | LUKS already protects it | Same, plus the keyguard |
| Someone reads files on the running system, or a copy or backup of `~/.local/share/layer` or `/var/lib/layer` | `device.key` gives every past and future record; the identity files open every password and 2FA secret | `device.keyguard` is useless without an enrolled YubiKey and its PIN (or the recovery code). Store files are age-encrypted to member devices. Feedback reports in `/var/lib/layer/feedback` are E2E age-sealed to `~/.config/layer/feedback.key` (mode `0600`, no YubiKey required). |
| Code running as `jmandel` (not root) | Reads `device.key` and the identity files | Can't unwrap `device.keyguard` without a YubiKey. Can't read or change the relay's files (owned by `layer`, 0700). Can't attach to a running `layer` command. **Can** read `~/.config/layer/feedback.key` and talk to `/run/layer/agent-door.sock` to decrypt feedback reports (non-vault apps only) and post signed feedback replies. **See also** "Not protected". |
| The relay process is compromised (it faces the LAN and Tailscale) | It held the device key | It holds no device key and no feedback private key. The worst it can do is withhold, delete or garble files or feedback blobs; phones verify every KV file and every feedback reply signature, and reports/attachments stay age-sealed end-to-end. |
| A YubiKey is lost | n/a | The finder needs its PIN (8 tries, then it locks) and a copy of `device.keyguard`. Remove its slot anyway. |
| Root on woodear | Everything | Not protected. Root can read keys from a command's memory while it runs, swap the binary, or log the PIN. |
| Quantum computer, "harvest now, decrypt later" | Data: hybrid ML-KEM. Keys at rest: plaintext. | The keyguard is symmetric (AES-256-GCM, HKDF-SHA256 over a 256-bit `hmac-secret`). FIDO2's PIN protocol runs ECDH P-256 over USB, only inside woodear. The optional touch proofs use ECDSA P-256, which only proves a touch happened at that moment. |

## Not protected

- **Root.** It can read a key while a command holds it and can replace
  `/usr/local/bin/layer`.
- **Code running as `jmandel` while an unlock agent runs.** `layer unlock
  --for 10m` keeps a key-holding process alive for that time (`layer
  helpers` does the same for the length of its run). Any process of the
  owner's can ask it to read and write records, sync and compact; it carries
  the caller's `LAYER_PRINCIPAL`, but a process can leave that unset and act
  as the owner. The agent never adds or removes devices and never changes
  the keyguard. By default it holds no vault identity and doesn't run
  `pass`, `codes` or `trash`; those take their own PIN + touch.
- **The same, in a vault window.** `layer unlock --for 10m --vaults`
  (opt-in) also hands the agent woodear's Pass and Codes identities, so
  for that window any process of the owner's that leaves `LAYER_PRINCIPAL`
  unset can read every password and 2FA secret, and approve or revoke vault
  members, without a touch. The identities never leave the agent (it
  returns command output, not keys); they are wiped at expiry or `layer
  lock`. A helper principal is refused.
- **A trojaned shell.** Code running as `jmandel` can change `~/.bashrc` or
  `PATH` so the next `layer` you type is a fake that captures the
  `hmac-secret` or the keys when you enter the PIN and touch. The real
  binary is root-owned in `/usr/local/bin`; typing `/usr/local/bin/layer`
  sidesteps aliases and `PATH`, but the terminal still belongs to
  `jmandel`. Treat malware running as `jmandel` as a compromise of anything
  you unlock after it arrived.
- **Deleting the keyguard.** `jmandel` owns `device.keyguard`, so code
  running as `jmandel` can delete it. Keep a backup copy; it's safe to copy
  anywhere.
- **Old plaintext copies.** `layer key migrate` overwrites `device.key` and
  the identity files with random bytes and removes them. On ext4 and an SSD
  old blocks can survive, inside the LUKS volume. Backups or snapshots taken
  before the migration still hold them: delete them, or rotate (see
  "Recovery").
- **Feedback mailbox key (`~/.config/layer/feedback.key`).** Feedback reports
  and debug attachments (strictly limited to Layer, Pods, and Reed; vault apps
  Pass and Codes are blocked by Wall 5 allowlists on phone, relay, and CLI) are
  E2E age-sealed to `~/.config/layer/feedback.key` (mode `0600`, no YubiKey
  required) so local triage agents can read reports and post signed replies
  unattended. Any process running as `jmandel` or `root` on `woodear` can
  decrypt feedback reports and sign feedback replies; compromising it does not
  expose `device.keyguard` or any vault secrets.
- **What phones hold.** Each phone keeps its own keys in its Keystore; this
  change doesn't touch them.

## How it works

`device.keyguard` is JSON. Its public part: the device ID, the device's card
(so `layer card` needs no unlock), the relying party ID `layer.woodear`, each
slot's credential ID, public key and salt, and each vault identity's member
record (member ID, name, recipient). The secret part: the sealed device key,
each slot's wrapped data key, and each sealed vault identity.

- Slot KEK = `HKDF-SHA256(hmac-secret(salt), salt, "personal-layer/keyguard/v1\0kek\0<kind>\0<slot>")`.
  The AAD binds each slot to the device ID, slot ID and credential.
- Vault identity key = `HKDF-SHA256(data key, its salt, "personal-layer/keyguard/v1\0identity\0<vault>")`.
  The AAD binds the device, the vault name and the public member record, so
  an identity can't be moved to another vault or paired with another
  recipient. `layer codes request` / `layer pass request` create it inside
  the keyguard; `layer key migrate` moves an existing test-grade identity in
  (same member ID, so a phone's earlier approval still holds).
- The credentials are non-resident: nothing is stored on the YubiKey. They
  are made with `fido2-cred -M -h -v`.
- The `hmac-secret` is always read with the PIN (`fido2-assert -G -h -p -v`);
  a YubiKey returns a different `hmac-secret` without it.
- To find which enrolled key is plugged in, the CLI first asks each attached
  key silently (`-t up=false`, no touch, no PIN).
- The recovery code is 160 random bits shown as 8 groups of 4 characters;
  full entropy, so no slow KDF. It opens the vault identities too.

The relay checks every roster version (public keys only). It accepts
segments and checkpoints from known, non-removed authors without reading
them; that includes the checkpoint a phone writes after the Codes migration.
Only woodear's own device (`self` in `/var/lib/layer/config.json`) may delete
files: compaction uses that to prune what a checkpoint covers. Every keyed
command on woodear adopts new checkpoints (pruning the relay) and writes one
once 200 segments are uncovered; `layer compact` forces it. Until then the
relay just keeps files: weeks without an unlock cost only disk space and
slower phone syncs.

After an upload from another device the relay rewrites
`/run/layer/received`; the owner's `layer-helpers.path` unit then runs
`layer helpers --if-unlocked`, which runs the helpers only if a `layer
unlock` agent is running (a unit can't enter a PIN).

## Runbook

Run everything as `jmandel` in a terminal at woodear, with the YubiKeys at
hand. Only the scripts use sudo (they ask for it). Keep a second terminal on
`journalctl -fu layer-serve` from step 1 on.

What each step needs:

| Step | sudo | YubiKey PIN + touch |
|---|---|---|
| 0. checks | no | no (setting a missing FIDO2 PIN: the key's PIN prompt) |
| 1. deploy (`deploy/install-woodear.sh`) | yes | no |
| 2. `layer key migrate` | no | YubiKey 1: 3 times |
| 3. `layer key enroll` ×2 | no | 3 times each (1 with an enrolled key, 2 with the new one) |
| 4. verify | no | once per command |
| 5–6. Codes and Pass | no | once per `layer codes` / `layer pass` command |

The PIN is the YubiKey's **FIDO2 PIN** (not the OpenPGP PIN that `pass`
uses), typed at the `fido2-assert`/`fido2-cred` prompt; then touch the key
when it blinks.

### 0. Before you start

1. Merge the branch, then run the tests:

   ```sh
   cd ~/hobby/personal-layer/core && go test ./...
   ```

2. Every YubiKey needs a FIDO2 PIN. Plug in one key at a time:

   ```sh
   fido2-token -L                                          # shows /dev/hidrawN
   fido2-token -I /dev/hidrawN | grep -o 'clientPin[^,]*'  # want: clientPin (not clientPin: false / absent)
   fido2-token -S /dev/hidrawN                             # only if it has no PIN yet
   ```

3. Baseline, with the current setup (plaintext key, user service
   `layer-serve.service` from `~/.local/bin/layer` on port 7321, which is
   what the phones sync to now):

   ```sh
   systemctl --user status layer-serve      # active
   layer devices                            # both phones listed
   layer ls test.ping
   ```

   Open the Layer app on each phone and check it syncs.

### 1. Deploy the keyless relay

This doesn't touch the key. **It needs sudo.**

```sh
cd ~/hobby/personal-layer && deploy/install-woodear.sh
```

In order, it:

1. builds and installs a root-owned `/usr/local/bin/layer`;
2. stops and disables the user units `layer-serve.service`,
   `layer-helpers.path/.timer/.service` and deletes their links, and deletes
   `~/.local/bin/layer` and `~/.local/bin/layer-helpers`;
3. creates the `layer` system user (`/etc/sysusers.d/layer.conf`);
4. first time only: copies `~/.local/share/layer/store` to
   `/var/lib/layer/store` (owned by `layer`, 0700), writes
   `/var/lib/layer/config.json` (pinned and self = woodear's ID), and renames
   your copy to `~/.local/share/layer/store.pre-relay` (kept, not deleted);
5. installs and starts the system unit `layer-serve.service` on port 7321;
6. sets `server: http://127.0.0.1:7321` and `helpers_dir` in
   `~/.local/share/layer/config.json`;
7. links and enables the new `layer-helpers` user units.

**Phone sync during the cutover.** The old service stops before the store
is copied, so no phone upload lands in the old copy after it; the relay
starts on the same port with the same files. The phones see :7321 down for
those few seconds. They need no change: they talk to the same URL, the same
signed protocol and the same roster, and the relay was never a device of its
own. A push that fails in that window is retried (60 s later, or at the next
sync). Do this step while the phones are idle if you can.

Check:

```sh
hash -r; command -v layer                # /usr/local/bin/layer
systemctl status layer-serve             # active, User=layer
ls /var/lib/layer                        # Permission denied
layer status                             # plaintext device.key (not wrapped ...)
layer get test.ping woodear              # works, no touch yet (plaintext key, through the relay)
```

Then open the Layer app on each phone, let it sync, and check
`layer ls test.ping` shows each phone's record. If anything is wrong here,
go to "Rollback" (no key change to undo yet).

### 2. Wrap the key (YubiKey 1)

Plug in **YubiKey 1** only:

```sh
layer key migrate --label "yubikey 1" --recovery-code
```

Enter the PIN and touch the key three times: to make the credential, to read
its `hmac-secret`, and to check that the new `device.keyguard` opens (and
holds the same key, and any vault identity it moved in). Only after that
check passes does it overwrite and delete, in this order:

- `~/.local/share/layer/device.key`;
- `~/.local/share/layer/codes/identity` and `codes/member.json`, and
  `pass/identity` and `pass/member.json`, if you had already run `layer
  codes request` or `layer pass request` with the test-grade files (the
  identity is now inside `device.keyguard`, same member, so phones'
  approvals still hold).

If the check fails, nothing is deleted and `device.keyguard` isn't written.
Write the recovery code down now; it's shown only once. Keep it offline,
away from the YubiKeys. Leave out `--recovery-code` if you don't want one
(`layer key recovery-code` adds one later).

### 3. Enroll YubiKeys 2 and 3

```sh
layer key enroll --label "yubikey 2"
```

It unlocks with YubiKey 1 first (PIN + touch). When it says "Insert the new
security key", plug in YubiKey 2 (YubiKey 1 can stay in; the CLI picks the
key that isn't enrolled), then PIN + touch twice. Same for YubiKey 3:

```sh
layer key enroll --label "yubikey 3"
```

### 4. Verify

```sh
layer key list                # 3 fido2 slots + recovery
ls ~/.local/share/layer       # access.json? config.json device.keyguard helpers? store.pre-relay: no device.key
layer get test.ping woodear   # PIN + touch; repeat once with each YubiKey alone
layer status                  # locked: each command unlocks with a security key
```

Then:

- copy `~/.local/share/layer/device.keyguard` to wherever you keep backups
  (safe to copy; useless without a YubiKey or the recovery code);
- delete backups and snapshots from before step 2 that hold `device.key` or
  the identity files;
- after a day of phones syncing through the relay, delete
  `~/.local/share/layer/store.pre-relay` and the old
  `~/.local/share/layer/received`.

### 5. Join the Codes vault

Codes on a phone must already have its vault (codes-vault.md, "Migration").

```sh
layer codes request --name woodear    # PIN + touch; prints "this desktop: woodear,
                                      # YubiKey-protected identity (device.keyguard ...)" and "Key code: XXXX-XXXX-XXXX"
```

The request goes straight to the relay; there's no `layer sync` to run on
woodear (its copy *is* the relay). On a phone with access, open Codes,
unlocked, and leave it on screen ~15 s: it shows *Allow woodear to open the
vault?* with the same key code. Compare, then Allow. Then on woodear:

```sh
layer codes members                   # PIN + touch; "woodear  (this desktop)"
layer codes otp <issuer>              # PIN + touch; stderr says "vault opened with YubiKey-protected identity"
```

If it says "test identity", `device.keyguard` is missing: stop and check
step 2.

### 6. Join the Pass vault

Pass is still the test-vault prototype (test data only). Same flow:

```sh
layer pass request --name woodear     # PIN + touch; prints the key code
#   Phone: Pass open, unlocked → "Allow woodear to open the vault?" + same code → Allow
layer pass members                    # woodear (this desktop)
layer pass show example/bank          # PIN + touch
```

### Day to day

- Each keyed command (`get`, `set`, `ls`, `del`, `devices`, `add`,
  `remove`, `sync`, `compact`, `pass`, `codes`, `trash`) takes a PIN and a
  touch. `card`, `invite`, `key list`, `status`, `lock` and `access` take
  neither.
- For a run of record commands: `layer unlock --for 10m`, then the
  commands, then `layer lock` (limit 12 h, default no agent). `pass`,
  `codes`, `trash`, `add`, `remove` and `key` still unlock themselves.
- For a run of vault commands too: `layer unlock --for 10m --vaults` (one
  PIN + touch). Until it ends, `layer pass ...`, `layer codes ...` and
  `layer trash` take no PIN or touch, and each prints one stderr line,
  `vault opened via unlock window (until 15:42)` (or `via unlock window
  (until 15:42); vault not opened` for `ls`, `members`, `trash`).
  `layer status` shows `vaults open until 15:42:07 (codes, pass)` or
  `vaults closed`; `layer lock` ends both and prints `locked; vaults
  closed`. A window opened without `--vaults` can't gain them: `layer lock`,
  then unlock again. `layer pass request` / `layer codes request` for a
  vault woodear hasn't joined still take their own PIN + touch (sealing a
  new identity needs the keyguard's data key, which the agent doesn't
  hold). `add`, `remove` and `key` always unlock themselves.
- **Helpers** (e.g. `fetch-logos`, new Codes logos): `layer helpers` (one
  PIN + touch) runs `tools/helpers/*` once, each as `helper:<name>` with
  only its grants (`layer access`). While a `layer unlock` agent runs, the
  units also run them ~20 s after a phone upload and hourly; while locked
  the units log "locked: helpers skipped" (`journalctl --user -u
  layer-helpers`).
- Compaction happens inside any keyed command once 200 segments are
  uncovered; `layer compact` forces it. After the Codes migration on a
  phone, any keyed command on woodear (e.g. `layer codes ls`) adopts the
  phone's checkpoint and prunes the older segments from the relay.
- `tools/e2e-sync` polls `layer get`: run `layer unlock --for 5m` first.
- Optional touch policy for reads through an agent, in
  `~/.local/share/layer/config.json`:

  ```json
  "touch_for": {"some.collection": ["field"]},
  "touch_cache_seconds": 30
  ```

  A `get` through the agent that would show a listed field asks for a touch
  (no PIN) in a terminal; without a terminal (helpers) the field is left
  out. An empty list guards every field. Without an agent it changes
  nothing.

### Recovery

- **One YubiKey lost.** `layer key list` to find its slot; `layer key remove
  <slot>` (unlocks with another key); `layer key enroll --label "yubikey 4"`.
- **All YubiKeys lost, with the recovery code.** `layer key enroll
  --recovery --label "yubikey new"` and type the code; `layer key remove`
  the lost keys' slots (`--recovery` again if needed); `layer key
  recovery-code` to replace the used code. The vault identities come along.
- **All YubiKeys lost and no recovery code.** woodear's keys are gone, by
  design. Give woodear a new device key:
  1. `mv ~/.local/share/layer/device.keyguard ~/.local/share/layer/device.keyguard.lost`
  2. `layer join --name woodear-2 --pinned <old woodear id> --peer http://127.0.0.1:7321`;
     it prints a card. Rerun `deploy/install-woodear.sh` to restore `server`
     and `helpers_dir` (sudo).
  3. Add that card from a phone (the core supports it, `Node.AddDevice`,
     but **the Layer app has no button for it yet**; see STATE.md).
  4. `sudo` edit `/var/lib/layer/config.json`: set `"self"` to the new ID;
     `sudo systemctl restart layer-serve`.
  5. `layer key migrate`, then enroll the other keys.
  6. From the phone, remove the old woodear ID; in Codes and Pass, *Remove…*
     the old woodear member (rotates the vault keys), then `layer codes
     request` / `layer pass request` again and Allow from the phone.

  The pinned ID stays the old woodear ID, which is right: it only anchors
  roster v1. The same steps rotate woodear's keys on purpose, e.g. if an old
  `device.key` copy may have leaked.

### Rollback

1. If the key is already wrapped: `layer key unwrap` (PIN + touch). It
   writes `device.key` again and the vault identities back to
   `~/.local/share/layer/{codes,pass}/` as test-grade files (same members),
   and keeps `device.keyguard`. Then move the keyguard aside so commands
   use the plaintext key:
   `mv ~/.local/share/layer/device.keyguard ~/.local/share/layer/device.keyguard.unwrapped`.
2. `deploy/rollback-woodear.sh` (sudo): stops and removes the system unit
   and disables the helper units, copies `/var/lib/layer/store` back to
   `~/.local/share/layer/store` (any existing one is renamed
   `store.before-rollback.<time>`), and drops `server` from the config.
   Phones see :7321 down until step 3 brings the user service back.
3. Restore the per-user setup from the main commit before this change:

   ```sh
   git checkout 870e82f4a4 -- deploy core && deploy/install-woodear.sh
   ```

4. When sure, delete `/var/lib/layer`, `/etc/sysusers.d/layer.conf`, the
   `layer` user and `/usr/local/bin/layer` (sudo).
