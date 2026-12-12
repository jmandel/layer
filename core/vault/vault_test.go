package vault

import (
	"encoding/json"
	"errors"
	"sort"
	"strings"
	"testing"
)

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

var (
	passSpec  = Spec{Name: "pass", Prefix: "pass.", Test: true}
	codesSpec = Spec{Name: "codes", Prefix: "totp."}
)

// Two vaults on one layer are independent: records apart, approvals apart,
// and nothing sealed or wrapped for one opens as the other.
func TestVaultsAreSeparate(t *testing.T) {
	r := memRecords{}
	id := must(NewIdentity())
	phone := Member{ID: NewID(), Name: "Pixel", Kind: "phone", Recipient: must(RecipientOf(id))}
	pk := must(passSpec.CreateVault(r, phone))
	if len(codesSpec.LoadWraps(r)) != 0 || len(codesSpec.LoadMembers(r)) != 0 {
		t.Fatal("Pass's vault shows up as Codes'")
	}
	// Same identity, but no Codes wrap: no access to Codes.
	u := IdentityUnlocker{Spec: codesSpec, MemberID: phone.ID, Identity: id}
	if _, err := u.Unlock(passSpec.LoadWraps(r), passSpec.VaultID(pk)); err == nil {
		t.Fatal("a Pass wrap opened as Codes")
	}
	ck := must(codesSpec.CreateVault(r, phone))
	if codesSpec.VaultID(ck) == passSpec.VaultID(ck) {
		t.Fatal("vault ids don't depend on the vault")
	}
	s := must(codesSpec.Seal(ck, "a1", []byte("JBSWY3DP")))
	if !strings.HasPrefix(s, "codes1.") || codesSpec.SealedVault(s) != codesSpec.VaultID(ck) || passSpec.SealedVault(s) != "" {
		t.Fatalf("format %q", s)
	}
	if _, err := passSpec.Open(ck, "a1", s); err == nil {
		t.Fatal("Codes value opened as Pass")
	}
	if _, err := codesSpec.Open(ck, "a2", s); err == nil {
		t.Fatal("value moved to another record opened")
	}
	if got := string(must(codesSpec.Open(ck, "a1", s))); got != "JBSWY3DP" {
		t.Fatal(got)
	}
	// The Pass format is unchanged by the refactor.
	ps := must(passSpec.Seal(pk, "e1", []byte("pw")))
	if !strings.HasPrefix(ps, "pass1."+passSpec.VaultID(pk)+".") {
		t.Fatal(ps)
	}
}

func TestRotateDropsRevokedAndLeftovers(t *testing.T) {
	r := memRecords{}
	a := Member{ID: "a", Name: "A", Kind: "phone", Recipient: must(RecipientOf(must(NewIdentity())))}
	b := Member{ID: "b", Name: "B", Kind: "phone", Recipient: must(RecipientOf(must(NewIdentity())))}
	key := must(codesSpec.CreateVault(r, a))
	codesSpec.Join(r, b)
	if err := codesSpec.Approve(r, key, b, a.ID); err != nil {
		t.Fatal(err)
	}
	// A leftover wrap of another vault (two phones made one while apart).
	other := NewVaultKey()
	r.Set(codesSpec.Wraps(), "x", Encode(Wrap{Kind: "phone", Vault: codesSpec.VaultID(other), Member: "b", Blob: "x", Created: 1}))
	codesSpec.Revoke(r, "b")
	resealed := false
	nk, _, err := codesSpec.Rotate(r, key, a.ID, Rotation{
		Reseal: func(o, n []byte) error { resealed = true; return nil },
	})
	if err != nil || !resealed {
		t.Fatal(err)
	}
	ws := codesSpec.LoadWraps(r)
	if len(ws) != 1 || CurrentVault(ws) != codesSpec.VaultID(nk) {
		t.Fatalf("wraps %v", ws)
	}
	if _, err := (IdentityUnlocker{Spec: codesSpec, MemberID: "b"}).Unlock(ws, codesSpec.VaultID(nk)); !errors.Is(err, ErrNoWrap) {
		t.Fatal("revoked member kept access")
	}
}
