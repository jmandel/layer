package core

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

// The deployed shape: `layer serve` relays woodear's store with no device
// key; phones sync through it; woodear's own short-lived CLI process reads and
// writes through the same HTTP API, compacts, and prunes the relay.
func relayPeers(t *testing.T) (relayStore DirStore, wDev *Device, phone, fold *Layer, url string) {
	wDev = must(NewDevice("woodear"))
	pDev := must(NewDevice("phone"))
	fDev := must(NewDevice("fold"))
	relayStore = DirStore{Root: t.TempDir()}
	w := must(Create(wDev, relayStore))
	ok(t, w.AddDevice(pDev.Card()))
	ok(t, w.AddDevice(fDev.Card()))

	relay := must(OpenRelay(relayStore, wDev.ID()))
	srv := NewServer(relay)
	srv.Owner = wDev.ID()
	hs := httptest.NewServer(srv)
	t.Cleanup(hs.Close)
	url = hs.URL
	join := func(d *Device) *Layer {
		local := DirStore{Root: t.TempDir()}
		must(Replicate(local, must(DialPeer(d, url))))
		return must(Open(d, local, wDev.ID()))
	}
	return relayStore, wDev, join(pDev), join(fDev), url
}

func TestRelaySyncWithoutKey(t *testing.T) {
	relayStore, wDev, phone, fold, url := relayPeers(t)
	phone.Set("voice.position", "b", map[string]json.RawMessage{"ms": raw(7)})
	must(phone.SyncWith(must(DialPeer(phone.dev, url))))
	must(fold.SyncWith(must(DialPeer(fold.dev, url))))
	if got := field(t, fold, "voice.position", "b", "ms"); got != "7" {
		t.Fatalf("fold sees %s through the keyless relay", got)
	}

	// woodear's CLI: the relay is its store.
	w := must(Open(wDev, must(DialPeer(wDev, url)), wDev.ID()))
	if got := field(t, w, "voice.position", "b", "ms"); got != "7" {
		t.Fatalf("woodear CLI sees %s", got)
	}
	w.Set("voice.position", "b", map[string]json.RawMessage{"ms": raw(8)})
	ok(t, w.Flush())
	for i := 0; i < 4; i++ {
		phone.Set("c", "r", map[string]json.RawMessage{"n": raw(i)})
		must(phone.SyncWith(must(DialPeer(phone.dev, url))))
	}
	ok(t, w.Sync())
	before := len(must(relayStore.List("logs/" + phone.dev.ID())))
	ok(t, w.Checkpoint())
	if n := len(must(relayStore.List("logs/" + phone.dev.ID()))); before == 0 || n != 0 {
		t.Fatalf("relay kept %d of %d covered phone segments after compaction", n, before)
	}
	must(fold.SyncWith(must(DialPeer(fold.dev, url))))
	if got := field(t, fold, "voice.position", "b", "ms"); got != "8" {
		t.Fatalf("fold sees %s after woodear's write + checkpoint", got)
	}
	if got := field(t, fold, "c", "r", "n"); got != "3" {
		t.Fatalf("fold sees n=%s", got)
	}
}

func TestRelayRefuses(t *testing.T) {
	relayStore, wDev, phone, fold, url := relayPeers(t)
	peer := must(DialPeer(phone.dev, url))
	// A segment under a device that isn't in any roster.
	stranger := must(NewDevice("stranger"))
	err := peer.Create(segmentPath(stranger.ID(), 1), []byte("x"))
	if err == nil || !strings.Contains(err.Error(), "not a known device") {
		t.Fatalf("unknown author relayed: %v", err)
	}
	// Only the owner device may delete.
	phone.Set("c", "r", map[string]json.RawMessage{"f": raw(1)})
	must(phone.SyncWith(peer))
	if err := peer.Remove(segmentPath(phone.dev.ID(), 1)); err == nil || !strings.Contains(err.Error(), "owner") {
		t.Fatalf("phone deleted from the relay: %v", err)
	}
	// A removed device's later segments and checkpoints are refused.
	w := must(Open(wDev, must(DialPeer(wDev, url)), wDev.ID()))
	ok(t, w.RemoveDevice(fold.dev.ID()))
	fpeer := must(DialPeer(fold.dev, url))
	if _, err := fpeer.List("roster"); err == nil {
		t.Fatal("removed device still authenticates")
	}
	err = peer.Create(segmentPath(fold.dev.ID(), 99), []byte("x"))
	if err == nil || !strings.Contains(err.Error(), "removed") {
		t.Fatalf("segment from removed device relayed: %v", err)
	}
	err = peer.Create(checkpointPath(fold.dev.ID(), 1), []byte("x"))
	if err == nil || !strings.Contains(err.Error(), "removed") {
		t.Fatalf("checkpoint from removed device relayed: %v", err)
	}
	// Roster versions are still verified without a key.
	err = peer.Create(rosterPath(w.Roster().Version+1), []byte(`{"body":{},"sig":""}`))
	if err == nil {
		t.Fatal("junk roster accepted by the relay")
	}
	if names := must(relayStore.List("logs/" + stranger.ID())); len(names) != 0 {
		t.Fatalf("relay stored %v", names)
	}
}
