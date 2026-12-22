package core

import (
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// An address that accepts and never answers, like home's from elsewhere, must
// not hold up one that works; and one that works is preferred in order.
func TestDialPeerDoesntWaitForADeadAddress(t *testing.T) {
	dev := must(NewDevice("d"))
	silent := must(net.Listen("tcp", "127.0.0.1:0"))
	defer silent.Close()
	good := func() string {
		s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
		t.Cleanup(s.Close)
		return s.URL
	}
	a, b := good(), good()
	start := time.Now()
	if p := must(DialPeer(dev, "http://"+silent.Addr().String(), a)); p.Base != a {
		t.Fatalf("got %s", p.Base)
	}
	if took := time.Since(start); took > time.Second {
		t.Fatalf("took %v", took)
	}
	if p := must(DialPeer(dev, a, b)); p.Base != a {
		t.Fatal("didn't prefer the first")
	}
	if p := must(DialPeer(dev, "http://127.0.0.1:1", b)); p.Base != b {
		t.Fatal("didn't go on after a refusal")
	}
	if _, err := DialPeer(dev, "http://127.0.0.1:1"); err == nil {
		t.Fatal("want an error")
	}
	if _, err := DialPeer(dev); err == nil {
		t.Fatal("want an error with no addresses")
	}
}
