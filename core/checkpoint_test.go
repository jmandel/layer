package core

import (
	"encoding/json"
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
