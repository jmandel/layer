package keyguard_test

import (
	"bytes"
	"crypto/sha256"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core/keyguard"
	"personal-layer/core/keyguard/keyguardtest"
)

const rp = "layer.woodear"

func newVault(t *testing.T, a *keyguardtest.Fake, labels ...string) (*keyguard.File, []byte) {
	t.Helper()
	secret := []byte(`{"name":"woodear","age":"AGE-SECRET-KEY-PQ-1TEST"}`)
	f, dek, err := keyguard.Seal(rp, "dev1", []byte(`{"id":"dev1"}`), secret)
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range labels {
		if _, err := keyguard.EnrollFIDO2(f, dek, a, l); err != nil {
			t.Fatal(err)
		}
	}
	return f, secret
}

func TestUnlockWithEachEnrolledKey(t *testing.T) {
	a := keyguardtest.New()
	f, secret := newVault(t, a, "yk1", "yk2", "yk3")
	path := filepath.Join(t.TempDir(), "device.keyguard")
	if err := f.Save(path); err != nil {
		t.Fatal(err)
	}
	f, err := keyguard.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range []string{"yk1", "yk2", "yk3"} {
		a.Plug(l)
		got, _, slot, err := keyguard.UnlockFIDO2(f, a)
		if err != nil {
			t.Fatalf("%s: %v", l, err)
		}
		if !bytes.Equal(got, secret) || f.Slot(slot).Label != l {
			t.Fatalf("%s: wrong secret or slot %s", l, slot)
		}
	}
}

func TestWrongKeyFails(t *testing.T) {
	a := keyguardtest.New()
	f, _ := newVault(t, a, "yk1")
	// A key enrolled for another keyguard file (or another relying party) can't open it.
	newVault(t, a, "yk9")
	a.Plug("yk9")
	if _, _, _, err := keyguard.UnlockFIDO2(f, a); err == nil {
		t.Fatal("unlocked with no enrolled key attached")
	}
	// The right credential but a wrong hmac output (e.g. obtained without
	// the PIN, which yields a different secret) fails authentication.
	s := f.SlotsOf(keyguard.KindFIDO2)[0]
	if _, _, err := f.Open(s.ID, bytes.Repeat([]byte{7}, 32)); err == nil {
		t.Fatal("opened with a wrong hmac-secret")
	}
	// Tampering with the sealed secret or moving a slot is detected.
	a.Plug("yk1")
	f.Sealed[0] ^= 1
	if _, _, _, err := keyguard.UnlockFIDO2(f, a); err == nil || !strings.Contains(err.Error(), "tampered") {
		t.Fatalf("tampered keyguard file opened: %v", err)
	}
	f.Sealed[0] ^= 1
	f.Device = "dev2"
	if _, _, _, err := keyguard.UnlockFIDO2(f, a); err == nil {
		t.Fatal("slot accepted under another device ID")
	}
}

func TestRecoveryCodeAndSlotRemoval(t *testing.T) {
	a := keyguardtest.New()
	f, secret := newVault(t, a, "yk1", "yk2")
	a.Plug("yk1")
	_, dek, _, err := keyguard.UnlockFIDO2(f, a)
	if err != nil {
		t.Fatal(err)
	}
	code, err := keyguard.SetRecoveryCode(f, dek)
	if err != nil {
		t.Fatal(err)
	}
	got, _, err := keyguard.UnlockCode(f, strings.ToLower(strings.ReplaceAll(code, "-", " ")))
	if err != nil || !bytes.Equal(got, secret) {
		t.Fatalf("recovery code: %v", err)
	}
	if _, _, err := keyguard.UnlockCode(f, keyguard.NewRecoveryCode()); err == nil {
		t.Fatal("a different code opened the keyguard file")
	}
	// All keys lost: the code enrolls a replacement.
	_, dek, err = keyguard.UnlockCode(f, code)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := keyguard.EnrollFIDO2(f, dek, a, "yk-new"); err != nil {
		t.Fatal(err)
	}
	for _, s := range f.SlotsOf(keyguard.KindFIDO2) {
		if s.Label == "yk1" || s.Label == "yk2" {
			if err := f.RemoveSlot(s.ID); err != nil {
				t.Fatal(err)
			}
		}
	}
	last := f.SlotsOf(keyguard.KindFIDO2)
	if len(last) != 1 || f.RemoveSlot(last[0].ID) == nil {
		t.Fatal("removed the last security key")
	}
	a.Plug("yk1")
	if _, _, _, err := keyguard.UnlockFIDO2(f, a); err == nil {
		t.Fatal("removed key still unlocks")
	}
	a.Plug("yk-new")
	if _, _, _, err := keyguard.UnlockFIDO2(f, a); err != nil {
		t.Fatal(err)
	}
}

func TestPresenceProof(t *testing.T) {
	a := keyguardtest.New()
	f, _ := newVault(t, a, "yk1", "yk2")
	a.Plug("yk2")
	slots := f.SlotsOf(keyguard.KindFIDO2)
	creds := []keyguard.Cred{{ID: slots[0].CredID}, {ID: slots[1].CredID}}
	cdh := sha256.Sum256([]byte("challenge"))
	i, ad, sig, err := a.Presence(rp, creds, cdh[:])
	if err != nil {
		t.Fatal(err)
	}
	if err := keyguard.VerifyPresence(slots[i], rp, cdh[:], ad, sig, false); err != nil {
		t.Fatal(err)
	}
	other := sha256.Sum256([]byte("other"))
	if keyguard.VerifyPresence(slots[i], rp, other[:], ad, sig, false) == nil {
		t.Fatal("proof accepted for another challenge")
	}
	if keyguard.VerifyPresence(slots[1-i], rp, cdh[:], ad, sig, false) == nil {
		t.Fatal("proof accepted under another key")
	}
	if keyguard.VerifyPresence(slots[i], "evil.example", cdh[:], ad, sig, false) == nil {
		t.Fatal("proof accepted for another relying party")
	}
	if keyguard.VerifyPresence(slots[i], rp, cdh[:], ad, sig, true) == nil {
		t.Fatal("touch-only proof accepted where a PIN was required")
	}
}

// The real Authenticator parses libfido2's tools; here they're stand-in
// scripts that print what the man pages document.
func TestToolParsesFido2Output(t *testing.T) {
	dir := t.TempDir()
	script := func(name, body string) {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("#!/bin/sh\n"+body), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	hm := strings.Repeat("A", 43) + "=" // 32 zero bytes
	script("fido2-token", `echo "/dev/hidraw7: vendor=0x1050, product=0x0407 (Yubico YubiKey OTP+FIDO+CCID)"`)
	// Silent probe (-t up=false) succeeds only for credential "Y3JlZDI=" (cred2).
	script("fido2-assert", `in=$(cat)
case "$*" in
  *up=false*) [ -f "$0.notready" ] && { echo "fido2-assert: fido_dev_open /dev/hidraw7: FIDO_ERR_INTERNAL" >&2; exit 1; }
              echo "$in" | grep -q '^Y3JlZDI=$' && exit 0
              echo "fido2-assert: fido_dev_get_assert: FIDO_ERR_NO_CREDENTIALS" >&2; exit 1;;
esac
echo cdh; echo layer.woodear; echo WCVhdXRo; echo c2ln
case "$*" in *-h*) echo `+hm+`;; esac`)
	tool := keyguard.Tool{Dir: dir, Prompt: &bytes.Buffer{}, Wait: 100 * time.Millisecond}
	creds := []keyguard.Cred{{ID: []byte("cred1"), Salt: make([]byte, 32)}, {ID: []byte("cred2"), Salt: make([]byte, 32)}}
	i, out, err := tool.Secret(rp, creds)
	if err != nil || i != 1 || len(out) != 32 {
		t.Fatalf("Secret: i=%d len=%d err=%v", i, len(out), err)
	}
	i, ad, sig, err := tool.Presence(rp, creds, make([]byte, 32))
	if err != nil || i != 1 || string(sig) != "sig" || len(ad) == 0 {
		t.Fatalf("Presence: %v", err)
	}
	pemKey := "-----BEGIN PUBLIC KEY-----\nMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEGXmSOsyMZc4Y6cR2TtRP3ADtUE9dXjgDVtS9dn8bsq3TUH0zSqm0h9V8ncqkkyw3DRnCMO7CTvLyNvfYDapB2w==\n-----END PUBLIC KEY-----"
	script("fido2-cred", `cat >/dev/null
case "$*" in
  *-M*) echo cdh; echo layer.woodear; echo packed; echo YXV0aA==; echo bmV3Y3JlZA==; echo c2ln;;
  *-V*) echo bmV3Y3JlZA==; printf '%s\n' "`+pemKey+`";;
esac`)
	// A key that doesn't answer clearly (just plugged in, being unplugged)
	// is never taken for a new, unenrolled one.
	if err := os.WriteFile(filepath.Join(dir, "fido2-assert.notready"), nil, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := tool.Enroll(rp, "yk1", [][]byte{[]byte("cred1")}); err == nil {
		t.Fatal("enrolled a key that hadn't answered the probe")
	}
	os.Remove(filepath.Join(dir, "fido2-assert.notready"))
	id, pub, err := tool.Enroll(rp, "yk1", [][]byte{[]byte("cred2")})
	if err == nil {
		t.Fatal("enrolled on a device that already holds an enrolled credential")
	}
	id, pub, err = tool.Enroll(rp, "yk1", [][]byte{[]byte("cred1")})
	if err != nil || string(id) != "newcred" || !strings.Contains(pub, "BEGIN PUBLIC KEY") {
		t.Fatalf("Enroll: %q %v", id, err)
	}
}
