package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/access"
	"personal-layer/core/pass"
)

func testLayer(t *testing.T) *core.Layer {
	t.Helper()
	t.Setenv("LAYER_HOME", t.TempDir())
	t.Setenv("LAYER_PRINCIPAL", "")
	d, err := core.NewDevice("woodear-test")
	if err != nil {
		t.Fatal(err)
	}
	l, err := core.Create(d, core.DirStore{Root: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	return l
}

type testEnv struct {
	*passEnv
	out     *bytes.Buffer
	clipped string
}

func newTestEnv(t *testing.T) *testEnv {
	te := &testEnv{out: &bytes.Buffer{}}
	e := defaultPassEnv()
	e.ident = pass.TestIdentityFile(filepath.Join(t.TempDir(), "pass"))
	e.stderr = &bytes.Buffer{}
	e.stdout = te.out
	e.clip = func(v string) error { te.clipped = v; return nil }
	e.now = func() time.Time { return time.Unix(59, 0) }
	te.passEnv = e
	return te
}

func (te *testEnv) run(t *testing.T, l *core.Layer, stdin string, args ...string) string {
	t.Helper()
	te.out.Reset()
	te.stdin = strings.NewReader(stdin)
	if err := cmdPass(l, args, te.passEnv); err != nil {
		t.Fatalf("layer pass %v: %v", args, err)
	}
	return te.out.String()
}

func TestPassCLI(t *testing.T) {
	l := testLayer(t)
	desk := newTestEnv(t)
	if out := desk.run(t, l, "", "init", "--name", "desk"); !strings.Contains(out, "created the TEST vault") {
		t.Fatal(out)
	}
	desk.run(t, l, "pw-bank\nlogin: test-user\notpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8\n", "insert", "-m", "--url", "bank.example.com", "example/bank")
	desk.run(t, l, "pw-mail\n", "insert", "example/email")

	if out := desk.run(t, l, "", "show", "example/bank"); !strings.HasPrefix(out, "pw-bank\nlogin: test-user") {
		t.Fatalf("show: %q", out)
	}
	desk.run(t, l, "", "show", "-c2", "example/bank")
	if desk.clipped != "login: test-user" {
		t.Fatalf("clip line 2: %q", desk.clipped)
	}
	if out := desk.run(t, l, "", "otp", "example/bank"); strings.TrimSpace(out) != "94287082" {
		t.Fatalf("otp: %q", out)
	}
	if out := desk.run(t, l, "", "ls", "--flat"); out != "example/bank\nexample/email\n" {
		t.Fatalf("ls: %q", out)
	}
	if out := desk.run(t, l, "", "ls"); !strings.Contains(out, "└── example\n    └── bank") {
		t.Fatalf("tree: %q", out)
	}
	if out := desk.run(t, l, "", "find", "bank.example"); out != "example/bank\n" {
		t.Fatalf("find: %q", out)
	}
	out := desk.run(t, l, "", "generate", "-n", "example/bank", "16")
	pw := strings.TrimSpace(strings.SplitN(out, "\n", 2)[1])
	if len(pw) != 16 || strings.ContainsAny(pw, pass.Symbols) {
		t.Fatalf("generate: %q", out)
	}
	if out := desk.run(t, l, "", "show", "example/bank"); !strings.HasPrefix(out, pw+"\nlogin: test-user") {
		t.Fatalf("generate dropped other lines: %q", out)
	}

	// A phone asks; the desktop approves; the phone's identity opens the vault.
	phoneID, _ := pass.NewIdentity()
	rcpt, _ := pass.RecipientOf(phoneID)
	r := layerRecords{l}
	pass.Join(r, pass.Member{ID: "phone1", Name: "Pixel", Kind: "phone", Recipient: rcpt})
	if out := desk.run(t, l, "", "members"); !strings.Contains(out, "waiting:\n  "+pass.Fingerprint(rcpt)) {
		t.Fatalf("members: %q", out)
	}
	if out := desk.run(t, l, "y\n", "approve", "Pixel"); !strings.Contains(out, "should show the key code "+pass.Fingerprint(rcpt)) {
		t.Fatalf("approve: %q", out)
	}
	wraps := pass.LoadWraps(r)
	key, err := pass.IdentityUnlocker{MemberID: "phone1", Identity: phoneID}.Unlock(wraps, pass.CurrentVault(wraps))
	if err != nil {
		t.Fatal(err)
	}
	en, _ := pass.Find(r, "example/email")
	if b, _ := pass.Reveal(key, en); b.Password() != "pw-mail" {
		t.Fatal("phone can't read")
	}

	// Revoke rotates: the phone's old key no longer opens bodies.
	desk.run(t, l, "", "revoke", "-y", "phone1")
	en, _ = pass.Find(r, "example/email")
	if _, err := pass.Reveal(key, en); err == nil {
		t.Fatal("revoked phone still reads")
	}
	if out := desk.run(t, l, "", "show", "example/email"); out != "pw-mail\n" {
		t.Fatalf("desktop after rotate: %q", out)
	}

	desk.run(t, l, "", "rm", "example/email")
	if _, ok := pass.Find(r, "example/email"); ok {
		t.Fatal("rm")
	}
	desk.run(t, l, "", "samples")
	for _, e := range pass.LoadEntries(r) {
		if !e.Test {
			t.Fatalf("%s not marked test", e.Path)
		}
	}
	desk.run(t, l, "", "wipe")
	if len(pass.LoadEntries(r)) != 0 || len(pass.LoadWraps(r)) != 0 {
		t.Fatal("wipe")
	}
}

func TestPassSecondDesktopWaitsForApproval(t *testing.T) {
	l := testLayer(t)
	a, b := newTestEnv(t), newTestEnv(t)
	a.run(t, l, "", "init", "--name", "a")
	if out := b.run(t, l, "", "init", "--name", "b"); !strings.Contains(out, "asked for access") {
		t.Fatal(out)
	}
	b.stdin = strings.NewReader("x\n")
	if err := cmdPass(l, []string{"insert", "p"}, b.passEnv); !errors.Is(err, pass.ErrNoWrap) {
		t.Fatalf("unapproved desktop wrote: %v", err)
	}
	a.run(t, l, "", "approve", "-y", "b")
	b.run(t, l, "x\n", "insert", "p")
}

// Helpers on woodear run as LAYER_PRINCIPAL=helper:<name> and see only their
// namespaces and grants.
func TestCLIAccessForHelpers(t *testing.T) {
	l := testLayer(t)
	l.Set("totp.account", "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"GitHub"`), "secret": json.RawMessage(`"JBSWY3DP"`)})
	l.Set("pass.entry", "e1", map[string]json.RawMessage{"path": json.RawMessage(`"example/bank"`)})
	p, _ := loadPolicy()
	logos := guardedLayer{l: l, p: p, who: access.FetchLogos}
	rec, err := logos.get("totp.account", "a1")
	if err != nil || rec["secret"] != nil || string(rec["issuer"]) != `"GitHub"` {
		t.Fatalf("helper sees %v (%v)", rec, err)
	}
	if ids := logos.ids("pass.entry"); len(ids) != 0 {
		t.Fatalf("helper lists pass ids %v", ids)
	}
	if _, err := logos.get("pass.entry", "e1"); err == nil {
		t.Fatal("helper read pass.entry")
	}
	if err := logos.set("totp.logo", "github", map[string]json.RawMessage{"image": json.RawMessage(`"x"`)}); err != nil {
		t.Fatal(err)
	}
	if err := logos.set("totp.account", "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"x"`)}); err == nil {
		t.Fatal("helper wrote an account")
	}
	t.Setenv("LAYER_PRINCIPAL", access.FetchLogos)
	if err := cmdPass(l, []string{"ls"}, newTestEnv(t).passEnv); err == nil {
		t.Fatal("helper ran layer pass")
	}
	if err := cmdAccess(nil); err == nil {
		t.Fatal("helper managed access")
	}
}

// Woodear asks like a phone; a phone approves it; woodear then approves a
// second phone by its key code, after a y/N question.
func TestPassSymmetricApprovals(t *testing.T) {
	l := testLayer(t)
	r := layerRecords{l}
	desk := newTestEnv(t)

	// No vault yet: request refuses, pointing at init or a phone.
	desk.stdin = strings.NewReader("")
	if err := cmdPass(l, []string{"request"}, desk.passEnv); err == nil {
		t.Fatal("request without a vault")
	}
	if _, err := desk.ident.Member(); err == nil {
		t.Fatal("failed request created a desktop identity before a vault existed")
	}

	// A phone creates the vault.
	phoneID, _ := pass.NewIdentity()
	phoneRcpt, _ := pass.RecipientOf(phoneID)
	phone := pass.Member{ID: "phone1", Name: "Pixel", Kind: "phone", Recipient: phoneRcpt}
	phoneKey, err := pass.CreateVault(r, phone)
	if err != nil {
		t.Fatal(err)
	}

	out := desk.run(t, l, "", "request", "--name", "woodear")
	if !strings.Contains(out, pass.TestProtection) || !strings.Contains(out, "Key code: ") {
		t.Fatalf("request: %q", out)
	}
	deskMember, _ := desk.ident.Member()
	if out := desk.run(t, l, "", "pending"); !strings.Contains(out, pass.Fingerprint(deskMember.Recipient)+"  desktop  woodear") {
		t.Fatalf("pending: %q", out)
	}
	// What the phone sees: woodear pending, like any phone.
	waiting := pass.Pending(pass.LoadMembers(r), pass.LoadWraps(r), pass.VaultID(phoneKey))
	if len(waiting) != 1 || waiting[0].Kind != "desktop" {
		t.Fatalf("phone sees %v", waiting)
	}
	if err := pass.Approve(r, phoneKey, waiting[0], phone.ID); err != nil {
		t.Fatal(err)
	}
	desk.run(t, l, "", "samples")
	if s := desk.stderr.(*bytes.Buffer).String(); !strings.Contains(s, "vault opened with "+pass.TestProtection) {
		t.Fatalf("stderr: %q", s)
	}

	// A second phone asks; woodear declines once, then approves by code.
	foldID, _ := pass.NewIdentity()
	foldRcpt, _ := pass.RecipientOf(foldID)
	pass.Join(r, pass.Member{ID: "fold1", Name: "Fold", Kind: "phone", Recipient: foldRcpt})
	code := pass.Fingerprint(foldRcpt)
	if out := desk.run(t, l, "n\n", "approve", code[:9]); !strings.Contains(out, "not allowed") {
		t.Fatalf("decline: %q", out)
	}
	desk.run(t, l, "y\n", "approve", strings.ToLower(strings.ReplaceAll(code, "-", "")))
	wraps := pass.LoadWraps(r)
	if _, err := (pass.IdentityUnlocker{MemberID: "fold1", Identity: foldID}).Unlock(wraps, pass.CurrentVault(wraps)); err != nil {
		t.Fatal("fold not approved:", err)
	}
	if out := desk.run(t, l, "", "members"); !strings.Contains(out, "woodear  (this desktop)") || !strings.Contains(out, "Fold") {
		t.Fatalf("members: %q", out)
	}
	if out := desk.run(t, l, "\n", "revoke", "Fold"); !strings.Contains(out, "not removed") {
		t.Fatalf("revoke without yes: %q", out)
	}
	desk.run(t, l, "y\n", "revoke", "Fold")
	for _, m := range pass.LoadMembers(r) {
		if m.ID == "fold1" && !m.Removed {
			t.Fatal("revoked member not marked removed")
		}
	}
	if out := desk.run(t, l, "", "pending"); strings.Contains(out, "Fold") {
		t.Fatalf("removed device listed as waiting: %q", out)
	}
	if out := desk.run(t, l, "", "members"); strings.Contains(out, "Fold") {
		t.Fatalf("revoked still listed: %q", out)
	}
}
