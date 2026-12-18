# layer

Personal sync for app state across my own devices: phones and a desktop
("woodear") that is always on. There's no cloud service. Each device keeps a full
copy. Every change is a signed, encrypted segment that any device can relay.
Merging is last-writer-wins per field.

- Crypto: age hybrid ML-KEM-768 + X25519 recipients; segments signed with
  Ed25519 and ML-DSA-65.
- Transport: HTTP between devices on the LAN or Tailscale, with signed
  requests. Phone to phone over Bluetooth.
- Apps reach the layer through an Android content provider. A shared client
  library gives each app the same sync behaviour: sync while on screen, push
  shortly after a change, and reload when another device's change arrives.

## Layout

| Path | What |
|---|---|
| `core/` | Go: devices, roster, segments, merge, peer sync, access control, vaults (`core/vault`, used by `core/pass` and `core/codes`), desktop key protection (`core/keyguard`: device key and vault identities behind a YubiKey), `layer` CLI (incl. `layer pass`, `layer codes`), gomobile API |
| `android/app` | The Layer app: device key in the Android Keystore, sync scheduling, provider, Trash |
| `android/client` | Library every layer app links (`LayerClient`, `LayerSession`) |
| `android/totp` | Codes: TOTP app built on the layer (secrets in its own vault) |
| `android/vault` | What the apps with a vault share (Pass, Codes): identity, prompts, approval flow, access UI |
| `android/pass` | Pass: password manager prototype (test vault only) |
| `deploy/` | woodear: system unit for the keyless `layer serve` relay, user units for the helpers, install and rollback scripts ([docs/key-protection.md](docs/key-protection.md)) |
| `tools/` | Desktop helpers (e.g. logo fetching) and the end-to-end sync test |
| `forks/` | Forked third-party apps with layer support (each keeps its upstream license) |
| `skills/` | Agent skills, e.g. `skills/phone-transfer` (adb playbook for adding or replacing a phone, incl. joining it to the layer) |
| `apps/` | Our own apps that don't use the layer yet, kept here so they can grow into it: `apps/dingdong` (DingDong alerts) and `apps/nightstand` (Nightstand screensaver, which reads AntennaPod L's media browser) |

[DESIGN.md](DESIGN.md) covers the design; [docs/ADAPTERS.md](docs/ADAPTERS.md) explains how to add an app;
[docs/UX_MANIFESTO.md](docs/UX_MANIFESTO.md) is the UX bar every app's UI is reviewed against. [STATE.md](STATE.md) tracks what's
built and verified.

This is personal software. It's built for one person's devices, and it's
public in case the ideas are useful.
