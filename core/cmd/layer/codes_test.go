package main

import (
	"bytes"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/codes"
	"personal-layer/core/pass"
	"personal-layer/core/vault"
)

func newCodesEnv(t *testing.T) *testEnv {
	te := newTestEnv(t)
	te.ident = vault.TestIdentityFile{Spec: codes.Spec, Dir: filepath.Join(t.TempDir(), "codes")}
	id := te.ident
	te.unlocker = func() vault.Unlocker { return id }
	return te
}

func (te *testEnv) codes(t *testing.T, l *core.Layer, stdin string, args ...string) string {
	t.Helper()
	te.out.Reset()
	te.stdin = strings.NewReader(stdin)
	if err := cmdCodes(l, args, te.passEnv); err != nil {
		t.Fatalf("layer codes %v: %v", args, err)
	}
	return te.out.String()
}

// A phone made the Codes vault and sealed the accounts; woodear asks, the
// phone allows it, woodear reads codes, then approves and revokes another
// phone. Membership of Pass's vault counts for nothing here.
func TestCodesCLI(t *testing.T) {
	l := testLayer(t)
	r := layerRecords{l}
	desk := newCodesEnv(t)

	if err := cmdCodes(l, []string{"request"}, desk.passEnv); err == nil || !strings.Contains(err.Error(), "set up Codes on a phone") {
		t.Fatalf("request without a vault: %v", err)
	}
	if _, err := desk.ident.Member(); err == nil {
		t.Fatal("failed request created a desktop identity before a vault existed")
	}
	if err := cmdCodes(l, []string{"init"}, desk.passEnv); err == nil {
		t.Fatal("codes init made a vault on the desktop")
	}

	phoneID, _ := vault.NewIdentity()
	rcpt, _ := vault.RecipientOf(phoneID)
	phone := vault.Member{ID: "phone1", Name: "Pixel", Kind: "phone", Recipient: rcpt}
	key, err := codes.Spec.CreateVault(r, phone)
	if err != nil {
		t.Fatal(err)
	}
	s, _ := codes.Spec.Seal(key, "a1", []byte("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"))
	l.Set(codes.Accounts, "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"Example"`), "label": json.RawMessage(`"me"`), "sealed": jsonString(s), "digits": json.RawMessage("8")})
	l.Set(codes.Accounts, "a2", map[string]json.RawMessage{"issuer": json.RawMessage(`"Legacy"`), "secret": json.RawMessage(`"JBSWY3DPEHPK3PXP"`)})

	// woodear is in Pass's vault: that gives it nothing in Codes'.
	pdesk := newTestEnv(t)
	pdesk.run(t, l, "", "init", "--name", "woodear")
	if err := cmdCodes(l, []string{"otp", "Example"}, desk.passEnv); err == nil {
		t.Fatal("opened Codes without a Codes identity")
	}

	if out := desk.codes(t, l, "", "ls"); out != "sealed    Example/me\nplaintext Legacy\n" {
		t.Fatalf("ls: %q", out)
	}
	out := desk.codes(t, l, "", "request", "--name", "woodear")
	if !strings.Contains(out, vault.TestProtection) || !strings.Contains(out, "Key code: ") || !strings.Contains(out, "Codes, unlocked") {
		t.Fatalf("request: %q", out)
	}
	if err := cmdCodes(l, []string{"otp", "Example"}, desk.passEnv); err == nil {
		t.Fatal("read a code before approval")
	}
	// The phone sees woodear waiting and allows it.
	waiting := vault.Pending(codes.Spec.LoadMembers(r), codes.Spec.LoadWraps(r), codes.Spec.VaultID(key))
	if len(waiting) != 1 || waiting[0].Kind != "desktop" {
		t.Fatalf("phone sees %v", waiting)
	}
	if err := codes.Spec.Approve(r, key, waiting[0], phone.ID); err != nil {
		t.Fatal(err)
	}
	if out := desk.codes(t, l, "", "otp", "example/me"); strings.TrimSpace(out) != "94287082" {
		t.Fatalf("otp: %q", out)
	}
	if s := desk.stderr.(*bytes.Buffer).String(); !strings.Contains(s, "vault opened with "+vault.TestProtection) {
		t.Fatalf("stderr: %q", s)
	}
	// Pass's vault didn't gain a Codes member, nor the other way round.
	if len(pass.LoadMembers(r)) != 1 || len(codes.Spec.LoadMembers(r)) != 2 {
		t.Fatal("members leaked between vaults")
	}

	// A second phone asks; woodear allows it by code, after y/N.
	foldID, _ := vault.NewIdentity()
	foldRcpt, _ := vault.RecipientOf(foldID)
	codes.Spec.Join(r, vault.Member{ID: "fold1", Name: "Fold", Kind: "phone", Recipient: foldRcpt})
	if out := desk.codes(t, l, "", "pending"); !strings.Contains(out, vault.Fingerprint(foldRcpt)+"  phone    Fold") {
		t.Fatalf("pending: %q", out)
	}
	if out := desk.codes(t, l, "y\n", "approve", vault.Fingerprint(foldRcpt)); !strings.Contains(out, "open the Codes vault?") {
		t.Fatalf("approve: %q", out)
	}
	wraps := codes.Spec.LoadWraps(r)
	foldKey, err := vault.IdentityUnlocker{Spec: codes.Spec, MemberID: "fold1", Identity: foldID}.Unlock(wraps, vault.CurrentVault(wraps))
	if err != nil {
		t.Fatal(err)
	}
	if out := desk.codes(t, l, "", "members"); !strings.Contains(out, "woodear  (this desktop)") || !strings.Contains(out, "Fold") {
		t.Fatalf("members: %q", out)
	}
	// Revoke rotates: the Fold's old key no longer opens; woodear still reads.
	desk.codes(t, l, "", "revoke", "-y", "Fold")
	a1, _ := codes.Find(codes.LoadAccounts(r), "Example")
	if _, err := codes.Secret(foldKey, a1); err == nil {
		t.Fatal("revoked phone still reads")
	}
	desk.now = func() time.Time { return time.Unix(59, 0) }
	if out := desk.codes(t, l, "", "otp", "Example"); strings.TrimSpace(out) != "94287082" {
		t.Fatalf("otp after rotate: %q", out)
	}
	// Legacy plaintext accounts still give a code (with a warning).
	desk.codes(t, l, "", "otp", "Legacy")
}

func jsonString(s string) json.RawMessage { b, _ := json.Marshal(s); return b }
