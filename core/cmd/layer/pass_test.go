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
	e.dir = filepath.Join(t.TempDir(), "pass")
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
	if out := desk.run(t, l, "", "members"); !strings.Contains(out, "asking for access:\n  phone1") {
		t.Fatalf("members: %q", out)
	}
	desk.run(t, l, "", "approve", "Pixel")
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
	desk.run(t, l, "", "revoke", "phone1")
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
	a.run(t, l, "", "approve", "b")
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
