package pass

import (
	"crypto/hmac"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"sort"
	"strings"
	"testing"
	"time"
)

// memRecords is an in-memory Records with tombstones dropped.
type memRecords map[string]map[string]map[string]json.RawMessage

func (m memRecords) IDs(coll string) []string {
	var ids []string
	for id := range m[coll] {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	return ids
}
func (m memRecords) Get(coll, id string) map[string]json.RawMessage { return m[coll][id] }
func (m memRecords) Set(coll, id string, f map[string]json.RawMessage) {
	if m[coll] == nil {
		m[coll] = map[string]map[string]json.RawMessage{}
	}
	if m[coll][id] == nil {
		m[coll][id] = map[string]json.RawMessage{}
	}
	for k, v := range f {
		m[coll][id][k] = v
	}
}
func (m memRecords) Delete(coll, id string) { delete(m[coll], id) }

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func member(t *testing.T, name, kind string) (Member, IdentityUnlocker) {
	t.Helper()
	id := must(NewIdentity())
	m := Member{ID: NewID(), Name: name, Kind: kind, Recipient: must(RecipientOf(id))}
	return m, IdentityUnlocker{MemberID: m.ID, Identity: id}
}

func TestSealOpen(t *testing.T) {
	k := NewVaultKey()
	s := must(Seal(k, "e1", []byte("hunter2\nlogin: me")))
	if !strings.HasPrefix(s, "pass1."+VaultID(k)+".") || SealedVault(s) != VaultID(k) {
		t.Fatalf("format %q", s)
	}
	if got := string(must(Open(k, "e1", s))); got != "hunter2\nlogin: me" {
		t.Fatal(got)
	}
	if _, err := Open(k, "e2", s); err == nil {
		t.Fatal("body moved to another entry opened")
	}
	if _, err := Open(NewVaultKey(), "e1", s); !errors.Is(err, ErrWrongVault) {
		t.Fatalf("other vault: %v", err)
	}
	tampered := s[:len(s)-2] + "AA"
	if _, err := Open(k, "e1", tampered); err == nil {
		t.Fatal("tampered body opened")
	}
}

func TestWrapUnwrap(t *testing.T) {
	k := NewVaultKey()
	id := must(NewIdentity())
	blob := must(WrapTo(must(RecipientOf(id)), k))
	if got := must(UnwrapWith(id, blob)); string(got) != string(k) {
		t.Fatal("unwrap differs")
	}
	if _, err := UnwrapWith(must(NewIdentity()), blob); err == nil {
		t.Fatal("other identity unwrapped")
	}
	if !strings.HasPrefix(must(RecipientOf(id)), "age1pq1") {
		t.Fatal("expected a post-quantum hybrid recipient")
	}
	if fp := Fingerprint(must(RecipientOf(id))); len(fp) != 14 || fp[4] != '-' {
		t.Fatalf("fingerprint %q", fp)
	}
}

// fakeKey stands in for a YubiKey: hmac-secret = HMAC(device secret, cred||salt).
type fakeKey struct {
	secret  []byte
	touches int
}

func (f *fakeKey) Enroll(rp string) ([]byte, error) { return []byte("cred-" + rp), nil }
func (f *fakeKey) Secret(rp string, cred, salt []byte) ([]byte, error) {
	f.touches++
	m := hmac.New(sha256.New, f.secret)
	m.Write(cred)
	m.Write(salt)
	return m.Sum(nil), nil
}

func TestMemberFlow(t *testing.T) {
	r := memRecords{}
	phone, phoneU := member(t, "Pixel", "phone")
	fold, foldU := member(t, "Fold", "phone")
	desk, deskU := member(t, "woodear", "desktop")

	key := must(CreateVault(r, phone))
	vault := VaultID(key)
	if _, err := CreateVault(r, fold); err == nil {
		t.Fatal("second vault created while one exists")
	}
	must(Put(r, key, "example/bank", "bank.example.com", "pw1\nlogin: test-user"))

	// Fold asks; it can't open anything until approved.
	Join(r, fold)
	Join(r, desk)
	wraps := LoadWraps(r)
	if p := Pending(LoadMembers(r), wraps, vault); len(p) != 2 {
		t.Fatalf("pending %v", p)
	}
	if _, err := foldU.Unlock(wraps, vault); !errors.Is(err, ErrNoWrap) {
		t.Fatalf("unapproved fold: %v", err)
	}
	// The unlocked phone approves both.
	for _, m := range Pending(LoadMembers(r), wraps, vault) {
		if err := Approve(r, must(phoneU.Unlock(LoadWraps(r), vault)), m, phone.ID); err != nil {
			t.Fatal(err)
		}
	}
	wraps = LoadWraps(r)
	if CurrentVault(wraps) != vault || len(Pending(LoadMembers(r), wraps, vault)) != 0 {
		t.Fatal("still pending")
	}
	for _, u := range []IdentityUnlocker{foldU, deskU} {
		k := must(u.Unlock(wraps, vault))
		e, _ := Find(r, "example/bank")
		if b := must(Reveal(k, e)); b.Password() != "pw1" || b.Username() != "test-user" {
			t.Fatalf("read %q", b)
		}
	}

	// A YubiKey wrap (fake authenticator).
	yk := &fakeKey{secret: []byte("device secret")}
	if err := EnrollYubiKey(r, key, yk, "YubiKey test"); err != nil {
		t.Fatal(err)
	}
	if got := must(FIDO2Unlocker{Key: yk}.Unlock(LoadWraps(r), vault)); string(got) != string(key) {
		t.Fatal("yubikey unwrap differs")
	}
	if _, err := (FIDO2Unlocker{Key: &fakeKey{secret: []byte("other")}}).Unlock(LoadWraps(r), vault); err == nil {
		t.Fatal("another authenticator unwrapped")
	}

	// Edit keeps the previous body.
	must(Put(r, key, "example/bank", "", "pw2\nlogin: test-user"))
	e, _ := Find(r, "example/bank")
	if string(must(Open(key, e.ID, e.Prev))) != "pw1\nlogin: test-user" || e.URL != "bank.example.com" {
		t.Fatal("prev / url not kept")
	}

	// Revoke the Fold and rotate: it can't open new bodies; others can.
	Revoke(r, fold.ID)
	newKey, dropped := must2(Rotate(r, key, phone.ID))
	if len(dropped) != 1 || dropped[0] != "YubiKey test" {
		t.Fatalf("dropped %v", dropped)
	}
	wraps = LoadWraps(r)
	nv := VaultID(newKey)
	if CurrentVault(wraps) != nv || len(wraps) != 2 {
		t.Fatalf("after rotate: %d wraps, vault %s", len(wraps), CurrentVault(wraps))
	}
	e, _ = Find(r, "example/bank")
	if _, err := Reveal(key, e); err == nil {
		t.Fatal("old key opens rotated body")
	}
	if b := must(Reveal(must(deskU.Unlock(wraps, nv)), e)); b.Password() != "pw2" {
		t.Fatal("desktop lost access")
	}
	if string(must(Open(newKey, e.ID, e.Prev))) != "pw1\nlogin: test-user" {
		t.Fatal("prev not re-sealed")
	}
	if _, err := foldU.Unlock(wraps, nv); err == nil {
		t.Fatal("revoked fold unlocked")
	}

	if n := Wipe(r); n != 1 || len(r.IDs(Wraps)) != 0 || len(r.IDs(Members)) != 0 {
		t.Fatal("wipe left records")
	}
}

func must2[A, B any](a A, b B, err error) (A, B) {
	if err != nil {
		panic(err)
	}
	return a, b
}

func TestCurrentVaultTieBreak(t *testing.T) {
	w := []Wrap{{Vault: "b", Created: 5}, {Vault: "a", Created: 9}, {Vault: "a", Created: 10}, {Vault: "c", Created: 1}}
	if v := CurrentVault(w); v != "a" {
		t.Fatal(v)
	}
	if v := CurrentVault(w[:2]); v != "b" {
		t.Fatal("tie should go to the oldest", v)
	}
}

func TestTOTP(t *testing.T) {
	// RFC 6238 appendix B, SHA1, 8 digits.
	u := "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8"
	for ts, want := range map[int64]string{59: "94287082", 1111111109: "07081804", 1234567890: "89005924", 2000000000: "69279037"} {
		code, _, err := TOTP(u, time.Unix(ts, 0))
		if err != nil || code != want {
			t.Errorf("t=%d: %s %v, want %s", ts, code, err, want)
		}
	}
	if c := HOTP(sha1.New, []byte("12345678901234567890"), 0, 6); c != "755224" {
		t.Fatal("RFC 4226 vector", c)
	}
	_, rem, _ := TOTP(u, time.Unix(65, 0))
	if rem != 25 {
		t.Fatal("remaining", rem)
	}
}

func TestBodyAndGenerate(t *testing.T) {
	b := Body("s3cret\r\nLogin: me\nurl: x\notpauth://totp/a?secret=GEZDGNBV")
	if b.Password() != "s3cret" || b.Username() != "me" || b.Line(3) != "url: x" || !strings.HasPrefix(b.OTPURL(), "otpauth://") {
		t.Fatal("parse")
	}
	for range 50 {
		p := must(Generate(12, Lower, Digits))
		if len(p) != 12 || !strings.ContainsAny(p, Digits) || strings.ContainsAny(p, Upper+Symbols) {
			t.Fatal(p)
		}
	}
	if _, err := Generate(2, Lower, Upper, Digits); err == nil {
		t.Fatal("too short accepted")
	}
	if !Matches("work/example-vpn", "vpn.example.com", "VPN work") || Matches("example/bank", "", "shop") {
		t.Fatal("search")
	}
}

func TestFido2ToolParsing(t *testing.T) {
	secret := make([]byte, 32)
	secret[0] = 7
	var calls []string
	tool := Fido2Tool{Device: "/dev/fake", Run: func(name string, args []string, stdin string) (string, error) {
		calls = append(calls, name+" "+strings.Join(args, " "))
		lines := strings.Split(strings.TrimSpace(stdin), "\n")
		switch name {
		case "fido2-cred":
			if len(lines) != 4 || lines[1] != RP {
				t.Fatalf("cred input %q", stdin)
			}
			return "cdh\nrp\nfmt\nauthdata\n" + base64.StdEncoding.EncodeToString([]byte("CRED")) + "\nsig\ncert\n", nil
		case "fido2-assert":
			if len(lines) != 4 || lines[2] != base64.StdEncoding.EncodeToString([]byte("CRED")) {
				t.Fatalf("assert input %q", stdin)
			}
			return "cdh\nrp\nauthdata\nsig\n" + base64.StdEncoding.EncodeToString(secret) + "\n", nil
		}
		return "", errors.New("unexpected")
	}}
	cred := must(tool.Enroll(RP))
	if string(cred) != "CRED" {
		t.Fatal(string(cred))
	}
	if s := must(tool.Secret(RP, cred, []byte("salt"))); s[0] != 7 {
		t.Fatal("secret")
	}
	if !strings.Contains(calls[1], "-G -h") || !strings.HasSuffix(calls[1], "/dev/fake") {
		t.Fatal(calls)
	}
}

func TestSamples(t *testing.T) {
	s := SampleEntries()
	if len(s) < 10 {
		t.Fatal("too few samples")
	}
	for _, e := range s {
		if !strings.Contains(e.Path, "example") {
			t.Errorf("sample %q isn't obviously fake", e.Path)
		}
	}
}
