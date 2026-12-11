package core

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func raw(v any) json.RawMessage { b, _ := json.Marshal(v); return b }

// must panics on error; inside a test that fails it with the stack trace.
func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func ok(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func field(t *testing.T, l *Layer, coll, id, f string) string {
	t.Helper()
	rec := l.State().Get(coll, id)
	if rec == nil {
		return "<none>"
	}
	return string(rec[f])
}

// setup: phone creates the store, fold joins.
func setup(t *testing.T) (DirStore, *Layer, *Layer, *Device) {
	store := DirStore{Root: t.TempDir()}
	phone := must(NewDevice("phone"))
	fold := must(NewDevice("fold"))
	lp := must(Create(phone, store))
	ok(t, lp.AddDevice(fold.Card()))
	lf := must(Open(fold, store, phone.ID()))
	return store, lp, lf, phone
}

func TestConcurrentEditsConverge(t *testing.T) {
	_, lp, lf, _ := setup(t)
	lp.Set("antennapod.position", "ep1", map[string]json.RawMessage{"ms": raw(1000)})
	ok(t, lp.Flush())
	ok(t, lf.Sync())
	if got := field(t, lf, "antennapod.position", "ep1", "ms"); got != "1000" {
		t.Fatalf("fold sees %s", got)
	}

	// Both edit offline; the later stamp wins on both devices.
	lp.Set("antennapod.position", "ep1", map[string]json.RawMessage{"ms": raw(2000)})
	time.Sleep(2 * time.Millisecond)
	lf.Set("antennapod.position", "ep1", map[string]json.RawMessage{"ms": raw(3000), "played": raw(true)})
	ok(t, lp.Flush())
	ok(t, lf.Flush())
	ok(t, lp.Sync())
	ok(t, lf.Sync())
	for _, l := range []*Layer{lp, lf} {
		if got := field(t, l, "antennapod.position", "ep1", "ms"); got != "3000" {
			t.Fatalf("%s sees ms=%s, want 3000", l.dev.Name, got)
		}
		if got := field(t, l, "antennapod.position", "ep1", "played"); got != "true" {
			t.Fatalf("%s sees played=%s", l.dev.Name, got)
		}
	}
}

func TestDeleteThenRewrite(t *testing.T) {
	_, lp, lf, _ := setup(t)
	lp.Set("totp.account", "a", map[string]json.RawMessage{"issuer": raw("x"), "secret": raw("S")})
	ok(t, lp.Flush())
	ok(t, lf.Sync())
	lf.Delete("totp.account", "a")
	ok(t, lf.Flush())
	ok(t, lp.Sync())
	if lp.State().Get("totp.account", "a") != nil {
		t.Fatal("delete did not propagate")
	}
	time.Sleep(2 * time.Millisecond)
	lp.Set("totp.account", "a", map[string]json.RawMessage{"issuer": raw("y")})
	ok(t, lp.Flush())
	ok(t, lf.Sync())
	rec := lf.State().Get("totp.account", "a")
	if string(rec["issuer"]) != `"y"` || rec["secret"] != nil {
		t.Fatalf("after re-create fold sees %v", rec)
	}
}

func TestNewDeviceGetsSnapshot(t *testing.T) {
	store, lp, _, phone := setup(t)
	lp.Set("voice.position", "book", map[string]json.RawMessage{"ms": raw(42)})
	ok(t, lp.Flush())
	tablet := must(NewDevice("tablet"))
	ok(t, lp.AddDevice(tablet.Card()))
	lt := must(Open(tablet, store, phone.ID()))
	if got := field(t, lt, "voice.position", "book", "ms"); got != "42" {
		t.Fatalf("new device sees %s", got)
	}
	if len(lt.Rejected) != 0 {
		t.Fatalf("rejected: %v", lt.Rejected)
	}
}

func TestRemovedDeviceLockedOut(t *testing.T) {
	store, lp, lf, phone := setup(t)
	ok(t, lp.RemoveDevice(lf.dev.ID()))
	lp.Set("totp.account", "new", map[string]json.RawMessage{"secret": raw("after removal")})
	ok(t, lp.Flush())

	// The removed device can't read new segments...
	ok(t, lf.Sync())
	if lf.State().Get("totp.account", "new") != nil {
		t.Fatal("removed device read a segment written after removal")
	}
	// ...and what it writes afterwards is rejected by everyone else.
	lf.Set("totp.account", "evil", map[string]json.RawMessage{"secret": raw("x")})
	ok(t, lf.writeSegment(lf.pending))
	l2 := must(Open(lp.dev, store, phone.ID()))
	if l2.State().Get("totp.account", "evil") != nil {
		t.Fatal("accepted a segment from a removed device")
	}
	if len(l2.Rejected) != 1 {
		t.Fatalf("want 1 rejection, got %v", l2.Rejected)
	}
}

func TestStoreCannotTamperReplayOrForge(t *testing.T) {
	store, lp, _, phone := setup(t)
	lp.Set("c", "r", map[string]json.RawMessage{"f": raw("real")})
	ok(t, lp.Flush())
	dir := filepath.Join(store.Root, "logs", lp.dev.ID())
	names := must(store.List("logs/"+lp.dev.ID()))
	last := filepath.Join(dir, names[len(names)-1])
	data := must(os.ReadFile(last))

	// Replay under a later sequence number.
	ok(t, os.WriteFile(filepath.Join(dir, "0000000099.seg"), data, 0o600))
	// A segment from an outsider whose keys aren't in the roster.
	outsider := must(NewDevice("outsider"))
	lo := &Layer{dev: outsider, store: store, roster: lp.roster, cards: map[string]Card{}, state: newState(), applied: map[string]map[int]bool{}, clock: clock{now: time.Now}}
	lo.Set("c", "r", map[string]json.RawMessage{"f": raw("forged")})
	ok(t, lo.Flush())
	// Flip a byte in the real segment.
	data[len(data)-5] ^= 1
	ok(t, os.WriteFile(last, data, 0o600))

	l2 := must(Open(lp.dev, store, phone.ID()))
	if got := field(t, l2, "c", "r", "f"); got == `"forged"` {
		t.Fatal("accepted a forged segment")
	}
	if len(l2.Rejected) != 3 {
		t.Fatalf("want 3 rejections (tamper, replay, outsider), got %d: %v", len(l2.Rejected), l2.Rejected)
	}
	for _, e := range l2.Rejected {
		t.Log(e)
	}
}

func TestRosterChainEnforced(t *testing.T) {
	store, lp, _, _ := setup(t)
	// Someone with a different device can't start a chain we accept.
	other := must(NewDevice("other"))
	if _, err := Open(other, store, other.ID()); err == nil || !strings.Contains(err.Error(), "pinned") {
		t.Fatalf("want pinned-device error, got %v", err)
	}
	// An outsider can't append a roster version.
	outsider := must(NewDevice("outsider"))
	r := &Roster{Version: lp.roster.Version + 1, Devices: append(lp.roster.Devices, outsider.Card())}
	data := must(r.seal(outsider))
	ok(t, store.Create(rosterPath(r.Version), data))
	if err := lp.Sync(); err == nil || !strings.Contains(err.Error(), "not a member") {
		t.Fatalf("want non-member signer error, got %v", err)
	}
}

func TestDeviceSecretRoundTrip(t *testing.T) {
	d := must(NewDevice("x"))
	d2 := must(LoadDevice(d.Secret()))
	if d2.ID() != d.ID() {
		t.Fatal("ID changed after reload")
	}
}

func TestChangedCollections(t *testing.T) {
	_, lp, lf, _ := setup(t)
	lf.TakeChanged()
	lp.Set("totp.account", "a", map[string]json.RawMessage{"issuer": raw("GitHub")})
	lp.Set("totp.usage", "a~x", map[string]json.RawMessage{"last": raw(1)})
	ok(t, lp.Flush())
	ok(t, lf.Sync())
	if got := strings.Join(lf.TakeChanged(), ","); got != "totp.account,totp.usage" {
		t.Fatalf("changed = %q", got)
	}
	ok(t, lf.Sync())
	if got := lf.TakeChanged(); len(got) != 0 {
		t.Fatalf("nothing new, but changed = %v", got)
	}
	// Own writes aren't reported: the writer already knows.
	lf.Set("totp.account", "b", map[string]json.RawMessage{"issuer": raw("npm")})
	ok(t, lf.Flush())
	ok(t, lf.Sync())
	if got := lf.TakeChanged(); len(got) != 0 {
		t.Fatalf("own write reported as changed: %v", got)
	}
}

func TestDeletedKeepsValuesForRestore(t *testing.T) {
	_, lp, lf, _ := setup(t)
	lp.Set("totp.account", "a", map[string]json.RawMessage{"issuer": raw("Slack"), "label": raw("Acme")})
	lp.Set("totp.account", "b", map[string]json.RawMessage{"issuer": raw("npm")})
	ok(t, lp.Flush())
	time.Sleep(2 * time.Millisecond)
	lp.Delete("totp.account", "a")
	ok(t, lp.Flush())
	ok(t, lf.Sync())

	del := lf.State().Deleted("totp.account")
	if len(del) != 1 || del[0].ID != "a" || string(del[0].Fields["label"]) != `"Acme"` {
		t.Fatalf("deleted = %+v", del)
	}
	// Restore = write the fields again; it's live and no longer listed as deleted.
	time.Sleep(2 * time.Millisecond)
	lf.Set("totp.account", "a", del[0].Fields)
	ok(t, lf.Flush())
	ok(t, lp.Sync())
	if got := field(t, lp, "totp.account", "a", "issuer"); got != `"Slack"` {
		t.Fatalf("restored issuer on phone = %s", got)
	}
	if n := len(lp.State().Deleted("totp.account")); n != 0 {
		t.Fatalf("still listed as deleted: %d", n)
	}
}

func TestPurgeDeleted(t *testing.T) {
	_, lp, lf, _ := setup(t)
	lp.Set("totp.account", "a", map[string]json.RawMessage{"issuer": raw("Test"), "secret": raw("JBSWY3DP")})
	ok(t, lp.Flush())
	time.Sleep(2 * time.Millisecond)
	lp.Delete("totp.account", "a")
	ok(t, lp.Flush())
	time.Sleep(2 * time.Millisecond)
	lp.Purge("totp.account", "a")
	ok(t, lp.Flush())
	ok(t, lf.Sync())
	for _, l := range []*Layer{lp, lf} {
		if n := len(l.State().Deleted("totp.account")); n != 0 {
			t.Fatalf("purged record still listed as deleted (%d)", n)
		}
		if l.State().Get("totp.account", "a") != nil {
			t.Fatal("purged record is live")
		}
	}
}
