# App signing

Every app in this repo is signed with one key, the **layer key**. The layer
app's provider is guarded by the signature permission `dev.mandel.layer.ACCESS`,
so a client app gets in only when its signer matches the layer app's.

Until December 2026 everything was signed with woodear's `~/.android/debug.keystore`.
The layer key replaced it through APK Signature Scheme v3 key rotation: each
APK carries a **lineage**, a small signed record saying "the debug key handed
over to the layer key". Installed apps accept the update in place (same
data, same Keystore keys), and the signature permission keeps working
between apps on either key.

## The key

`~/.config/layer-signing/` on woodear (dir 0700, files 0600):

| File | What |
|---|---|
| `layer-signing.p12` | PKCS12 keystore, alias `layer`: EC P-256 key, self-signed certificate `CN=Layer apps (dev.mandel), O=mandel.dev`, valid 100 years. Certificate SHA-256 `3f42049593419c133d39d5dd3fd63c39dff7322ff909a3093665a9e75ce86664`. |
| `password` | Random password of the keystore and key, one line. |
| `lineage.bin` | The rotation lineage: debug key (RSA 2048, SHA-256 `1847fe96…760011`) → layer key. |

`LAYER_SIGNING_DIR` overrides the directory.

### GitHub Releases key (separate from woodear)

GitHub Actions builds signed release APKs using a **separate, dedicated standalone EC P-256 key** stored strictly in GitHub Actions Secrets (`LAYER_SIGNING_KEYSTORE_B64` + `LAYER_SIGNING_PASSWORD`, with no `lineage.bin` — `lineage.bin` is optional in `dev.mandel.layer-signing` and `tools/sign-apk`):

- Certificate DN: `CN=Layer apps (GitHub Releases), O=mandel.dev`
- Certificate SHA-256: `8a0870415e56eaa455e730a6b9b0dcf64224e098a08151a9b83a6f53f8558ced`

Woodear-built APKs and GitHub-built release APKs intentionally use distinct signing keys so `woodear`'s local signing key never leaves the workstation.

**Threat model, plainly:** the password sits in a file next to the keystore,
so it is obfuscation, not protection. Anyone who can read
`~/.config/layer-signing` (your user, root, a process or agent running as you,
an unencrypted backup) can sign apps that the phones will accept as updates of
the layer apps and that get the layer's signature permission. It is a file so
that agents can build and sign unattended, without a YubiKey or a prompt. The
disk is encrypted at rest (LUKS); that is the only protection when woodear is
off.

The old debug key also stays trusted: the lineage grants it the capabilities
below, so an APK signed with `~/.android/debug.keystore` still gets
`dev.mandel.layer.ACCESS` from a layer app on the new key. It can no longer
*replace* an installed app that is already on the new key (no rollback
capability). See "Rotating again" for dropping its trust once every app has
moved.

### Why EC P-256

v3 rotation (Android 9, API 28) accepts RSA, EC and DSA keys; all our apps have
minSdk 28 or higher. P-256 gives about 128-bit security (like RSA 3072),
small, fast signatures, and every Android version that verifies v3 supports
it. RSA 4096 would add nothing we need.

### Lineage capabilities

The debug key (signer #1) was given, by `apksigner rotate`:

| Capability | Value | Effect |
|---|---|---|
| installed-data | true | an app installed with the debug key accepts an update signed with the layer key (keeps its data) |
| shared-uid | true | shared-uid style checks accept either key (no app uses sharedUserId today) |
| permission | true | signature permissions match across the keys, in both directions: a layer app on either key grants `dev.mandel.layer.ACCESS` to a client on either key |
| auth | true | account authenticators accept either key (unused today) |
| rollback | false | an APK signed with the debug key cannot replace an app that is already on the layer key |

Check: `apksigner lineage --in ~/.config/layer-signing/lineage.bin --print-certs`.

## How the builds sign

AGP can't sign with a lineage, so every app build applies the Gradle plugin
`dev.mandel.layer-signing` (an included build in `tools/layer-signing`). It
transforms AGP's final APK artifact: each variant gets a task
`layerSign<Variant>Apk` that re-signs the APK with the layer key and the
lineage (apksig, from AGP's own classpath). So `assembleDebug`,
`installDebug` and anything else that takes the APK get the re-signed file in
the usual place (`build/outputs/apk/...`).

- APKs are v3 only (no v1/v2): the layer key plus the lineage, rotation from
  API 28. v1/v2 can't carry a lineage and would have to be signed by the
  oldest key, so building would need the debug key. That is also why every
  app needs minSdk ≥ 28 (DingDong went from 26 to 28); the task fails if one
  is lower.
- If the key directory or a file in it is missing, the task fails and says
  what to restore. It never falls back to the debug key, and it empties its
  output first, so no stale APK is left behind.
- Wiring, the same in all five builds: `includeBuild(".../tools/layer-signing")`
  in `settings` `pluginManagement`, and `id("dev.mandel.layer-signing")` in each
  app module's `plugins` block:
  - `android/`: `:app` (Layer), `:totp` (Codes), `:pass` (Pass), `:pods` (Pods),
    `:helm` (Helm), `:scroll` (Scroll) and `:reed` (legacy Reed). Scroll is a separate
    package. Both apps can coexist and use the provider with the Layer signer.
    A matching signer does not transfer Reed's private files or authorize writes
    to its namespaces. Build each Scroll release with `-Pabi=arm64-v8a` or
    `-Pabi=x86_64`. Check `apksigner verify --verbose --print-certs` for v3 and
    the expected signer, then `zipalign -c -P 16 4` on the final APK.
    `:vault`, `:design` and `:client` are libraries.
  - `apps/dingdong`: `:app` (DingDong).
  - `apps/nightstand`: root project (Nightstand).
  - `forks/antennapod`: `:app` (in `app/build.gradle`'s `plugins`).
  - `forks/voice`: `:app`.
- AGP still signs the intermediate APK with whatever its signing config says
  (the debug key by default); only the re-signed output leaves the build.
- `tools/sign-apk in.apk out.apk` signs any APK the same way with `apksigner`,
  outside Gradle.

Check an APK: `apksigner verify --print-certs -v app.apk` (one signer, the
layer key, v3) and `apksigner lineage --in app.apk --print-certs` (two
signers). On a phone, `adb shell dumpsys package <pkg> | grep signatures=`
shows, for an app on the layer key:

    signatures=PackageSignatures{… version:3, signatures:[c07db934], past signatures:[f5ada221 flags: 17, c07db934 flags: 17]}

and for one still on the debug key `version:2, signatures:[f5ada221], past
signatures:[]`. The flags are hex: 0x17 = installed-data (1), shared-uid (2),
permission (4), auth (0x10); no rollback (8).

## Back up

These three files, together (the lineage is useless without the key, and the
key can't sign updates for the installed apps without the lineage):

    ~/.config/layer-signing/layer-signing.p12
    ~/.config/layer-signing/password
    ~/.config/layer-signing/lineage.bin

Only the layer key and the lineage are needed from now on;
`~/.android/debug.keystore` is not (the lineage already holds the debug key's
signature). Losing the layer key means no installed app can be updated again
without uninstalling it (and losing its data and Keystore keys).

A backup in `~/.password-store` would store each file base64-encoded, e.g.
`base64 -w0 layer-signing.p12 | pass insert -m layer/signing/layer-signing.p12`,
and the same for `password` and `lineage.bin`. (Not done yet; the owner
decides.)

## Restore on a new machine

    umask 077
    mkdir -p ~/.config/layer-signing && chmod 700 ~/.config/layer-signing
    # copy the three files in, e.g. from pass:
    #   pass show layer/signing/layer-signing.p12 | base64 -d > ~/.config/layer-signing/layer-signing.p12
    chmod 600 ~/.config/layer-signing/*
    apksigner lineage --in ~/.config/layer-signing/lineage.bin --print-certs | grep DN
    keytool -list -keystore ~/.config/layer-signing/layer-signing.p12 \
        -storepass:file ~/.config/layer-signing/password

The keytool fingerprint must be the SHA-256 above, and the lineage must end
with that certificate (the signing task checks this too).

## Rotating again

If the layer key leaks (or to drop the debug key's trust), rotate to a new key
with the same mechanism. Keep the current key until every installed app has
an update signed with the new one.

    D=~/.config/layer-signing; umask 077
    head -c 32 /dev/urandom | base64 | tr -d '/+=\n' > $D/password.new
    keytool -genkeypair -keystore $D/layer-signing.new.p12 -storetype PKCS12 \
        -storepass:file $D/password.new -alias layer -keyalg EC -groupname secp256r1 \
        -sigalg SHA256withECDSA -validity 36500 -dname "CN=Layer apps (dev.mandel) 2, O=mandel.dev"
    apksigner rotate --in $D/lineage.bin --out $D/lineage.new.bin \
        --old-signer --ks $D/layer-signing.p12 --ks-pass file:$D/password --ks-key-alias layer \
          --set-installed-data true --set-permission true --set-shared-uid true \
          --set-auth true --set-rollback false \
        --new-signer --ks $D/layer-signing.new.p12 --ks-pass file:$D/password.new --ks-key-alias layer
    # then move the .new files over the old names, rebuild and install every app.

After a leak, the leaked key keeps its capabilities in the lineage (the
platform trusts every ancestor). Reduce them: `apksigner lineage --in
lineage.bin --out lineage2.bin --signer --ks <leaked key> --set-permission false
--set-shared-uid false --set-auth false` (installed-data must stay true for
the update path; phones should take the reduced capabilities with the next
update of each app; not tried yet). The same command, run with
`~/.android/debug.keystore` as the signer, would drop the old debug key's
permission trust once every app is on the layer key. A leaked older key can't
replace an installed app on a newer key either way (no rollback capability).

## Rolling out (first time)

Install order on a phone, one app at a time with `adb install -r` (never
uninstall):

1. The layer app (`dev.mandel.layer`). Clients still on the debug key keep the
   permission (permission capability).
2. Then the clients in any order: Codes, Pass, AntennaPod L, Voice L,
   DingDong, Nightstand.

Each install must report `Success`; `INSTALL_FAILED_UPDATE_INCOMPATIBLE`
means the APK wasn't signed with the lineage (stop; don't uninstall). After
`dumpsys package <pkg>` shows `version:3, signatures:[c07db934]`, a
debug-signed build (e.g. from a branch older than this change) can no longer
be installed over that app: it fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
Rebase such a branch and rebuild.

## Verified on an emulator (2026-12-12)

API 37 x86_64 emulator, scratch layer served from woodear, debug-key builds
of Layer and Codes from main before this change, layer-key builds after it.

- Layer first: old Layer + old Codes with state (Layer device key, a
  `test.sig` record written through `E2eReceiver`, a Codes vault created and
  an account added through the provider). `adb install -r` the new Layer:
  `Success`; same `device.key.wrapped` and card (the card is re-derived
  through the Keystore-unwrapped key), old records readable, new ones
  writable; old-key Codes still `dev.mandel.layer.ACCESS: granted=true` and
  added an account through the new-key Layer, which reached the scratch
  layer. Then the new Codes: `Success`, vault still open without set-up
  (its Keystore identity survived), accounts present, another added.
- Codes first: the same from a clean start, new Codes over old Layer (adds an
  account through the old-key provider), then the new Layer.
- Debug-signed Layer over the layer-key Layer: refused
  (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), as intended.
- Fresh installs of new-key Pass, Layer and Codes: `Success`, permission
  granted, Layer creates its device key.
