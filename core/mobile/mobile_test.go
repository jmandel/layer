package mobile

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"personal-layer/core"
)

func TestSyncPeersDoesNotBlockLocalOps(t *testing.T) {
	// 1. Create a relay/peer device and a phone device on the same roster.
	peerDev, err := core.NewDevice("woodear")
	if err != nil {
		t.Fatalf("NewDevice peer: %v", err)
	}
	phoneSecret, err := NewDeviceSecret("fold")
	if err != nil {
		t.Fatalf("NewDeviceSecret phone: %v", err)
	}
	phoneDev, err := core.LoadDevice(phoneSecret)
	if err != nil {
		t.Fatalf("LoadDevice phone: %v", err)
	}

	peerStore := core.DirStore{Root: filepath.Join(t.TempDir(), "peer-store")}
	peerLayer, err := core.Create(peerDev, peerStore)
	if err != nil {
		t.Fatalf("Create peer layer: %v", err)
	}
	if err := peerLayer.AddDevice(phoneDev.Card()); err != nil {
		t.Fatalf("AddDevice: %v", err)
	}
	peerLayer.Set("notes", "from-peer-1", map[string]json.RawMessage{
		"title": json.RawMessage(`"hello from woodear"`),
	})
	if err := peerLayer.Flush(); err != nil {
		t.Fatalf("peer Flush: %v", err)
	}

	// 2. Wrap the peer HTTP server so /v1/list delays 500 ms once armed.
	var slowArmed atomic.Bool
	inFlight := make(chan struct{}, 1)
	peerSrv := core.NewServer(peerLayer)
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if slowArmed.Load() && r.URL.Path == "/v1/list" {
			select {
			case inFlight <- struct{}{}:
			default:
			}
			time.Sleep(500 * time.Millisecond)
		}
		peerSrv.ServeHTTP(w, r)
	}))
	defer ts.Close()

	// 3. Open the mobile Node (initial first sync while server is fast).
	home := t.TempDir()
	node, err := OpenNode(home, phoneSecret, peerDev.ID(), ts.URL)
	if err != nil {
		t.Fatalf("OpenNode: %v", err)
	}
	if got := node.Get("notes", "from-peer-1"); !strings.Contains(got, "hello from woodear") {
		t.Fatalf("expected initial peer record, got %q", got)
	}

	// Write another record on the peer so the slow sync actually receives data.
	peerLayer.Set("notes", "from-peer-2", map[string]json.RawMessage{
		"title": json.RawMessage(`"second record"`),
	})
	if err := peerLayer.Flush(); err != nil {
		t.Fatalf("peer Flush 2: %v", err)
	}

	// Arm the 500 ms network stall and start SyncPeers in the background.
	slowArmed.Store(true)
	type syncRes struct {
		report string
		err    error
		dur    time.Duration
	}
	done := make(chan syncRes, 1)
	go func() {
		start := time.Now()
		rep, err := node.SyncPeers(ts.URL)
		done <- syncRes{rep, err, time.Since(start)}
	}()

	// Wait until SyncPeers is genuinely blocked on the slow HTTP request.
	select {
	case <-inFlight:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for slow peer request to enter handler")
	}

	// 4. While SyncPeers is in flight over the slow network, hammer local
	// reads and writes concurrently. A call that waited for the network would
	// take about the 500 ms each request stalls; half that leaves room for a
	// slow disk, since Flush syncs its file.
	const maxLocalLatency = 250 * time.Millisecond
	var wg sync.WaitGroup
	errCh := make(chan error, 32)

	measure := func(name string, fn func() error) {
		t0 := time.Now()
		err := fn()
		dt := time.Since(t0)
		if err != nil {
			errCh <- err
			return
		}
		if dt > maxLocalLatency {
			t.Errorf("%s took %v while SyncPeers was in flight (want < %v)", name, dt, maxLocalLatency)
		}
	}

	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			measure("Get", func() error {
				if g := node.Get("notes", "from-peer-1"); !strings.Contains(g, "hello from woodear") {
					t.Errorf("unexpected Get result: %q", g)
				}
				return nil
			})
			measure("IDs", func() error {
				if ids := node.IDs("notes"); !strings.Contains(ids, "from-peer-1") {
					t.Errorf("unexpected IDs result: %q", ids)
				}
				return nil
			})
			measure("Deleted", func() error {
				_ = node.Deleted("notes")
				return nil
			})
			measure("Collections", func() error {
				_ = node.Collections()
				return nil
			})
			measure("Status", func() error {
				_ = node.Status()
				return nil
			})
		}(i)
	}

	wg.Add(1)
	go func() {
		defer wg.Done()
		measure("Set", func() error {
			return node.Set("notes", "local-during-sync", `{"title":"written mid-sync"}`)
		})
		measure("Flush", func() error {
			return node.Flush()
		})
	}()

	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("local op error during SyncPeers: %v", err)
	}

	// 5. Wait for SyncPeers to complete and verify it took >= 500 ms and
	// delivered the peer's new record without clobbering our local write.
	res := <-done
	if res.err != nil {
		t.Fatalf("SyncPeers failed: %v", res.err)
	}
	if res.dur < 500*time.Millisecond {
		t.Fatalf("expected SyncPeers to take >= 500ms, took %v", res.dur)
	}
	if got := node.Get("notes", "from-peer-2"); !strings.Contains(got, "second record") {
		t.Fatalf("expected peer-2 record after sync, got %q", got)
	}
	if got := node.Get("notes", "local-during-sync"); !strings.Contains(got, "written mid-sync") {
		t.Fatalf("expected local mid-sync write to persist, got %q", got)
	}
	t.Logf("SyncPeers completed in %v (%s) while concurrent local ops stayed < %v", res.dur, res.report, maxLocalLatency)
}
