# Layer

Personal encrypted sync, shared on-device/cloud AI, and a suite of Android apps built for one person's devices (phones and an always-on Linux desktop). There is no cloud service: every device keeps a full encrypted copy, changes are exchanged as signed encrypted segments over LAN, Tailscale, or Bluetooth, and state converges via last-writer-wins per field.

- **Cryptography:** age hybrid ML-KEM-768 + X25519 encryption; segments and requests signed with Ed25519 + ML-DSA-65. Vaults (Codes, Pass) add per-vault member keys, biometric-gated Android Keystore wrapping, and optional YubiKey FIDO2 `hmac-secret` protection on desktop.
- **Transport:** Authenticated HTTP over LAN/Tailscale and Bluetooth RFCOMM between phones.
- **Android platform:** Apps talk to Layer through an Android ContentProvider and shared client libraries (`android/client`, `android/design`, `android/vault`) for uniform sync, UI chrome, and on-device/cloud AI access.

## Apps

All Layer-integrated Android apps live under `android/` in the `dev.mandel.layer.*` namespace and are signed with the shared v3 Layer signing plugin ([docs/signing.md](docs/signing.md)). Two standalone utility apps live under `apps/`.

| App | Path | Package ID | Description |
|---|---|---|---|
| **Layer** | `android/app` | `dev.mandel.layer` | Sync daemon, ContentProvider, Keystore device key, shared `:inference` process (Gemma, Parakeet ASR, ZONOS3-Mini / Supertonic TTS), cloud model routing, Remote Agent Door, and `uid 2000` ADB helper |
| **Helm** | `android/helm` | `dev.mandel.layer.helm` | Personal AI agent with multi-profile WebView/CDP browser automation, off-screen virtual-display Android app control, live cellular voice calls, Linux sandbox, and scheduled routines |
| **Pods** | `android/pods` | `dev.mandel.layer.pods` | Podcast player with synced subscriptions/positions, on-device ad skipping (`adcut`), episode transcription & Q&A, Smart Cache, and manual paused Up Next queue |
| **Leaf** | `android/leaf` | `dev.mandel.layer.leaf` | DRM-free EPUB & PDF e-reader with OPDS catalogs, synced reading positions/bookmarks, margin AI notes, and edge-slide brightness control |
| **Scroll** | `android/scroll` | `dev.mandel.layer.scroll` | Feed & thread reader (Bluesky, X) with synced saves/positions and on-device/cloud image & thread explanations *(successor to `android/reed`, `dev.mandel.layer.reed`)* |
| **Codes** | `android/totp` | `dev.mandel.layer.totp` | TOTP 2FA authenticator backed by an encrypted Layer vault |
| **Pass** | `android/pass` | `dev.mandel.layer.pass` | Password manager with Android Autofill backed by an encrypted Layer vault |
| **Nightstand** | `apps/nightstand` | `com.jmandel.nightstand` | Standalone bedside screensaver that starts low-volume podcast playback when Bluetooth headphones connect |
| **DingDong** | `apps/dingdong` | `com.dingdong` | Standalone notification breakthrough alerts for urgent calls and messages while on silent |

## Repository Layout

| Path | What |
|---|---|
| `core/` | Go core: device roster, signed/encrypted segments, LWW merge, compaction checkpoints, HTTP peer sync, encrypted vaults (`core/vault`, `core/pass`, `core/codes`), YubiKey desktop keyguard (`core/keyguard`), Remote Agent Door (`core/agentdoor`), `layer` CLI, and `gomobile` bindings (`core/mobile`, `core/vaultmobile`) |
| `android/client` | Shared Android client library (`LayerClient`, `LayerSession`, AI/inference bridge) (`dev.mandel.layer.client`) |
| `android/design` | Shared Compose design system, tokens, scroll-away chrome, and motion language (`dev.mandel.layer.design`) |
| `android/vault` | Shared vault identity, biometric prompts, and device approval UI used by Codes & Pass (`dev.mandel.layer.vault`) |
| `android/adcut`, `android/adcut-media3` | Podcast ad-segment detection and Media3 playback skip integration (`dev.mandel.adcut.media3`) |
| `android/zonos3-jni` | Optional ARMv9 SME2 native JNI bridge for on-device ZONOS3-Mini TTS (built via `tools/build-zonos3-aar`) |
| `deploy/` | Desktop systemd units, sysusers config, and install/rollback scripts for the keyless `layer serve` relay and helpers ([docs/key-protection.md](docs/key-protection.md)) |
| `tools/` | Gradle signing plugin (`tools/layer-signing`), release APK builder (`build-release-apks`), ZONOS3 AAR builder, Helm inspection/eval tools (`helm-chats`, `helm-calls`, `helm-try`, `helm-eval`), E2E sync test, and battery audit helpers |
| `forks/` | Layer-enabled forks of upstream third-party apps (`antennapod`, `voice`); each retains its upstream license |
| `skills/` | Operational playbooks (`phone-transfer`, `helm-phone-dev`) |
| `docs/` | Architecture, UX/visual specifications, engineering handbook, and design proposals |

## Documentation

- **Architecture & Sync:** [DESIGN.md](DESIGN.md) · [docs/ADAPTERS.md](docs/ADAPTERS.md) · [STATE.md](STATE.md)
- **UX & Visual Language:** [docs/UX_MANIFESTO.md](docs/UX_MANIFESTO.md) · [docs/VISUAL_LANGUAGE.md](docs/VISUAL_LANGUAGE.md)
- **Engineering Handbook:** [docs/engineering/README.md](docs/engineering/README.md) — deep dives on on-device ASR, browser & virtual displays, cellular telephony audio, local neural TTS/voice cloning, the self-healing ADB helper, and isolation/verification
- **Security & Signing:** [docs/signing.md](docs/signing.md) · [docs/key-protection.md](docs/key-protection.md) · [docs/codes-vault.md](docs/codes-vault.md)
- **Helm Subsystems:** [docs/voice-calls.md](docs/voice-calls.md) · [docs/helm-navigation.md](docs/helm-navigation.md) · [docs/linux.md](docs/linux.md)

## Building & Verification

```bash
# Go core unit tests
(cd core && go test ./...)

# Rebuild Go gomobile AARs (android/app/libs/layercore.aar, android/vault/libs/vaultcore.aar)
./android/build-core.sh

# Run Android JVM unit tests (example across core modules)
(cd android && ./gradlew :app:testDebugUnitTest :helm:testDebugUnitTest :pods:testDebugUnitTest :leaf:testDebugUnitTest :scroll:testDebugUnitTest :pass:testDebugUnitTest :totp:testDebugUnitTest :design:testDebugUnitTest)

# Build a release APK (pass -Player.unsigned=true without local signing keys; default ABI is arm64-v8a)
(cd android && ./gradlew :leaf:assembleRelease -Pabi=arm64-v8a)
./android/leaf/verify-release.sh arm64-v8a
```

This is personal software built for one person's devices and published in case the ideas or code are useful.
