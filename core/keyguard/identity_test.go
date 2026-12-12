package keyguard_test

import (
	"bytes"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"

	"personal-layer/core/keyguard"
	"personal-layer/core/keyguard/keyguardtest"
	"personal-layer/core/vault"
)

type records map[string]map[string]map[string]json.RawMessage

func (r records) IDs(coll string) []string {
	var ids []string
	for id := range r[coll] {
		ids = append(ids, id)
	}
	return ids
}
func (r records) Get(coll, id string) map[string]json.RawMessage { return r[coll][id] }
func (r records) Set(coll, id string, f map[string]json.RawMessage) {
	if r[coll] == nil {
		r[coll] = map[string]map[string]json.RawMessage{}
	}
	if r[coll][id] == nil {
		r[coll][id] = map[string]json.RawMessage{}
	}
	for k, v := range f {
		r[coll][id][k] = v
	}
}
func (r records) Delete(coll, id string) { delete(r[coll], id) }

var codesSpec = vault.Spec{Name: "codes", Prefix: "totp."}
var passSpec = vault.Spec{Name: "pass", Prefix: "pass.", Test: true}

// One FIDO2 unlock opens the device key and every vault identity; each
// identity has its own key and is bound to its vault and member record.
func TestVaultIdentityInKeyguard(t *testing.T) {
	a := keyguardtest.New()
	f, secret := newVault(t, a, "yk1", "yk2")
	path := filepath.Join(t.TempDir(), "device.keyguard")
	_, dek, _, err := keyguard.UnlockFIDO2(f, a)
	if err != nil {
		t.Fatal(err)
	}
	save := func() error { return f.Save(path) }
	codesID := keyguard.VaultIdentity{Spec: codesSpec, File: f, DEK: dek, Save: save}
	passID := keyguard.VaultIdentity{Spec: passSpec, File: f, DEK: dek, Save: save}
	var _ vault.DesktopIdentity = codesID
	if _, err := codesID.Member(); err == nil {
		t.Fatal("member before request")
	}
	cm, err := codesID.Create("woodear")
	if err != nil {
		t.Fatal(err)
	}
	if again, _ := codesID.Create("other"); again != cm {
		t.Fatalf("second Create made a new identity: %+v", again)
	}
	pm, err := passID.Create("woodear")
	if err != nil {
		t.Fatal(err)
	}
	if cm.Recipient == pm.Recipient || cm.Kind != "desktop" {
		t.Fatalf("identities: %+v %+v", cm, pm)
	}
	if !strings.Contains(codesID.Protection(), "YubiKey") {
		t.Fatal(codesID.Protection())
	}

	// A phone made the Codes vault and approves woodear.
	r := records{}
	phoneID, _ := vault.NewIdentity()
	prcpt, _ := vault.RecipientOf(phoneID)
	key, err := codesSpec.CreateVault(r, vault.Member{ID: "phone", Name: "Pixel", Kind: "phone", Recipient: prcpt})
	if err != nil {
		t.Fatal(err)
	}
	codesSpec.Join(r, cm)
	if err := codesSpec.Approve(r, key, cm, "phone"); err != nil {
		t.Fatal(err)
	}

	// From disk, with a fresh unlock by the other key: one Secret call.
	f, err = keyguard.Load(path)
	if err != nil {
		t.Fatal(err)
	}
	a.Plug("yk2")
	calls := a.Calls
	got, dek, _, err := keyguard.UnlockFIDO2(f, a)
	if err != nil || !bytes.Equal(got, secret) {
		t.Fatalf("device key: %v", err)
	}
	codesID = keyguard.VaultIdentity{Spec: codesSpec, File: f, DEK: dek}
	vk, err := codesID.Unlock(codesSpec.LoadWraps(r), codesSpec.VaultID(key))
	if err != nil || !bytes.Equal(vk, key) {
		t.Fatalf("vault key through the keyguard identity: %v", err)
	}
	if a.Calls != calls+1 {
		t.Fatalf("%d touches for device key + vault identity", a.Calls-calls)
	}
	// Pass's identity has no wrap in Codes' vault.
	passID = keyguard.VaultIdentity{Spec: passSpec, File: f, DEK: dek}
	if _, err := passID.Unlock(codesSpec.LoadWraps(r), codesSpec.VaultID(key)); err == nil {
		t.Fatal("pass identity opened the Codes vault")
	}

	// Bound to the vault name and the public member record.
	f.Identities["pass"], f.Identities["codes"] = f.Identities["codes"], f.Identities["pass"]
	if _, err := f.OpenIdentity(dek, "codes"); err == nil {
		t.Fatal("identity opened under another vault's name")
	}
	f.Identities["pass"], f.Identities["codes"] = f.Identities["codes"], f.Identities["pass"]
	f.Identities["codes"].Recipient = pm.Recipient
	if _, err := f.OpenIdentity(dek, "codes"); err == nil {
		t.Fatal("identity opened with a swapped recipient")
	}
	f.Identities["codes"].Recipient = cm.Recipient
	if _, err := f.OpenIdentity(make([]byte, 32), "codes"); err == nil {
		t.Fatal("identity opened with a wrong data key")
	}

	// The recovery code opens the identities too (same data key).
	code, err := keyguard.SetRecoveryCode(f, dek)
	if err != nil {
		t.Fatal(err)
	}
	_, dek2, err := keyguard.UnlockCode(f, code)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.OpenIdentity(dek2, "codes"); err != nil {
		t.Fatalf("identity after recovery: %v", err)
	}
}
