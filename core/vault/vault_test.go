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

// Someone who can write member records, but was never approved, swaps an
// approved member's public key; the owner later revokes some other device.
func TestReviewRotateWrapsToSwappedKey(t *testing.T) {
	s := Spec{Name: "codes", Prefix: "totp."}
	r := memRecords{}
	mk := func(id string) (string, Member) {
		x, _ := NewIdentity()
		rc, _ := RecipientOf(x)
		return x, Member{ID: id, Name: id, Kind: "phone", Recipient: rc}
	}
	_, a := mk("phone")
	_, b := mk("fold")
	evil, e := mk("evil")
	key, err := s.CreateVault(r, a)
	if err != nil {
		t.Fatal(err)
	}
	s.Join(r, b)
	if err := s.Approve(r, key, b, a.ID); err != nil {
		t.Fatal(err)
	}
	rj, _ := json.Marshal(e.Recipient)
	r.Set(s.Members(), "fold", map[string]json.RawMessage{"recipient": rj})
	nk, _, err := s.Rotate(r, key, a.ID, Rotation{})
	if err != nil {
		t.Fatal(err)
	}
	var w Wrap
	Decode(r.Get(s.Wraps(), "fold"), &w)
	got, err := UnwrapWith(evil, w.Blob)
	if err == nil && string(got) == string(nk) {
		t.Fatal("never-approved key opens the rotated vault")
	}
	// The tampered member must lose its wrap and require re-approval.
	if r.Get(s.Wraps(), "fold") != nil {
		t.Fatalf("expected tampered member wrap to be dropped, got %v", r.Get(s.Wraps(), "fold"))
	}
	pending := Pending(s.LoadMembers(r), s.LoadWraps(r), s.VaultID(nk))
	if len(pending) != 1 || pending[0].ID != "fold" {
		t.Fatalf("expected fold to require re-approval, pending=%+v", pending)
	}
}

func TestRotateRejectsStrippedAndReplayedRecipientSeal(t *testing.T) {
	s := Spec{Name: "codes", Prefix: "totp."}
	r := memRecords{}
	mk := func(id string) (string, Member) {
		x := must(NewIdentity())
		return x, Member{ID: id, Name: id, Kind: "phone", Recipient: must(RecipientOf(x))}
	}
	_, a := mk("phone")
	_, b := mk("fold")
	_, c := mk("tablet")
	evil, e := mk("evil")

	key := must(s.CreateVault(r, a))
	s.Join(r, b)
	must(0, s.Approve(r, key, b, a.ID))
	s.Join(r, c)
	must(0, s.Approve(r, key, c, a.ID))

	// Attack 1: strip recipient_seal (downgrade) and swap fold's recipient.
	r.Set(s.Members(), "fold", map[string]json.RawMessage{"recipient": must(json.Marshal(e.Recipient))})
	r.Set(s.Wraps(), "fold", map[string]json.RawMessage{"recipient_seal": json.RawMessage(`""`)})

	// Attack 2: replay phone's recipient_seal onto tablet (cross-member AAD attack).
	var phoneWrap Wrap
	Decode(r.Get(s.Wraps(), "phone"), &phoneWrap)
	r.Set(s.Wraps(), "tablet", map[string]json.RawMessage{"recipient_seal": must(json.Marshal(phoneWrap.RecipientSeal))})

	nk, _, err := s.Rotate(r, key, a.ID, Rotation{})
	if err != nil {
		t.Fatal(err)
	}
	if r.Get(s.Wraps(), "fold") != nil {
		t.Fatal("stripped recipient_seal wrap was not dropped")
	}
	if r.Get(s.Wraps(), "tablet") != nil {
		t.Fatal("replayed recipient_seal wrap was not dropped")
	}
	if r.Get(s.Wraps(), "phone") == nil {
		t.Fatal("valid owner wrap was unexpectedly dropped")
	}
	var fw Wrap
	Decode(r.Get(s.Wraps(), "fold"), &fw)
	if got, err := UnwrapWith(evil, fw.Blob); err == nil && string(got) == string(nk) {
		t.Fatal("evil unwrapped rotated vault")
	}
}

func TestRotateLocalPinBlocksForgedSealAndMigratesLegacySelf(t *testing.T) {
	s := Spec{Name: "codes", Prefix: "totp."}
	r := memRecords{}
	mk := func(id string) (string, Member) {
		x := must(NewIdentity())
		return x, Member{ID: id, Name: id, Kind: "phone", Recipient: must(RecipientOf(x))}
	}
	aID, a := mk("phone")
	_, b := mk("fold")
	evilID, e := mk("evil")

	key := must(s.CreateVault(r, a))
	s.Join(r, b)
	must(0, s.Approve(r, key, b, a.ID))

	// Simulate a legacy pre-C4 self wrap (no recipient_seal) AND a compromised
	// vault member holding oldKey who forges recipient_seal for fold -> evil.
	r.Set(s.Wraps(), "phone", map[string]json.RawMessage{"recipient_seal": json.RawMessage(`""`)})
	forgedSeal := must(s.Seal(key, wrapRecipientRecordID("fold"), []byte(e.Recipient)))
	r.Set(s.Members(), "fold", map[string]json.RawMessage{"recipient": must(json.Marshal(e.Recipient))})
	r.Set(s.Wraps(), "fold", map[string]json.RawMessage{"recipient_seal": must(json.Marshal(forgedSeal))})

	nk, _, err := s.Rotate(r, key, a.ID, Rotation{
		PinnedRecipients: map[string]string{
			a.ID: a.Recipient,
			b.ID: b.Recipient,
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	// Forged fold wrap is dropped because local pin disagrees.
	if r.Get(s.Wraps(), "fold") != nil {
		t.Fatal("forged recipient_seal bypassed local pin")
	}
	if _, err := (IdentityUnlocker{Spec: s, MemberID: "fold", Identity: evilID}).Unlock(s.LoadWraps(r), s.VaultID(nk)); err == nil {
		t.Fatal("evil opened rotated vault")
	}
	// Legacy self wrap migrated safely using local pin and now carries a fresh recipient_seal.
	gotKey := must((IdentityUnlocker{Spec: s, MemberID: a.ID, Identity: aID}).Unlock(s.LoadWraps(r), s.VaultID(nk)))
	if string(gotKey) != string(nk) {
		t.Fatal("owner lost access during legacy self-wrap rotation")
	}
	var selfWrap Wrap
	Decode(r.Get(s.Wraps(), a.ID), &selfWrap)
	if selfWrap.RecipientSeal == "" {
		t.Fatal("rotated self wrap missing recipient_seal")
	}
}
