package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"personal-layer/core"
	"personal-layer/core/codes"
	"personal-layer/core/keyguard"
	"personal-layer/core/keyguard/keyguardtest"
	"personal-layer/core/pass"
	"personal-layer/core/vault"
)

// phoneSide is the phone's own copy, synced through the relay.
type phoneSide struct {
	t   *testing.T
	l   *core.Layer
	dev *core.Device
	url string
}

func (r *rig) phoneSide(t *testing.T) *phoneSide {
	local := core.DirStore{Root: t.TempDir()}
	peer, err := core.DialPeer(r.phone, r.relay)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := core.Replicate(local, peer); err != nil {
		t.Fatal(err)
	}
	l, err := core.Open(r.phone, local, r.pin)
	if err != nil {
		t.Fatal(err)
	}
	return &phoneSide{t: t, l: l, dev: r.phone, url: r.relay}
}

func (p *phoneSide) sync() {
	p.t.Helper()
	peer, err := core.DialPeer(p.dev, p.url)
	if err != nil {
		p.t.Fatal(err)
	}
	if _, err := p.l.SyncWith(peer); err != nil {
		p.t.Fatal(err)
	}
}

// approve lets every waiting member of spec's vault in, as an unlocked phone does.
func (p *phoneSide) approve(spec vault.Spec, key []byte) []vault.Member {
	p.sync()
	r := layerRecords{p.l}
	waiting := vault.Pending(spec.LoadMembers(r), spec.LoadWraps(r), spec.VaultID(key))
	for _, m := range waiting {
		if err := spec.Approve(r, key, m, "phone"); err != nil {
			p.t.Fatal(err)
		}
	}
	p.sync()
	return waiting
}

func newPhoneIdentity(t *testing.T) vault.Member {
	id, _ := vault.NewIdentity()
	rcpt, err := vault.RecipientOf(id)
	if err != nil {
		t.Fatal(err)
	}
	return vault.Member{ID: "phone1", Name: "Pixel", Kind: "phone", Recipient: rcpt}
}

var codeLine = regexp.MustCompile(`(?m)^\d{6}$`)

// woodear with a wrapped key joins the Codes and Pass vaults like a phone:
// `request` seals its identity into device.keyguard, a phone approves, and
// each later command opens the device key and the vault identity with one
// PIN + touch. No test-grade identity file is written.
func TestVaultsWithKeyguard(t *testing.T) {
	r := setup(t)
	phone := r.phoneSide(t)
	pr := layerRecords{phone.l}

	// The phone made the Codes vault and sealed an account.
	ckey, err := codes.Spec.CreateVault(pr, newPhoneIdentity(t))
	if err != nil {
		t.Fatal(err)
	}
	sealed, _ := codes.Spec.Seal(ckey, "a1", []byte("JBSWY3DPEHPK3PXP"))
	phone.l.Set(codes.Accounts, "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"Example"`), "label": json.RawMessage(`"me"`), "sealed": jsonString(sealed), "secret": json.RawMessage(`""`)})
	// And Pass's vault, with one entry.
	pkey, err := pass.Spec.CreateVault(pr, newPhoneIdentity(t))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pass.Put(pr, pkey, "example/bank", "", "pw-bank\n"); err != nil {
		t.Fatal(err)
	}
	phone.sync()

	r.fake.Plug("yk2")
	calls := r.fake.Calls
	out := runOK(t, "codes", "request", "--name", "woodear")
	if !strings.Contains(out, keyguard.Protection) || strings.Contains(out, vault.TestProtection) || !strings.Contains(out, "Key code: ") {
		t.Fatalf("codes request: %q", out)
	}
	if r.fake.Calls != calls+1 {
		t.Fatalf("codes request took %d touches", r.fake.Calls-calls)
	}
	out = runOK(t, "pass", "request", "--name", "woodear")
	if !strings.Contains(out, keyguard.Protection) {
		t.Fatalf("pass request: %q", out)
	}
	for _, d := range []string{"codes", "pass"} {
		if _, err := os.Stat(homeFile(d)); err == nil {
			t.Fatalf("a test-grade %s identity was written", d)
		}
	}
	if err := run("codes", []string{"otp", "Example"}, &bytes.Buffer{}); err == nil {
		t.Fatal("read a code before approval")
	}

	if w := phone.approve(codes.Spec, ckey); len(w) != 1 || w[0].Name != "woodear" || w[0].Kind != "desktop" {
		t.Fatalf("phone saw waiting %+v", w)
	}
	phone.approve(pass.Spec, pkey)

	r.fake.Plug("yk3")
	calls = r.fake.Calls
	if out := runOK(t, "codes", "otp", "Example"); !codeLine.MatchString(out) {
		t.Fatalf("codes otp: %q", out)
	}
	if r.fake.Calls != calls+1 {
		t.Fatalf("codes otp took %d touches (device key + vault identity should be one)", r.fake.Calls-calls)
	}
	if out := runOK(t, "pass", "show", "example/bank"); out != "pw-bank\n" {
		t.Fatalf("pass show: %q", out)
	}
	if out := runOK(t, "codes", "members"); !strings.Contains(out, "woodear  (this desktop)") {
		t.Fatalf("codes members: %q", out)
	}
	if out := runOK(t, "key", "list"); !strings.Contains(out, "codes vault identity: woodear") || !strings.Contains(out, "pass vault identity: woodear") {
		t.Fatalf("key list: %q", out)
	}

	// woodear approves a second phone with its keyguard identity.
	fold := newPhoneIdentity(t)
	fold.ID, fold.Name = "fold1", "Fold"
	phone.sync()
	codes.Spec.Join(pr, fold)
	phone.sync()
	runOK(t, "codes", "approve", "-y", "Fold")
	phone.sync()
	if !hasWrap(codes.Spec.LoadWraps(pr), "fold1") {
		t.Fatal("woodear's approval didn't reach the phone")
	}

	// No enrolled key: neither the layer nor the vault opens.
	r.fake.Plug("nobody")
	if err := run("codes", []string{"otp", "Example"}, &bytes.Buffer{}); err == nil {
		t.Fatal("codes otp without an enrolled key")
	}
}

func hasWrap(ws []vault.Wrap, member string) bool {
	for _, w := range ws {
		if w.Member == member {
			return true
		}
	}
	return false
}

// A woodear that already joined a vault with the test-grade file keeps its
// membership through `layer key migrate` (same member, identity moved into
// device.keyguard, file shredded), and `layer key unwrap` writes it back.
func TestMigrateMovesTestIdentity(t *testing.T) {
	h := t.TempDir()
	t.Setenv("LAYER_HOME", h)
	t.Setenv("XDG_RUNTIME_DIR", t.TempDir())
	t.Setenv("LAYER_AGENT", "")
	t.Setenv("LAYER_PRINCIPAL", "")
	fake := keyguardtest.New()
	authenticator = fake
	runOK(t, "init", "--name", "woodear")

	// Plaintext key: the test-grade identity, and it says so.
	l := openPlain(t)
	r := layerRecords{l}
	ckey, err := codes.Spec.CreateVault(r, newPhoneIdentity(t))
	if err != nil {
		t.Fatal(err)
	}
	sealed, _ := codes.Spec.Seal(ckey, "a1", []byte("JBSWY3DPEHPK3PXP"))
	l.Set(codes.Accounts, "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"Example"`), "sealed": jsonString(sealed)})
	if err := l.Flush(); err != nil {
		t.Fatal(err)
	}
	if out := runOK(t, "codes", "request", "--name", "woodear"); !strings.Contains(out, vault.TestProtection) {
		t.Fatalf("plaintext request: %q", out)
	}
	before, err := vault.TestIdentityFile{Spec: codes.Spec, Dir: filepath.Join(h, "codes")}.Member()
	if err != nil {
		t.Fatal(err)
	}
	l = openPlain(t)
	r = layerRecords{l}
	if err := codes.Spec.Approve(r, ckey, before, "phone1"); err != nil {
		t.Fatal(err)
	}
	l.Flush()
	if out := runOK(t, "codes", "otp", "Example"); !codeLine.MatchString(out) {
		t.Fatalf("otp with the test identity: %q", out)
	}

	out := runOK(t, "key", "migrate", "--label", "yk1")
	if !strings.Contains(out, "codes identity moved into device.keyguard") {
		t.Fatalf("migrate: %q", out)
	}
	for _, p := range []string{"device.key", "codes/identity", "codes/member.json", "codes"} {
		if exists(filepath.Join(h, p)) {
			t.Fatalf("%s left after migrate", p)
		}
	}
	calls := fake.Calls
	if out := runOK(t, "codes", "otp", "Example"); !codeLine.MatchString(out) || fake.Calls != calls+1 {
		t.Fatalf("otp after migrate: %q (%d touches)", out, fake.Calls-calls)
	}
	if out := runOK(t, "key", "list"); !strings.Contains(out, before.ID) {
		t.Fatalf("member id changed: %q", out)
	}

	out = runOK(t, "key", "unwrap")
	if !strings.Contains(out, "wrote the codes identity") {
		t.Fatalf("unwrap: %q", out)
	}
	after, err := vault.TestIdentityFile{Spec: codes.Spec, Dir: filepath.Join(h, "codes")}.Member()
	if err != nil || after != before {
		t.Fatalf("unwrapped identity %+v, was %+v (%v)", after, before, err)
	}
}

// openPlain opens the plaintext home's local copy directly (as a phone
// would write to it), for setting up vault records.
func openPlain(t *testing.T) *core.Layer {
	t.Helper()
	c, err := loadConfig()
	if err != nil {
		t.Fatal(err)
	}
	d, secret, err := loadPlainDevice()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { keyguard.Wipe(secret) })
	l, err := core.Open(d, core.DirStore{Root: homeFile("store")}, c.Pinned)
	if err != nil {
		t.Fatal(err)
	}
	return l
}
