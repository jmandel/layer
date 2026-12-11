# State

## Plan

1. **core** (Go): device keys, signed + encrypted segments, roster, merge,
   directory store; tests for merge, tamper, unknown signer, removed device.
2. **CLI + `layer serve` on woodear**: `layer init / set / get / ls / devices /
   add / remove / sync`; `serve` is the peer-sync endpoint over HTTP on the LAN
   and Tailscale addresses (systemd user service).
4. **layer app** (Android): gomobile AAR, Keystore-wrapped device key, IPC for
   forks, devices list, sync status. Initial sync peers: woodear (LAN or
   Tailscale, automatic) and the other phone over Bluetooth (nightly while
   charging + a button). No bucket/Wasabi for now.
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
- [x] 1b. peer sync — every device keeps a local copy; `Replicate` copies
  missing files both ways; applied segments tracked as a set so out-of-order
  arrival and gaps are fine; roster forks detected (`ErrRosterFork`). Tests:
  sync through woodear, relay phone→fold→woodear, out-of-order, roster fork.
- [ ] 2. CLI + serve on woodear
