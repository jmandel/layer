package agentdoor

import (
	"bufio"
	"context"
	"net"
	"testing"
	"time"
)

// One local client stops reading (e.g. `layer phone logcat | less`) while the
// phone keeps sending; another client's probe must still succeed and the tunnel
// must stay alive.
func TestReviewSlowReaderStallsTunnel(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()

	s := &PhoneSession{
		conn:         a,
		reader:       bufio.NewReader(a),
		streams:      map[uint32]*Stream{},
		done:         make(chan struct{}),
		pongCh:       make(chan struct{}, 1),
		probeWaiters: map[string]chan struct{}{},
	}
	go s.readLoop()
	defer s.close("test done")

	pings := make(chan Frame, 10)
	cancels := make(chan uint32, 10)
	go func() {
		defer close(pings)
		for {
			f, err := ReadFrame(b)
			if err != nil {
				return
			}
			switch f.Type {
			case FramePing:
				pings <- f
			case FrameCancel:
				cancels <- f.StreamID
			}
		}
	}()

	st, err := s.OpenStream(context.Background(), ReqOpenPayload{Op: "exec"})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for i := 0; i < 200; i++ { // nobody reads st.Events()
			if WriteFrame(b, Frame{Type: FrameStdout, StreamID: st.ID(), Payload: []byte("line")}) != nil {
				return
			}
			select {
			case p, ok := <-pings:
				if !ok {
					return
				}
				if WriteFrame(b, Frame{Type: FramePong, Payload: p.Payload}) != nil {
					return
				}
			default:
			}
		}
		// Keep answering pings like a real phone after the burst finishes.
		for p := range pings {
			if WriteFrame(b, Frame{Type: FramePong, Payload: p.Payload}) != nil {
				return
			}
		}
	}()

	time.Sleep(300 * time.Millisecond)
	alive := s.Probe(context.Background(), 1500*time.Millisecond)
	select {
	case <-s.done:
		t.Fatalf("probe alive=%v; tunnel closed: %s", alive, s.closeReason)
	default:
		if !alive {
			t.Fatalf("probe returned alive=false")
		}
	}

	// The overflowing stream should have triggered a FrameCancel to the phone.
	select {
	case sid := <-cancels:
		if sid != st.ID() {
			t.Fatalf("cancelled stream %d, want %d", sid, st.ID())
		}
	case <-time.After(time.Second):
		t.Fatal("expected FrameCancel for overflowing stream")
	}
}

// Closing a session must never block even when an active stream's event buffer
// is completely full and unread.
func TestCloseDoesNotBlockOnFullStream(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()

	// Drain b so OpenStream's writeFrame succeeds.
	go func() {
		for {
			if _, err := ReadFrame(b); err != nil {
				return
			}
		}
	}()

	s := &PhoneSession{
		conn:         a,
		reader:       bufio.NewReader(a),
		streams:      map[uint32]*Stream{},
		done:         make(chan struct{}),
		pongCh:       make(chan struct{}, 1),
		probeWaiters: map[string]chan struct{}{},
	}
	st, err := s.OpenStream(context.Background(), ReqOpenPayload{Op: "exec"})
	if err != nil {
		t.Fatal(err)
	}
	// Fill st.events to exact capacity without overflowing.
	for i := 0; i < cap(st.events); i++ {
		if !st.deliver(Frame{Type: FrameStdout, StreamID: st.ID(), Payload: []byte("x")}) {
			t.Fatalf("unexpected overflow at frame %d", i)
		}
	}

	closed := make(chan struct{})
	go func() {
		s.close("peer disappeared")
		close(closed)
	}()

	select {
	case <-closed:
	case <-time.After(time.Second):
		t.Fatal("PhoneSession.close blocked on full stream events buffer")
	}

	// Draining st.Events() must end cleanly with a terminal FrameClose.
	var gotClose bool
	for f := range st.Events() {
		if f.Type == FrameClose {
			gotClose = true
		}
	}
	if !gotClose {
		t.Fatal("expected terminal FrameClose after session close")
	}
}
