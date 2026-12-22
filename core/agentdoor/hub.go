package agentdoor

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"personal-layer/core"
	"personal-layer/core/feedback"
)

// Hub manages authenticated outbound reverse tunnels from Layer phones.
// It holds no private keys; authentication is performed by core.Server against
// the signed Layer roster before HandleAgentTunnel is called.
type Hub struct {
	mu       sync.RWMutex
	sessions map[string]*PhoneSession // verified device ID -> active session

	// Feedback optionally attaches the local feedback mailbox store to ServeUnix.
	Feedback *feedback.Store

	// Tuning knobs (zero means defaults; tests may shorten them).
	HelloTimeout       time.Duration
	PingInterval       time.Duration
	PongTimeout        time.Duration
	StatusProbeTimeout time.Duration
	Logf               func(format string, args ...any)
}

// NewHub creates an empty agent-door hub.
func NewHub() *Hub {
	return &Hub{
		sessions: map[string]*PhoneSession{},
	}
}

// Default keepalive intervals for the reverse tunnel over Tailscale WireGuard.
// DefaultPingInterval == 0 disables periodic idle pings completely (0 pings/hr);
// `layer phone status` uses an on-demand 1.5s PING probe (DevicesProbed) to verify
// live phone + helper health without burning background radio wakeups.
// Tests or callers may set Hub.PingInterval > 0 to enable periodic server pings.
const (
	DefaultHelloTimeout       = 10 * time.Second
	DefaultPingInterval       = 0 * time.Second
	DefaultPongTimeout        = 15 * time.Second
	DefaultStatusProbeTimeout = 1500 * time.Millisecond
)

func (h *Hub) helloTimeout() time.Duration {
	if h.HelloTimeout > 0 {
		return h.HelloTimeout
	}
	return DefaultHelloTimeout
}

func (h *Hub) pingInterval() time.Duration {
	if h.PingInterval > 0 {
		return h.PingInterval
	}
	return DefaultPingInterval
}

func (h *Hub) pongTimeout() time.Duration {
	if h.PongTimeout > 0 {
		return h.PongTimeout
	}
	return DefaultPongTimeout
}

func (h *Hub) statusProbeTimeout() time.Duration {
	if h.StatusProbeTimeout > 0 {
		return h.StatusProbeTimeout
	}
	return DefaultStatusProbeTimeout
}

func (h *Hub) logf(format string, args ...any) {
	if h.Logf != nil {
		h.Logf(format, args...)
	}
}

// HandleAgentTunnel implements core.AgentTunnelHandler.
// core.Server has already verified IP allowlist, timestamp skew, replay nonce,
// and the roster member's Ed25519 + ML-DSA-65 signature over the request.
func (h *Hub) HandleAgentTunnel(w http.ResponseWriter, r *http.Request, card core.Card) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), UpgradeProtocol) {
		http.Error(w, "upgrade required: "+UpgradeProtocol, http.StatusUpgradeRequired)
		return
	}
	rc := http.NewResponseController(w)
	conn, rw, err := rc.Hijack()
	if err != nil {
		http.Error(w, "hijack failed: "+err.Error(), http.StatusInternalServerError)
		return
	}

	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: " + UpgradeProtocol + "\r\n" +
		"Connection: Upgrade\r\n\r\n"
	if _, err := rw.WriteString(resp); err != nil {
		conn.Close()
		return
	}
	if err := rw.Flush(); err != nil {
		conn.Close()
		return
	}

	_ = conn.SetReadDeadline(time.Now().Add(h.helloTimeout()))
	helloFrame, err := ReadFrame(rw.Reader)
	if err != nil || helloFrame.Type != FrameHello || helloFrame.StreamID != 0 {
		conn.Close()
		return
	}
	var hello HelloPayload
	if err := json.Unmarshal(helloFrame.Payload, &hello); err != nil || hello.Version != ProtocolVersion {
		conn.Close()
		return
	}
	_ = conn.SetReadDeadline(time.Time{})

	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	sess := &PhoneSession{
		card:        card,
		remoteAddr:  host,
		connectedAt: time.Now(),
		conn:        conn,
		reader:      rw.Reader,
		helperReady: hello.HelperReady,
		expiresAtMs: hello.ExpiresAtMs,
		streams:     map[uint32]*Stream{},
		done:         make(chan struct{}),
		pongCh:       make(chan struct{}, 1),
		probeWaiters: map[string]chan struct{}{},
	}

	h.register(sess)
	h.logf("agent-door connected: %s (%s) from %s helper_ready=%v", card.Name, card.ID, host, hello.HelperReady)
	defer func() {
		h.unregister(sess)
		sess.close("phone disconnected")
		h.logf("agent-door disconnected: %s (%s)", card.Name, card.ID)
	}()

	if interval := h.pingInterval(); interval > 0 {
		go sess.keepaliveLoop(interval, h.pongTimeout())
	}
	sess.readLoop()
}

func (h *Hub) register(s *PhoneSession) {
	h.mu.Lock()
	old := h.sessions[s.card.ID]
	h.sessions[s.card.ID] = s
	h.mu.Unlock()
	if old != nil {
		old.close("replaced by newer tunnel connection")
	}
}

func (h *Hub) unregister(s *PhoneSession) {
	h.mu.Lock()
	if h.sessions[s.card.ID] == s {
		delete(h.sessions, s.card.ID)
	}
	h.mu.Unlock()
}

// CloseAll closes every connected phone session (for graceful shutdown / tests).
func (h *Hub) CloseAll() {
	h.mu.Lock()
	list := make([]*PhoneSession, 0, len(h.sessions))
	for _, s := range h.sessions {
		list = append(list, s)
	}
	h.sessions = map[string]*PhoneSession{}
	h.mu.Unlock()
	for _, s := range list {
		s.close("relay shutting down")
	}
}

// Devices returns a snapshot of all currently connected phones sorted by name then ID.
func (h *Hub) Devices() []DeviceInfo {
	h.mu.RLock()
	list := make([]*PhoneSession, 0, len(h.sessions))
	for _, s := range h.sessions {
		list = append(list, s)
	}
	h.mu.RUnlock()

	out := make([]DeviceInfo, 0, len(list))
	for _, s := range list {
		out = append(out, s.Info())
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].DeviceName != out[j].DeviceName {
			return out[i].DeviceName < out[j].DeviceName
		}
		return out[i].DeviceID < out[j].DeviceID
	})
	return out
}

// DevicesProbed sends an on-demand PING probe to every connected phone in parallel
// (bounded by StatusProbeTimeout, default 1.5s) so `layer phone status` is always
// live-accurate without burning background idle pings. Unresponsive sessions are closed.
func (h *Hub) DevicesProbed(ctx context.Context) []DeviceInfo {
	h.mu.RLock()
	list := make([]*PhoneSession, 0, len(h.sessions))
	for _, s := range h.sessions {
		list = append(list, s)
	}
	h.mu.RUnlock()

	if len(list) == 0 {
		return nil
	}

	timeout := h.statusProbeTimeout()
	alive := make([]bool, len(list))
	var wg sync.WaitGroup
	for i, s := range list {
		wg.Add(1)
		go func(idx int, sess *PhoneSession) {
			defer wg.Done()
			alive[idx] = sess.Probe(ctx, timeout)
		}(i, s)
	}
	wg.Wait()

	out := make([]DeviceInfo, 0, len(list))
	for i, s := range list {
		if alive[i] {
			out = append(out, s.Info())
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].DeviceName != out[j].DeviceName {
			return out[i].DeviceName < out[j].DeviceName
		}
		return out[i].DeviceID < out[j].DeviceID
	})
	return out
}

// Resolve selects one connected phone by optional device name or ID (or prefix).
func (h *Hub) Resolve(selector string) (*PhoneSession, error) {
	h.mu.RLock()
	list := make([]*PhoneSession, 0, len(h.sessions))
	for _, s := range h.sessions {
		list = append(list, s)
	}
	h.mu.RUnlock()

	if len(list) == 0 {
		return nil, errors.New("no phone connected (turn on Remote Agent Access in Layer)")
	}
	sel := strings.TrimSpace(selector)
	if sel == "" {
		if len(list) == 1 {
			return list[0], nil
		}
		var names []string
		for _, s := range list {
			names = append(names, fmt.Sprintf("%s (%s)", s.card.Name, s.card.ID))
		}
		sort.Strings(names)
		return nil, fmt.Errorf("multiple phones connected (%s): pass --device NAME", strings.Join(names, ", "))
	}

	// 1. Exact ID or case-insensitive exact name.
	for _, s := range list {
		if s.card.ID == sel || strings.EqualFold(s.card.Name, sel) {
			return s, nil
		}
	}
	// 2. Unique prefix match on ID or name.
	var matches []*PhoneSession
	low := strings.ToLower(sel)
	for _, s := range list {
		if strings.HasPrefix(strings.ToLower(s.card.ID), low) || strings.HasPrefix(strings.ToLower(s.card.Name), low) {
			matches = append(matches, s)
		}
	}
	if len(matches) == 1 {
		return matches[0], nil
	}
	if len(matches) > 1 {
		return nil, fmt.Errorf("device %q is ambiguous (%d matches)", sel, len(matches))
	}
	return nil, fmt.Errorf("phone %q is not connected", sel)
}

// PhoneSession is one phone's active reverse tunnel.
type PhoneSession struct {
	card        core.Card
	remoteAddr  string
	connectedAt time.Time
	conn        net.Conn
	reader      *bufio.Reader

	writeMu sync.Mutex

	mu          sync.Mutex
	helperReady bool
	expiresAtMs int64
	streams     map[uint32]*Stream
	closed      bool
	closeReason string

	nextID atomic.Uint32
	done   chan struct{}
	pongCh chan struct{}

	probeSeq     atomic.Uint64
	probeMu      sync.Mutex
	probeWaiters map[string]chan struct{}
}

// Probe sends a single on-demand FramePing and waits up to timeout for a matching FramePong.
// If the phone does not answer in time (dead TCP, asleep without reply, or dead helper causing
// immediate tunnel close), the session is closed and Probe returns false.
func (s *PhoneSession) Probe(ctx context.Context, timeout time.Duration) bool {
	if ctx == nil {
		ctx = context.Background()
	}
	token := fmt.Sprintf("p%d", s.probeSeq.Add(1))
	ch := make(chan struct{}, 1)
	s.probeMu.Lock()
	s.probeWaiters[token] = ch
	s.probeMu.Unlock()
	defer func() {
		s.probeMu.Lock()
		delete(s.probeWaiters, token)
		s.probeMu.Unlock()
	}()

	if err := s.writeFrame(Frame{Type: FramePing, StreamID: 0, Payload: []byte(token)}); err != nil {
		s.close("status probe write failed: " + err.Error())
		return false
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-ch:
		return true
	case <-s.done:
		return false
	case <-ctx.Done():
		return false
	case <-timer.C:
		s.close("status probe timeout")
		return false
	}
}

func (s *PhoneSession) DeviceID() string   { return s.card.ID }
func (s *PhoneSession) DeviceName() string { return s.card.Name }

// Info returns a snapshot of the session's metadata.
func (s *PhoneSession) Info() DeviceInfo {
	s.mu.Lock()
	defer s.mu.Unlock()
	return DeviceInfo{
		DeviceID:      s.card.ID,
		DeviceName:    s.card.Name,
		HelperReady:   s.helperReady,
		ExpiresAtMs:   s.expiresAtMs,
		ConnectedAtMs: s.connectedAt.UnixMilli(),
		RemoteAddr:    s.remoteAddr,
		ActiveStreams: len(s.streams),
	}
}

func (s *PhoneSession) writeFrame(f Frame) error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	_ = s.conn.SetWriteDeadline(time.Now().Add(30 * time.Second))
	err := WriteFrame(s.conn, f)
	_ = s.conn.SetWriteDeadline(time.Time{})
	return err
}

func (s *PhoneSession) keepaliveLoop(interval, timeout time.Duration) {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-s.done:
			return
		case <-t.C:
			// Drain any stale pong signal before pinging.
			select {
			case <-s.pongCh:
			default:
			}
			if err := s.writeFrame(Frame{Type: FramePing, StreamID: 0}); err != nil {
				s.close("ping write failed: " + err.Error())
				return
			}
			timer := time.NewTimer(timeout)
			select {
			case <-s.done:
				timer.Stop()
				return
			case <-s.pongCh:
				timer.Stop()
			case <-timer.C:
				s.close("keepalive timeout")
				return
			}
		}
	}
}

func (s *PhoneSession) readLoop() {
	for {
		f, err := ReadFrame(s.reader)
		if err != nil {
			return
		}
		// Any valid inbound frame proves liveness.
		select {
		case s.pongCh <- struct{}{}:
		default:
		}
		switch f.Type {
		case FramePing:
			_ = s.writeFrame(Frame{Type: FramePong, StreamID: 0, Payload: f.Payload})
		case FramePong:
			// Already signaled pongCh above; wake any on-demand status probe matching this payload.
			if len(f.Payload) > 0 {
				s.probeMu.Lock()
				if ch := s.probeWaiters[string(f.Payload)]; ch != nil {
					select {
					case ch <- struct{}{}:
					default:
					}
				}
				s.probeMu.Unlock()
			}
		case FrameStatus:
			var st StatusPayload
			if json.Unmarshal(f.Payload, &st) == nil {
				s.mu.Lock()
				s.helperReady = st.HelperReady
				s.expiresAtMs = st.ExpiresAtMs
				s.mu.Unlock()
			}
		case FrameStdout, FrameStderr, FrameClose:
			s.mu.Lock()
			st := s.streams[f.StreamID]
			if f.Type == FrameClose {
				delete(s.streams, f.StreamID)
			}
			s.mu.Unlock()
			if st != nil && !st.deliver(f) {
				// Slow consumer overflowed the stream's event buffer: remove
				// the stream and tell the phone to stop sending without ever
				// blocking the shared readLoop.
				s.removeStream(f.StreamID)
				go func(id uint32) {
					_ = s.writeFrame(Frame{Type: FrameCancel, StreamID: id})
				}(f.StreamID)
			}
		}
	}
}

func (s *PhoneSession) close(reason string) {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	s.closeReason = reason
	streams := make([]*Stream, 0, len(s.streams))
	for _, st := range s.streams {
		streams = append(streams, st)
	}
	s.streams = map[uint32]*Stream{}
	close(s.done)
	s.mu.Unlock()

	_ = s.conn.Close()
	closePayload, _ := json.Marshal(ClosePayload{Exit: 255, Error: reason})
	for _, st := range streams {
		st.deliver(Frame{Type: FrameClose, StreamID: st.id, Payload: closePayload})
	}
}

// OpenStream opens a new multiplexed RPC stream on this phone session.
func (s *PhoneSession) OpenStream(ctx context.Context, req ReqOpenPayload) (*Stream, error) {
	id := s.nextID.Add(1)
	if id == 0 {
		id = s.nextID.Add(1)
	}
	openFrame, err := marshalFrame(FrameReqOpen, id, req)
	if err != nil {
		return nil, err
	}
	st := &Stream{
		sess:   s,
		id:     id,
		events: make(chan Frame, 64),
		done:   make(chan struct{}),
	}

	s.mu.Lock()
	if s.closed {
		reason := s.closeReason
		s.mu.Unlock()
		if reason == "" {
			reason = ErrStreamClosed.Error()
		}
		return nil, errors.New(reason)
	}
	s.streams[id] = st
	s.mu.Unlock()

	if err := s.writeFrame(openFrame); err != nil {
		s.removeStream(id)
		return nil, err
	}

	if ctx != nil && ctx.Done() != nil {
		go func() {
			select {
			case <-st.done:
			case <-ctx.Done():
				st.Cancel()
			}
		}()
	}
	return st, nil
}

func (s *PhoneSession) removeStream(id uint32) {
	s.mu.Lock()
	delete(s.streams, id)
	s.mu.Unlock()
}

// Stream is one active command/install/push/pull RPC over a PhoneSession.
type Stream struct {
	sess *PhoneSession
	id   uint32

	events chan Frame

	mu     sync.Mutex
	closed bool
	done   chan struct{}
}

func (st *Stream) ID() uint32 { return st.id }

// deliver enqueues f onto st.events without ever blocking. It returns false if
// a data frame overflowed a full buffer and caused the stream to be closed.
func (st *Stream) deliver(f Frame) bool {
	st.mu.Lock()
	if st.closed {
		st.mu.Unlock()
		return true
	}
	if f.Type == FrameClose {
		st.closed = true
		close(st.done)
		st.enqueueCloseLocked(f)
		close(st.events)
		st.mu.Unlock()
		return true
	}
	select {
	case st.events <- f:
		st.mu.Unlock()
		return true
	default:
		st.closed = true
		close(st.done)
		payload, _ := json.Marshal(ClosePayload{Exit: 255, Error: "stream output buffer overflow (slow reader)"})
		st.enqueueCloseLocked(Frame{Type: FrameClose, StreamID: st.id, Payload: payload})
		close(st.events)
		st.mu.Unlock()
		return false
	}
}

// enqueueCloseLocked delivers a terminal FrameClose without blocking. If the
// buffer is full, it drops one buffered frame to make room. Caller holds st.mu.
func (st *Stream) enqueueCloseLocked(f Frame) {
	select {
	case st.events <- f:
		return
	default:
	}
	select {
	case <-st.events:
	default:
	}
	select {
	case st.events <- f:
	default:
	}
}

// Events returns the ordered channel of STDOUT, STDERR, and terminal CLOSE frames.
func (st *Stream) Events() <-chan Frame { return st.events }

// WriteStdin sends raw bytes to the remote stream's stdin / upload body.
func (st *Stream) WriteStdin(p []byte) error {
	for len(p) > 0 {
		n := len(p)
		if n > StreamChunkSize {
			n = StreamChunkSize
		}
		chunk := make([]byte, n)
		copy(chunk, p[:n])
		if err := st.sess.writeFrame(Frame{Type: FrameStdin, StreamID: st.id, Payload: chunk}); err != nil {
			return err
		}
		p = p[n:]
	}
	return nil
}

// CloseStdin signals EOF on stdin / upload body.
func (st *Stream) CloseStdin() error {
	return st.sess.writeFrame(Frame{Type: FrameStdinEOF, StreamID: st.id})
}

// Cancel terminates an in-flight stream on the phone.
func (st *Stream) Cancel() {
	st.mu.Lock()
	if st.closed {
		st.mu.Unlock()
		return
	}
	st.closed = true
	close(st.done)
	close(st.events)
	st.mu.Unlock()

	st.sess.removeStream(st.id)
	_ = st.sess.writeFrame(Frame{Type: FrameCancel, StreamID: st.id})
}

// Close ensures stream cleanup when the caller finishes.
func (st *Stream) Close() {
	st.mu.Lock()
	already := st.closed
	if !already {
		st.closed = true
		close(st.done)
		close(st.events)
	}
	st.mu.Unlock()
	st.sess.removeStream(st.id)
}
