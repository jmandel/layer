package core

import (
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
)

// A sync with nothing to move asks for each thing once, and its cost doesn't
// grow with the number of roster versions. Every request is a round trip.
func TestIdleSyncAsksOnce(t *testing.T) {
	ds := DirStore{Root: t.TempDir()}
	d := must(NewDevice("d"))
	ld := must(Create(d, ds))
	p := must(NewDevice("p"))
	ok(t, ld.AddDevice(p.Card()))
	for i := 0; i < 8; i++ {
		ok(t, ld.AddDevice(must(NewDevice("x")).Card()))
	}
	ps := DirStore{Root: t.TempDir()}
	must(Replicate(ps, ds))
	lp := must(Open(p, ps, d.ID()))
	srv := NewServer(must(OpenRelay(ds, d.ID())))
	srv.AllowRemote = func(net.IP) bool { return true }
	var mu sync.Mutex
	asked := map[string]int{}
	h := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		asked[r.Method+" "+r.URL.RequestURI()]++
		mu.Unlock()
		srv.ServeHTTP(w, r)
	}))
	defer h.Close()
	lp.Set("c", "1", map[string]json.RawMessage{"v": raw(1)})
	peer := must(DialPeer(p, h.URL))
	must(lp.SyncWith(peer))

	mu.Lock()
	asked = map[string]int{}
	mu.Unlock()
	must(lp.SyncWith(peer))
	files := 0
	for what, n := range asked {
		if n > 1 {
			t.Errorf("asked %d times: %s", n, what)
		}
		if len(what) > 12 && what[:12] == "GET /v1/file" {
			files++
		}
	}
	if files != 1 {
		t.Errorf("read %d files with nothing to move, want only the newest roster", files)
	}
	t.Logf("%d requests", len(asked))
}
