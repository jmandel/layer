# State

## Plan

1. **core** (Go): device keys, signed + encrypted segments, roster, merge,
   directory store; tests for merge, tamper, unknown signer, removed device.
2. **CLI on woodear**: `layer init / put / get / sync / dump / device add`.
3. **SFTP store** to a folder on woodear over Tailscale.
4. **layer app** (Android): gomobile AAR, Keystore-wrapped device key, sync,
   IPC for forks, devices list.
5. **AntennaPod fork**: positions + subscriptions through the layer.
6. **Voice fork**: audiobook positions.
7. **TOTP**: fork of Aegis or a minimal client.
8. **Unlock UX**: YubiKey NFC `hmac-secret` on phone, FIDO2 on woodear.

## Status

- [x] 1. core — `core/` (Go 1.27, age v1.4.0 hybrid keys, stdlib crypto/mldsa).
  `go test ./core/...` covers: concurrent edits converge (LWW per field),
  delete then re-create, new device gets a snapshot, removed device can't read
  new segments and its later writes are rejected, store tamper / replay /
  outsider segments rejected, roster chain must start at the pinned device and
  each version be signed by a prior member.
  Known gaps: state is rebuilt by replaying every segment on Open (no local
  cache or compaction yet); a removal cutoff is the remover's last-seen seq, so
  sync before removing; no key wrapping at rest yet (Secret() is plaintext).
- [ ] 2. CLI on woodear
