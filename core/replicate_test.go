package core

import (
	"encoding/json"
	"errors"
	"testing"
)

// peers: phone and fold each with their own local copy, plus woodear's copy.
func peers(t *testing.T) (phone, fold *Layer, woodear DirStore) {
	woodear = DirStore{Root: t.TempDir()}
	pDev := must(NewDevice("phone"))
	fDev := must(NewDevice("fold"))
	phone = must(Create(pDev, DirStore{Root: t.TempDir()}))
	ok(t, phone.AddDevice(fDev.Card()))
	must(phone.SyncWith(woodear))
	foldLocal := DirStore{Root: t.TempDir()}
	must(Replicate(foldLocal, woodear)) // first contact: fetch roster + logs
	fold = must(Open(fDev, foldLocal, pDev.ID()))
	return
}

func TestSyncThroughWoodear(t *testing.T) {
	phone, fold, woodear := peers(t)
	phone.Set("voice.position", "book", map[string]json.RawMessage{"ms": raw(500)})
	must(phone.SyncWith(woodear))
	must(fold.SyncWith(woodear))
	if got := field(t, fold, "voice.position", "book", "ms"); got != "500" {
		t.Fatalf("fold sees %s", got)
	}
}

// Phones sync directly (Bluetooth), then the fold relays the phone's change to
// woodear; a third device reading only from woodear sees it.
func TestRelayBetweenPeers(t *testing.T) {
	phone, fold, woodear := peers(t)
	phone.Set("antennapod.position", "ep", map[string]json.RawMessage{"ms": raw(7)})
	must(phone.SyncWith(fold.store)) // direct phone↔fold (Bluetooth)
	ok(t, fold.Sync())                // fold applies what landed in its copy
	if got := field(t, fold, "antennapod.position", "ep", "ms"); got != "7" {
		t.Fatalf("fold sees %s after direct sync", got)
	}
	must(fold.SyncWith(woodear)) // fold carries phone's segment to woodear
	// A fresh copy of the phone's device, reading only from woodear.
	fresh := DirStore{Root: t.TempDir()}
	must(Replicate(fresh, woodear))
	again := must(Open(phone.dev, fresh, phone.pinned))
	if got := field(t, again, "antennapod.position", "ep", "ms"); got != "7" {
		t.Fatalf("relay failed: %s", got)
	}
}

// Segment 2 arrives before segment 1; both get applied, result is the same.
func TestOutOfOrderArrival(t *testing.T) {
	phone, fold, _ := peers(t)
	phone.Set("c", "r", map[string]json.RawMessage{"a": raw(1)})
	ok(t, phone.Flush())
	phone.Set("c", "r", map[string]json.RawMessage{"b": raw(2)})
	ok(t, phone.Flush())
	seg1 := segmentPath(phone.dev.ID(), phone.ownSeq-1)
	seg2 := segmentPath(phone.dev.ID(), phone.ownSeq)

	ok(t, fold.store.Create(seg2, must(phone.store.Read(seg2))))
	ok(t, fold.Sync())
	if got := field(t, fold, "c", "r", "b"); got != "2" {
		t.Fatalf("seg2 alone: b=%s", got)
	}
	ok(t, fold.store.Create(seg1, must(phone.store.Read(seg1))))
	ok(t, fold.Sync())
	if a, b := field(t, fold, "c", "r", "a"), field(t, fold, "c", "r", "b"); a != "1" || b != "2" {
		t.Fatalf("after gap filled: a=%s b=%s", a, b)
	}
}

func TestRosterForkDetected(t *testing.T) {
	phone, fold, woodear := peers(t)
	// Both phones add a different device while apart.
	ok(t, phone.AddDevice(must(NewDevice("x")).Card()))
	ok(t, fold.AddDevice(must(NewDevice("y")).Card()))
	must(phone.SyncWith(woodear))
	if _, err := fold.SyncWith(woodear); !errors.Is(err, ErrRosterFork) {
		t.Fatalf("want roster fork, got %v", err)
	}
}
