package codes

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/vault"
)

// layerRecords is core.Layer as vault.Records + Trash, as on the desktop.
type layerRecords struct{ l *core.Layer }

func (r layerRecords) IDs(coll string) []string { return r.l.State().IDs(coll) }
func (r layerRecords) Get(coll, id string) map[string]json.RawMessage {
	return r.l.State().Get(coll, id)
}
func (r layerRecords) Set(coll, id string, f map[string]json.RawMessage) { r.l.Set(coll, id, f) }
func (r layerRecords) Delete(coll, id string)                            { r.l.Delete(coll, id) }
func (r layerRecords) Deleted(coll string) map[string]map[string]json.RawMessage {
	out := map[string]map[string]json.RawMessage{}
	for _, d := range r.l.State().Deleted(coll) {
		out[d.ID] = d.Fields
	}
	return out
}

func js(v any) json.RawMessage { b, _ := json.Marshal(v); return b }

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func newLayer(t *testing.T) (*core.Layer, *core.Device, core.DirStore) {
	d := must(core.NewDevice("pixel-test"))
	st := core.DirStore{Root: t.TempDir()}
	return must(core.Create(d, st)), d, st
}

// What the phone's migration writes (android/totp Sealer), on the real
// layer: (1) sealed for every account, a trashed one re-deleted in the same
// batch, (2) secret cleared the same way. Trashed accounts stay in Trash
// (restorable, sealed), nothing is resurrected, and after a checkpoint the
// store keeps no segment that held the plaintext.
func TestMigrationWritesOnTheLayer(t *testing.T) {
	l, d, st := newLayer(t)
	r := layerRecords{l}
	const live, gone = "JBSWY3DPEHPK3PXP", "GEZDGNBVGY3TQOJQ"
	l.Set(Accounts, "a1", map[string]json.RawMessage{"issuer": js("GitHub"), "label": js("me"), "secret": js(live), "digits": js(6)})
	l.Set(Accounts, "a2", map[string]json.RawMessage{"issuer": js("Old"), "label": js("x"), "secret": js(gone)})
	must(0, l.Flush())
	l.Delete(Accounts, "a2")
	must(0, l.Flush())

	key := vault.NewVaultKey()
	seal := func(id, s string) json.RawMessage { return js(must(Spec.Seal(key, id, []byte(s)))) }
	// Batch 1: seal.
	l.Set(Accounts, "a1", map[string]json.RawMessage{"sealed": seal("a1", live)})
	l.Set(Accounts, "a2", map[string]json.RawMessage{"sealed": seal("a2", gone)})
	l.Delete(Accounts, "a2")
	must(0, l.Flush())
	if r.Get(Accounts, "a2") != nil {
		t.Fatal("sealing a trashed account brought it back")
	}
	// Verify from the layer before clearing.
	for id, want := range map[string]string{"a1": live} {
		a := LoadAccounts(r)[0]
		if a.ID != id || string(must(Spec.Open(key, id, a.Sealed))) != want {
			t.Fatal("live account didn't verify")
		}
	}
	var trashed Account
	vault.Decode(r.Deleted(Accounts)["a2"], &trashed)
	if string(must(Spec.Open(key, "a2", trashed.Sealed))) != gone {
		t.Fatal("trashed account didn't verify")
	}
	// Batch 2: clear.
	l.Set(Accounts, "a1", map[string]json.RawMessage{"secret": js("")})
	l.Set(Accounts, "a2", map[string]json.RawMessage{"secret": js("")})
	l.Delete(Accounts, "a2")
	must(0, l.Flush())

	a := LoadAccounts(r)
	if len(a) != 1 || a[0].Secret != "" || a[0].State() != "sealed" || a[0].Digits != 6 {
		t.Fatalf("live after migration: %+v", a)
	}
	del := r.Deleted(Accounts)["a2"]
	if del == nil || string(del["secret"]) != `""` || string(del["issuer"]) != `"Old"` {
		t.Fatalf("Trash after migration: %s", del)
	}
	// Restoring from Trash writes the fields back: sealed, still opens.
	l.Set(Accounts, "a2", del)
	if got, _ := Secret(key, must(Find(LoadAccounts(r), "Old/x"))); got != gone {
		t.Fatal("restored account doesn't open")
	}
	l.Delete(Accounts, "a2")

	// A checkpoint folds every segment (the ones holding the plaintext).
	must(0, l.Checkpoint())
	segs, _ := st.List("logs/" + d.ID())
	if len(segs) != 0 {
		t.Fatalf("segments left after checkpoint: %v", segs)
	}
	// Nothing on disk spells a secret (everything is encrypted anyway), and
	// a fresh open from the checkpoint has no plaintext anywhere.
	filepath.Walk(st.Root, func(p string, fi os.FileInfo, err error) error {
		if err == nil && !fi.IsDir() {
			if b, _ := os.ReadFile(p); strings.Contains(string(b), live) {
				t.Errorf("%s holds the secret in the clear", p)
			}
		}
		return nil
	})
	l2 := must(core.Open(d, st, d.ID()))
	r2 := layerRecords{l2}
	for _, acct := range LoadAccounts(r2) {
		if acct.Secret != "" {
			t.Fatal("plaintext in state after reopen")
		}
	}
	for id, f := range r2.Deleted(Accounts) {
		if string(f["secret"]) != `""` {
			t.Fatalf("plaintext in Trash after reopen: %s", id)
		}
	}
}

func TestRotateResealsLiveAndTrash(t *testing.T) {
	l, _, _ := newLayer(t)
	r := layerRecords{l}
	id := must(vault.NewIdentity())
	me := vault.Member{ID: "p", Name: "Pixel", Kind: "phone", Recipient: must(vault.RecipientOf(id))}
	key := must(Spec.CreateVault(r, me))
	for _, a := range []struct{ id, s string }{{"a1", "JBSWY3DP"}, {"a2", "GEZDGNBV"}} {
		l.Set(Accounts, a.id, map[string]json.RawMessage{"issuer": js(a.id), "sealed": js(must(Spec.Seal(key, a.id, []byte(a.s))))})
	}
	l.Delete(Accounts, "a2")
	nk, _ := must2(Rotate(r, key, me.ID))
	if r.Get(Accounts, "a2") != nil {
		t.Fatal("rotation restored a trashed account")
	}
	a1 := must(Find(LoadAccounts(r), "a1"))
	if s, err := Secret(nk, a1); err != nil || s != "JBSWY3DP" {
		t.Fatal("live account not re-sealed", err)
	}
	var a2 Account
	vault.Decode(r.Deleted(Accounts)["a2"], &a2)
	a2.ID = "a2"
	if s, err := Secret(nk, a2); err != nil || s != "GEZDGNBV" {
		t.Fatal("trashed account not re-sealed", err)
	}
	// A secret under another vault key: rotation refuses instead of dropping that vault.
	other := vault.NewVaultKey()
	l.Set(Accounts, "a3", map[string]json.RawMessage{"issuer": js("a3"), "sealed": js(must(Spec.Seal(other, "a3", []byte("X"))))})
	if _, _, err := Rotate(r, nk, me.ID); err == nil || !strings.Contains(err.Error(), "another vault key") {
		t.Fatalf("rotate with a foreign seal: %v", err)
	}
}

func must2[A, B any](a A, b B, err error) (A, B) {
	if err != nil {
		panic(err)
	}
	return a, b
}

func TestCodeAndFind(t *testing.T) {
	// RFC 6238, SHA1, 8 digits.
	a := Account{Issuer: "x", Digits: 8}
	if c, left, _ := Code(a, "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", time.Unix(59, 0)); c != "94287082" || left != 1 {
		t.Fatal(c, left)
	}
	accts := []Account{{ID: "1", Issuer: "GitHub", Label: "me"}, {ID: "2", Issuer: "GitHub", Label: "work"}, {ID: "3", Issuer: "Slack"}}
	if _, err := Find(accts, "github"); err == nil {
		t.Fatal("ambiguous issuer accepted")
	}
	if a, _ := Find(accts, "GitHub/work"); a.ID != "2" {
		t.Fatal("issuer/label")
	}
	if a, _ := Find(accts, "slack"); a.ID != "3" {
		t.Fatal("issuer")
	}
}
