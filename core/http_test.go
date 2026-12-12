package core

import (
	"encoding/json"
	"io"
	"net"
	"net/http/httptest"
	"strings"
	"testing"
)

// woodear serves its local copy; phone and fold sync with it over HTTP.
func httpPeers(t *testing.T) (woodear, phone, fold *Layer, url string) {
	wDev := must(NewDevice("woodear"))
	pDev := must(NewDevice("phone"))
	fDev := must(NewDevice("fold"))
	woodear = must(Create(wDev, DirStore{Root: t.TempDir()}))
	ok(t, woodear.AddDevice(pDev.Card()))
	ok(t, woodear.AddDevice(fDev.Card()))
	srv := httptest.NewServer(NewServer(woodear))
	t.Cleanup(srv.Close)
	url = srv.URL
	join := func(d *Device) *Layer {
		local := DirStore{Root: t.TempDir()}
		must(Replicate(local, must(DialPeer(d, url))))
		return must(Open(d, local, wDev.ID()))
	}
	return woodear, join(pDev), join(fDev), url
}

func TestHTTPSync(t *testing.T) {
	_, phone, fold, url := httpPeers(t)
	phone.Set("antennapod.position", "ep", map[string]json.RawMessage{"ms": raw(99)})
	must(phone.SyncWith(must(DialPeer(phone.dev, "http://127.0.0.1:1", url)))) // first URL unreachable
	must(fold.SyncWith(must(DialPeer(fold.dev, url))))
	if got := field(t, fold, "antennapod.position", "ep", "ms"); got != "99" {
		t.Fatalf("fold sees %s", got)
	}
}

func TestHTTPRejectsNonMembers(t *testing.T) {
	_, _, _, url := httpPeers(t)
	outsider := must(NewDevice("outsider"))
	peer := must(DialPeer(outsider, url))
	if _, err := peer.List("roster"); err == nil || !strings.Contains(err.Error(), "not a member") {
		t.Fatalf("outsider could list: %v", err)
	}
}

func TestHTTPRejectsBadUploads(t *testing.T) {
	woodear, phone, _, url := httpPeers(t)
	peer := must(DialPeer(phone.dev, url))
	// Garbage under a valid segment path.
	err := peer.Create(segmentPath(phone.dev.ID(), 50), []byte("junk"))
	if err == nil || !strings.Contains(err.Error(), "segment rejected") {
		t.Fatalf("junk accepted: %v", err)
	}
	// A real segment uploaded under the wrong sequence number.
	phone.Set("c", "r", map[string]json.RawMessage{"f": raw(1)})
	ok(t, phone.Flush())
	real := must(phone.store.Read(segmentPath(phone.dev.ID(), phone.ownSeq)))
	err = peer.Create(segmentPath(phone.dev.ID(), 51), real)
	if err == nil || !strings.Contains(err.Error(), "does not match") {
		t.Fatalf("renamed segment accepted: %v", err)
	}
	// Paths outside the layout.
	if _, err := peer.Read("../../etc/passwd"); err == nil {
		t.Fatal("path traversal not rejected")
	}
	if n := len(must(woodear.store.List("logs/" + phone.dev.ID()))); n != 0 {
		t.Fatalf("server stored %d bad files", n)
	}
}

// Compaction over HTTP, as deployed: woodear checkpoints while phones hold
// old segments; phones adopt it, prune, and don't re-send; writes keep flowing.
func TestHTTPCheckpoint(t *testing.T) {
	woodear, phone, fold, url := httpPeers(t)
	for i := 0; i < 5; i++ {
		phone.Set("c", "r", map[string]json.RawMessage{"n": raw(i)})
		ok(t, phone.Flush())
	}
	must(phone.SyncWith(must(DialPeer(phone.dev, url))))
	must(fold.SyncWith(must(DialPeer(fold.dev, url))))
	ok(t, woodear.Checkpoint())

	rep := must(phone.SyncWith(must(DialPeer(phone.dev, url))))
	if rep.Sent != 0 || phone.Uncovered() != 0 {
		t.Fatalf("phone after checkpoint: sent %d, uncovered %d", rep.Sent, phone.Uncovered())
	}
	fold.Set("c", "r", map[string]json.RawMessage{"n": raw(100)})
	must(fold.SyncWith(must(DialPeer(fold.dev, url))))
	must(phone.SyncWith(must(DialPeer(phone.dev, url))))
	if got := field(t, phone, "c", "r", "n"); got != "100" {
		t.Fatalf("phone sees %s after checkpoint + new write", got)
	}
}

// The Bluetooth bridge carries one TCP connection. Sync must work through a
// relay that accepts exactly one connection (it once didn't: the ping's
// connection was discarded and the next request needed a second one).
func TestHTTPSyncOverSingleConnection(t *testing.T) {
	_, phone, _, url := httpPeers(t)
	ln := must(net.Listen("tcp", "127.0.0.1:0"))
	t.Cleanup(func() { ln.Close() })
	target := strings.TrimPrefix(url, "http://")
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		ln.Close() // no second connection, like the bridge
		up, err := net.Dial("tcp", target)
		if err != nil {
			c.Close()
			return
		}
		go func() { io.Copy(up, c); up.Close() }()
		io.Copy(c, up)
		c.Close()
	}()
	phone.Set("c", "r", map[string]json.RawMessage{"v": raw(1)})
	peer := must(DialPeer(phone.dev, "http://"+ln.Addr().String()))
	if _, err := phone.SyncWith(peer); err != nil {
		t.Fatalf("sync over one connection: %v", err)
	}
}
