package core

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func countFiles(t *testing.T, root, dir string) int {
	t.Helper()
	n := 0
	filepath.Walk(filepath.Join(root, dir), func(p string, info os.FileInfo, err error) error {
		if err == nil && !info.IsDir() && !strings.HasPrefix(info.Name(), ".") {
			n++
		}
		return nil
	})
	return n
}

// Each device keeps its own copy and syncs with the desktop, as on the phones.
func TestCheckpointCompactsAndPropagates(t *testing.T) {
	deskStore := DirStore{Root: t.TempDir()}
	desk := must(NewDevice("woodear"))
	phone := must(NewDevice("phone"))
	ld := must(Create(desk, deskStore))
	ok(t, ld.AddDevice(phone.Card()))
	phoneStore := DirStore{Root: t.TempDir()}
	must(Replicate(phoneStore, deskStore))
	lp := must(Open(phone, phoneStore, desk.ID()))

	for i := 0; i < 20; i++ {
		lp.Set("antennapod.episode", "e1", map[string]json.RawMessage{"pos": raw(i * 1000)})
		ok(t, lp.Flush())
	}
	must(lp.SyncWith(deskStore))
	ok(t, ld.Sync())
	before := countFiles(t, deskStore.Root, "logs")

	ok(t, ld.Checkpoint())
	after := countFiles(t, deskStore.Root, "logs")
	if after >= before || after != 0 {
		t.Fatalf("desk logs: %d before, %d after checkpoint (want 0)", before, after)
	}
	if got := field(t, ld, "antennapod.episode", "e1", "pos"); got != "19000" {
		t.Fatalf("desk state after compaction: %s", got)
	}

	// The phone adopts it, prunes its own copy, and doesn't send old segments back.
	rep := must(lp.SyncWith(deskStore))
	if rep.Sent != 0 {
		t.Fatalf("phone re-sent %d covered files", rep.Sent)
	}
	if n := countFiles(t, phoneStore.Root, "logs"); n != 0 {
		t.Fatalf("phone kept %d covered segments", n)
	}

	// New writes after the checkpoint still flow, with fresh seq numbers.
	lp.Set("antennapod.episode", "e1", map[string]json.RawMessage{"pos": raw(42)})
	ok(t, lp.Flush())
	must(lp.SyncWith(deskStore))
	ok(t, ld.Sync())
	if got := field(t, ld, "antennapod.episode", "e1", "pos"); got != "42" {
		t.Fatalf("write after checkpoint: desk sees %s", got)
	}

	// A fresh device opening from the compacted store gets the same state.
	fold := must(NewDevice("fold"))
	ok(t, ld.AddDevice(fold.Card()))
	foldStore := DirStore{Root: t.TempDir()}
	must(Replicate(foldStore, deskStore))
	lf := must(Open(fold, foldStore, desk.ID()))
	if got := field(t, lf, "antennapod.episode", "e1", "pos"); got != "42" {
		t.Fatalf("new device after compaction sees %s", got)
	}
}

func TestCheckpointErasesPurgedValues(t *testing.T) {
	store := DirStore{Root: t.TempDir()}
	dev := must(NewDevice("woodear"))
	l := must(Create(dev, store))
	l.Set("totp.account", "a", map[string]json.RawMessage{"secret": raw("TOPSECRET")})
	ok(t, l.Flush())
	time.Sleep(2 * time.Millisecond)
	l.Delete("totp.account", "a")
	l.Purge("totp.account", "a")
	ok(t, l.Flush())
	ok(t, l.Checkpoint())
	// The only remaining file with state is the checkpoint; it must not hold the value.
	ck := must(store.List("checkpoints/" + dev.ID()))
	if len(ck) != 1 || countFiles(t, store.Root, "logs") != 0 {
		t.Fatalf("checkpoints %v, logs %d", ck, countFiles(t, store.Root, "logs"))
	}
	body := must(l.openCheckpoint(must(store.Read("checkpoints/"+dev.ID()+"/"+ck[0])), dev.ID(), 1))
	for _, op := range body.Ops {
		if strings.Contains(string(op.Value), "TOPSECRET") {
			t.Fatal("purged value survived compaction")
		}
	}
	// A second checkpoint supersedes the first, which is pruned.
	l.Set("x", "y", map[string]json.RawMessage{"v": raw(1)})
	ok(t, l.Flush())
	ok(t, l.Checkpoint())
	if ck := must(store.List("checkpoints/" + dev.ID())); len(ck) != 1 || ck[0] != "0000000002.ckpt" {
		t.Fatalf("after second checkpoint: %v", ck)
	}
}

func TestServerDiscardsCoveredUploads(t *testing.T) {
	_, lp, lf, _ := setup(t) // shared store; lp is the "server" here
	lf.Set("c", "r", map[string]json.RawMessage{"v": raw(1)})
	ok(t, lf.Flush())
	ok(t, lp.Sync())
	ok(t, lp.Checkpoint())
	srv := NewServer(lp)
	code, err := srv.accept(segmentPath(lf.Device().ID(), 1), []byte("anything"))
	if err != nil || code != 0 {
		t.Fatalf("covered upload: code %d err %v", code, err)
	}
	if _, err := lp.store.Read(segmentPath(lf.Device().ID(), 1)); err == nil {
		t.Fatal("covered segment was stored again")
	}
}

// C1: A phone's checkpoint is adopted by the desktop, then that phone is removed.
func TestReviewRemovedCheckpointAuthor(t *testing.T) {
	deskStore := DirStore{Root: t.TempDir()}
	desk, phone := must(NewDevice("woodear")), must(NewDevice("phone"))
	ld := must(Create(desk, deskStore))
	ok(t, ld.AddDevice(phone.Card()))
	ps := DirStore{Root: t.TempDir()}
	must(Replicate(ps, deskStore))
	lp := must(Open(phone, ps, desk.ID()))

	ld.Set("c", "fromdesk", map[string]json.RawMessage{"v": raw(1)})
	ok(t, ld.Flush())
	must(lp.SyncWith(deskStore))
	lp.Set("c", "fromphone", map[string]json.RawMessage{"v": raw(2)})
	ok(t, lp.Checkpoint())
	must(lp.SyncWith(deskStore))
	ok(t, ld.Sync())
	ok(t, ld.RemoveDevice(phone.ID()))

	ld2 := must(Open(desk, deskStore, desk.ID()))
	if field(t, ld2, "c", "fromdesk", "v") != "1" {
		t.Fatalf("fromdesk lost: got %q, rejected=%v", field(t, ld2, "c", "fromdesk", "v"), ld2.Rejected)
	}
	if field(t, ld2, "c", "fromphone", "v") != "2" {
		t.Fatalf("fromphone lost: got %q, rejected=%v", field(t, ld2, "c", "fromphone", "v"), ld2.Rejected)
	}
	if len(ld2.Rejected) != 0 {
		t.Fatalf("unexpected rejections: %v", ld2.Rejected)
	}
}

// C1 (third device + partial sync + forged post-removal checkpoint).
func TestRemovedCheckpointAuthorThirdDeviceLateSync(t *testing.T) {
	deskStore := DirStore{Root: t.TempDir()}
	desk, phone, tablet := must(NewDevice("woodear")), must(NewDevice("phone")), must(NewDevice("tablet"))
	ld := must(Create(desk, deskStore))
	ok(t, ld.AddDevice(phone.Card()))
	ok(t, ld.AddDevice(tablet.Card()))

	ps := DirStore{Root: t.TempDir()}
	must(Replicate(ps, deskStore))
	lp := must(Open(phone, ps, desk.ID()))

	ts := DirStore{Root: t.TempDir()}
	must(Replicate(ts, deskStore))
	lt := must(Open(tablet, ts, desk.ID()))

	ld.Set("c", "fromdesk", map[string]json.RawMessage{"v": raw(1)})
	ok(t, ld.Flush())
	must(lp.SyncWith(deskStore))
	lp.Set("c", "fromphone", map[string]json.RawMessage{"v": raw(2)})
	ok(t, lp.Checkpoint())
	must(lp.SyncWith(deskStore))
	ok(t, ld.Sync())
	// Tablet adopts phone's checkpoint and prunes covered segments before phone is removed.
	must(lt.SyncWith(deskStore))
	if n := countFiles(t, ts.Root, "logs"); n != 0 {
		t.Fatalf("tablet kept %d covered segments", n)
	}

	// Desktop removes phone.
	ok(t, ld.RemoveDevice(phone.ID()))

	// Subcase A: Tablet receives ONLY the new roster (before desktop's post-removal checkpoint)
	// and reopens from disk. Phone's pre-removal checkpoint (seq 1 <= cutoff 1) must still load.
	rosterFile := rosterPath(ld.Roster().Version)
	ok(t, ts.Create(rosterFile, must(deskStore.Read(rosterFile))))
	ltPartial := must(Open(tablet, ts, desk.ID()))
	if field(t, ltPartial, "c", "fromdesk", "v") != "1" || field(t, ltPartial, "c", "fromphone", "v") != "2" {
		t.Fatalf("tablet lost data when roster arrived before desk checkpoint: rejected=%v", ltPartial.Rejected)
	}
	if len(ltPartial.Rejected) != 0 {
		t.Fatalf("tablet rejected pre-removal checkpoint: %v", ltPartial.Rejected)
	}

	// Subcase B: Removed phone forges a new checkpoint (seq 2 > cutoff 1). Must be rejected by
	// both member devices and a keyless relay.
	lp.Set("c", "evil", map[string]json.RawMessage{"v": raw(666)})
	ok(t, lp.Checkpoint())
	evilPath := checkpointPath(phone.ID(), 2)
	evilBytes := must(ps.Read(evilPath))
	ok(t, ts.Create(evilPath, evilBytes))
	ltAfterEvil := must(Open(tablet, ts, desk.ID()))
	if ltAfterEvil.State().Get("c", "evil") != nil {
		t.Fatal("accepted forged post-removal checkpoint")
	}
	if len(ltAfterEvil.Rejected) != 1 {
		t.Fatalf("want 1 rejection for forged checkpoint, got %v", ltAfterEvil.Rejected)
	}
	relayStore := DirStore{Root: t.TempDir()}
	must(Replicate(relayStore, deskStore))
	relay := must(OpenRelay(relayStore, desk.ID()))
	srv := NewServer(relay)
	if code, err := srv.accept(evilPath, evilBytes); err == nil || code == 0 {
		t.Fatalf("keyless relay accepted forged post-removal checkpoint: code=%d err=%v", code, err)
	}

	// Subcase C: Tablet finishes syncing with desktop; desktop's new checkpoint dominates phone's.
	must(ltPartial.SyncWith(deskStore))
	ltFinal := must(Open(tablet, ts, desk.ID()))
	if field(t, ltFinal, "c", "fromdesk", "v") != "1" || field(t, ltFinal, "c", "fromphone", "v") != "2" {
		t.Fatalf("tablet lost data after full late sync")
	}
}

// C2: A phone writes offline before it hears of a new device; the new device
// checkpoints without being able to read that segment.
func TestReviewCheckpointCoversUnreadable(t *testing.T) {
	deskStore := DirStore{Root: t.TempDir()}
	desk, a, b := must(NewDevice("woodear")), must(NewDevice("a")), must(NewDevice("b"))
	ld := must(Create(desk, deskStore))
	ok(t, ld.AddDevice(a.Card()))
	as := DirStore{Root: t.TempDir()}
	must(Replicate(as, deskStore))
	la := must(Open(a, as, desk.ID()))
	la.Set("c", "offline", map[string]json.RawMessage{"v": raw(7)})
	ok(t, la.Flush()) // sealed to woodear + a only
	ok(t, ld.AddDevice(b.Card()))
	must(la.SyncWith(deskStore)) // segment reaches the relay's store
	bs := DirStore{Root: t.TempDir()}
	must(Replicate(bs, deskStore))
	lb := must(Open(b, bs, desk.ID()))

	// b cannot read a's offline segment, so b's checkpoint MUST NOT cover it.
	ok(t, lb.Checkpoint())
	must(lb.SyncWith(deskStore))
	must(la.SyncWith(deskStore))
	la2 := must(Open(a, as, desk.ID()))
	ld2 := must(Open(desk, deskStore, desk.ID()))
	if field(t, la2, "c", "offline", "v") != "7" {
		t.Fatalf("DATA LOST ON AUTHOR: got %q", field(t, la2, "c", "offline", "v"))
	}
	if field(t, ld2, "c", "offline", "v") != "7" {
		t.Fatalf("DATA LOST ON DESK: got %q", field(t, ld2, "c", "offline", "v"))
	}

	// Repeated syncs on b must not spam Rejected.
	ok(t, lb.Sync())
	if len(lb.Rejected) != 0 {
		t.Fatalf("unreadable segment spammed Rejected: %v", lb.Rejected)
	}

	// Coverage must advance once a device that CAN read a:1 (desk) checkpoints,
	// and b can subsequently cover newer segments from a.
	ok(t, ld2.Checkpoint())
	must(lb.SyncWith(deskStore))
	if field(t, lb, "c", "offline", "v") != "7" {
		t.Fatalf("b should see offline edit via desk checkpoint, got %q", field(t, lb, "c", "offline", "v"))
	}
	la2.Set("c", "after", map[string]json.RawMessage{"v": raw(9)})
	ok(t, la2.Flush())
	must(la2.SyncWith(deskStore))
	must(lb.SyncWith(deskStore))
	ok(t, lb.Checkpoint())
	if lb.covered[a.ID()] < la2.ownSeq {
		t.Fatalf("b coverage failed to advance past unreadable once covered: covered=%d want>=%d", lb.covered[a.ID()], la2.ownSeq)
	}
}

type flakyReadStore struct {
	Store
	failPath string
	failLeft int
}

func (f *flakyReadStore) Read(path string) ([]byte, error) {
	if path == f.failPath && f.failLeft > 0 {
		f.failLeft--
		return nil, errors.New("transient disk read error")
	}
	return f.Store.Read(path)
}

func (f *flakyReadStore) Remove(path string) error {
	if rm, ok := f.Store.(Remover); ok {
		return rm.Remove(path)
	}
	return nil
}

// C2 (transient read error): must never mark segment applied or cover it in a checkpoint,
// and must apply cleanly once the transient error resolves.
func TestTransientReadErrorDoesNotAdvanceCoverage(t *testing.T) {
	deskStore := DirStore{Root: t.TempDir()}
	desk, phone := must(NewDevice("woodear")), must(NewDevice("phone"))
	ld := must(Create(desk, deskStore))
	ok(t, ld.AddDevice(phone.Card()))
	ps := DirStore{Root: t.TempDir()}
	must(Replicate(ps, deskStore))
	lp := must(Open(phone, ps, desk.ID()))

	lp.Set("c", "important", map[string]json.RawMessage{"v": raw(42)})
	ok(t, lp.Flush())
	must(lp.SyncWith(deskStore))

	flaky := &flakyReadStore{
		Store:    deskStore,
		failPath: segmentPath(phone.ID(), 1),
		failLeft: 2,
	}
	// First sync fails with transient error; Checkpoint also refuses to proceed.
	ldFlaky := &Layer{
		dev: desk, store: flaky, pinned: desk.ID(),
		cards: map[string]Card{}, state: newState(),
		applied: map[string]map[int]bool{}, unreadable: map[string]map[int]bool{},
		failed: map[string]map[int]bool{}, unknownAuthor: map[string]map[int]int{},
		changed: map[string]bool{}, covered: map[string]int{},
		ckpts: map[string]map[string]int{}, ckptMax: map[string]int{}, dropped: map[string]bool{},
		clock: clock{now: time.Now},
	}
	if err := ldFlaky.Sync(); err == nil {
		t.Fatal("expected transient read error on first Sync")
	}
	if err := ldFlaky.Checkpoint(); err == nil {
		t.Fatal("expected Checkpoint to fail while transient read error persists")
	}
	if ldFlaky.applied[phone.ID()][1] || ldFlaky.covered[phone.ID()] >= 1 {
		t.Fatal("transient read error incorrectly marked segment applied or covered")
	}

	// Once the transient error clears, Sync applies the segment and preserves the data.
	ok(t, ldFlaky.Sync())
	if field(t, ldFlaky, "c", "important", "v") != "42" {
		t.Fatalf("segment not applied after transient error cleared: got %q", field(t, ldFlaky, "c", "important", "v"))
	}
	ok(t, ldFlaky.Checkpoint())
	if ldFlaky.covered[phone.ID()] != 1 {
		t.Fatalf("expected coverage 1 after recovery, got %d", ldFlaky.covered[phone.ID()])
	}
}
