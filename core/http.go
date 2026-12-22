package core

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"sync"
	"time"

	"personal-layer/core/feedback"
)

// Peer sync over HTTP. Every request is signed by a roster member's device
// keys (Ed25519 + ML-DSA-65), so only member devices can list, read or add
// files. A server with a device key (a phone over Bluetooth) verifies uploaded
// roster versions and segments before storing them, so a bad file can't block
// anyone's sync. A keyless relay (OpenRelay; `layer serve` on woodear) still
// verifies roster versions, but stores segments and checkpoints from known,
// non-removed roster authors unread; every device verifies what it reads.
//
//   GET    /v1/ping                unsigned liveness check
//   GET    /v1/list?dir=<dir>      JSON array of names
//   GET    /v1/file?path=<path>    file bytes
//   PUT    /v1/file?path=<path>    create-only; 409 if it exists
//   DELETE /v1/file?path=<path>    segment or checkpoint; only from Server.Owner

const (
	maxFile   = 16 << 20
	clockSkew = 5 * time.Minute
)

var (
	dirRe     = regexp.MustCompile(`^(roster|logs|logs/[0-9a-f]{16}|checkpoints|checkpoints/[0-9a-f]{16})$`)
	ckptRe    = regexp.MustCompile(`^checkpoints/([0-9a-f]{16})/(\d{10})\.ckpt$`)
	rosterRe  = regexp.MustCompile(`^roster/(\d{6})\.json$`)
	segmentRe = regexp.MustCompile(`^logs/([0-9a-f]{16})/(\d{10})\.seg$`)
)

func requestMessage(method, target, when string, body []byte) []byte {
	h := sha256.Sum256(body)
	return []byte("request\x00" + method + "\x00" + target + "\x00" + when + "\x00" + hex.EncodeToString(h[:]))
}

// SignHTTP signs an HTTP request (method, RequestURI, unix-ms timestamp, body)
// using this device's Ed25519 + ML-DSA-65 keys, matching Server.authenticate.
func (d *Device) SignHTTP(method, target, when string, body []byte) ([]byte, error) {
	return d.sign(requestMessage(method, target, when, body))
}

// AgentTunnelHandler handles an authenticated reverse-tunnel HTTP Upgrade on
// /v1/agent-tunnel. card is the cryptographically verified roster member card.
type AgentTunnelHandler interface {
	HandleAgentTunnel(w http.ResponseWriter, r *http.Request, card Card)
}

// Server serves a member device's local copy to its other devices.
type Server struct {
	mu sync.Locker // guards l; shared with other users of the same Layer
	l  *Layer
	// AllowRemote filters by client address; nil allows loopback, private
	// LAN ranges and Tailscale (100.64.0.0/10) only.
	AllowRemote func(net.IP) bool
	// Owner is the device allowed to delete segments and checkpoints (the
	// relay's own device, pruning what its checkpoints cover). Empty: nobody.
	Owner string
	// AgentTunnel handles authenticated outbound phone tunnels on /v1/agent-tunnel.
	AgentTunnel AgentTunnelHandler
	// Feedback holds the optional feedback mailbox store served on /v1/feedback.
	// Nil disables the endpoint (returns 404), e.g. on phones.
	Feedback *feedback.Store

	replayMu sync.Mutex
	replays  map[string]time.Time // prevents replaying a captured tunnel Upgrade or feedback request within clockSkew
}

func NewServer(l *Layer) *Server { return &Server{l: l, mu: &sync.Mutex{}} }

// NewServerWithLock serves l, taking mu around each request so other code
// (e.g. the Android app) can use the same Layer concurrently.
func NewServerWithLock(l *Layer, mu sync.Locker) *Server { return &Server{l: l, mu: mu} }

var tailnet = &net.IPNet{IP: net.IP{100, 64, 0, 0}, Mask: net.CIDRMask(10, 32)}

func defaultAllow(ip net.IP) bool {
	return ip.IsLoopback() || ip.IsPrivate() || tailnet.Contains(ip)
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	allow := s.AllowRemote
	if allow == nil {
		allow = defaultAllow
	}
	if ip := net.ParseIP(host); ip == nil || !allow(ip) {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	if r.URL.Path == "/v1/ping" {
		io.WriteString(w, "layer\n")
		return
	}
	if r.Method == http.MethodPost && r.URL.Path == "/v1/agent-tunnel" {
		s.serveAgentTunnel(w, r)
		return
	}
	if r.URL.Path == "/v1/feedback" || r.URL.Path == "/v1/feedback/attachments" {
		s.serveFeedback(w, r)
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, maxFile+1))
	if err != nil || len(body) > maxFile {
		http.Error(w, "body too large", http.StatusRequestEntityTooLarge)
		return
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	// Pick up roster changes made by the CLI on this machine.
	if err := s.l.syncRoster(); err != nil {
		http.Error(w, "server roster: "+err.Error(), http.StatusInternalServerError)
		return
	}
	if err := s.authenticate(r, body); err != nil {
		http.Error(w, "unauthorized: "+err.Error(), http.StatusUnauthorized)
		return
	}
	q := r.URL.Query()
	switch {
	case r.Method == http.MethodGet && r.URL.Path == "/v1/list":
		dir := q.Get("dir")
		if !dirRe.MatchString(dir) {
			http.Error(w, "bad dir", http.StatusBadRequest)
			return
		}
		names, err := s.l.store.List(dir)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		if names == nil {
			names = []string{}
		}
		json.NewEncoder(w).Encode(names)
	case r.Method == http.MethodGet && r.URL.Path == "/v1/file":
		p := q.Get("path")
		if !rosterRe.MatchString(p) && !segmentRe.MatchString(p) && !ckptRe.MatchString(p) {
			http.Error(w, "bad path", http.StatusBadRequest)
			return
		}
		data, err := s.l.store.Read(p)
		if err != nil {
			http.Error(w, "not found", http.StatusNotFound)
			return
		}
		w.Write(data)
	case r.Method == http.MethodDelete && r.URL.Path == "/v1/file":
		p := q.Get("path")
		if s.Owner == "" || r.Header.Get("X-Layer-Device") != s.Owner {
			http.Error(w, "only the owner device may delete", http.StatusForbidden)
			return
		}
		rm, ok := s.l.store.(Remover)
		if !ok || (!segmentRe.MatchString(p) && !ckptRe.MatchString(p)) {
			http.Error(w, "bad path", http.StatusBadRequest)
			return
		}
		if err := rm.Remove(p); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	case r.Method == http.MethodPut && r.URL.Path == "/v1/file":
		status, err := s.accept(q.Get("path"), body)
		if err != nil {
			http.Error(w, err.Error(), status)
			return
		}
		w.WriteHeader(http.StatusCreated)
	default:
		http.Error(w, "not found", http.StatusNotFound)
	}
}

func (s *Server) serveAgentTunnel(w http.ResponseWriter, r *http.Request) {
	if s.AgentTunnel == nil {
		http.Error(w, "agent tunnel not enabled", http.StatusNotFound)
		return
	}
	s.mu.Lock()
	if err := s.l.syncRoster(); err != nil {
		s.mu.Unlock()
		http.Error(w, "server roster: "+err.Error(), http.StatusInternalServerError)
		return
	}
	if err := s.authenticate(r, nil); err != nil {
		s.mu.Unlock()
		http.Error(w, "unauthorized: "+err.Error(), http.StatusUnauthorized)
		return
	}
	card, ok := s.l.roster.member(r.Header.Get("X-Layer-Device"))
	s.mu.Unlock()
	if !ok {
		http.Error(w, "unauthorized: not a member device", http.StatusUnauthorized)
		return
	}
	// Reject replayed tunnel upgrade requests within the clockSkew window.
	replayKey := card.ID + "\x00" + r.Header.Get("X-Layer-Time") + "\x00" + r.URL.RequestURI()
	if !s.claimReplayKey(replayKey) {
		http.Error(w, "unauthorized: replayed tunnel request", http.StatusUnauthorized)
		return
	}
	s.AgentTunnel.HandleAgentTunnel(w, r, card)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeJSONError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

// serveFeedback handles /v1/feedback and /v1/feedback/attachments BEFORE the
// 16 MiB body read and without holding s.mu across mailbox disk I/O.
func (s *Server) serveFeedback(w http.ResponseWriter, r *http.Request) {
	if s.Feedback == nil {
		http.Error(w, "feedback mailbox not enabled", http.StatusNotFound)
		return
	}
	w.Header().Set("X-Layer-Feedback", "enabled")

	isAttRoute := r.URL.Path == "/v1/feedback/attachments"
	if isAttRoute {
		if r.Method != http.MethodDelete {
			writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
			return
		}
	} else {
		switch r.Method {
		case http.MethodPost, http.MethodGet, http.MethodDelete:
		default:
			writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
			return
		}
	}

	nonce := r.URL.Query().Get("nonce")
	if nonce == "" || len(nonce) > 64 {
		writeJSONError(w, http.StatusBadRequest, "missing or invalid nonce")
		return
	}

	rc := http.NewResponseController(w)
	_ = rc.SetReadDeadline(time.Now().Add(15 * time.Second))
	r.Body = http.MaxBytesReader(w, r.Body, feedback.MaxRequestBodyBytes)
	body, err := io.ReadAll(r.Body)
	if err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeJSONError(w, http.StatusRequestEntityTooLarge, "body too large")
			return
		}
		writeJSONError(w, http.StatusBadRequest, "failed to read request body")
		return
	}

	// Hold s.mu ONLY for roster sync + signature verification.
	s.mu.Lock()
	if err := s.l.syncRoster(); err != nil {
		s.mu.Unlock()
		writeJSONError(w, http.StatusInternalServerError, "server roster: "+err.Error())
		return
	}
	if err := s.authenticate(r, body); err != nil {
		s.mu.Unlock()
		writeJSONError(w, http.StatusUnauthorized, "unauthorized: "+err.Error())
		return
	}
	card, ok := s.l.roster.member(r.Header.Get("X-Layer-Device"))
	s.mu.Unlock()
	if !ok {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized: not a member device")
		return
	}

	// Reject replayed feedback requests within the clockSkew window.
	replayKey := "fb\x00" + card.ID + "\x00" + nonce
	if !s.claimReplayKey(replayKey) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized: replayed feedback request")
		return
	}

	if isAttRoute {
		id := r.URL.Query().Get("id")
		err := s.Feedback.DeleteAttachments(id)
		switch {
		case err == nil:
			writeJSON(w, http.StatusOK, map[string]any{"id": id, "hasAttachments": false})
		case errors.Is(err, feedback.ErrInvalidID):
			writeJSONError(w, http.StatusBadRequest, err.Error())
		case errors.Is(err, feedback.ErrDeleted):
			writeJSON(w, http.StatusGone, map[string]string{"id": id, "status": "deleted"})
		case errors.Is(err, feedback.ErrNotFound):
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "not found", "id": id})
		default:
			writeJSONError(w, http.StatusInternalServerError, err.Error())
		}
		return
	}

	switch r.Method {
	case http.MethodPost:
		var peek struct {
			ID         string `json:"id"`
			AppPackage string `json:"appPackage"`
		}
		_ = json.Unmarshal(body, &peek)
		res, err := s.Feedback.Submit(card.ID, body)
		switch {
		case err == nil:
			status := http.StatusCreated
			if res.Duplicate {
				status = http.StatusOK
			}
			writeJSON(w, status, res)
		case errors.Is(err, feedback.ErrInvalidID), errors.Is(err, feedback.ErrInvalidRequest):
			writeJSONError(w, http.StatusBadRequest, err.Error())
		case errors.Is(err, feedback.ErrAttachmentDisallowed):
			writeJSON(w, http.StatusUnprocessableEntity, map[string]string{
				"error":      err.Error(),
				"appPackage": peek.AppPackage,
			})
		case errors.Is(err, feedback.ErrConflict):
			writeJSON(w, http.StatusConflict, map[string]string{"error": "conflict", "id": peek.ID})
		case errors.Is(err, feedback.ErrDeleted):
			writeJSON(w, http.StatusGone, map[string]string{"id": peek.ID, "status": "deleted"})
		case errors.Is(err, feedback.ErrQuotaExceeded):
			writeJSONError(w, http.StatusInsufficientStorage, "mailbox storage quota exceeded")
		default:
			writeJSONError(w, http.StatusInternalServerError, err.Error())
		}
	case http.MethodGet:
		items, err := s.Feedback.List(false)
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		if items == nil {
			items = []feedback.RecordMeta{}
		}
		writeJSON(w, http.StatusOK, map[string]any{"items": items})
	case http.MethodDelete:
		id := r.URL.Query().Get("id")
		err := s.Feedback.Delete(id)
		switch {
		case err == nil:
			w.WriteHeader(http.StatusNoContent)
		case errors.Is(err, feedback.ErrInvalidID):
			writeJSONError(w, http.StatusBadRequest, err.Error())
		default:
			writeJSONError(w, http.StatusInternalServerError, err.Error())
		}
	}
}

func (s *Server) claimReplayKey(key string) bool {
	s.replayMu.Lock()
	defer s.replayMu.Unlock()
	now := time.Now()
	if s.replays == nil {
		s.replays = map[string]time.Time{}
	}
	for k, exp := range s.replays {
		if now.After(exp) {
			delete(s.replays, k)
		}
	}
	if _, seen := s.replays[key]; seen {
		return false
	}
	s.replays[key] = now.Add(2 * clockSkew)
	return true
}

func (s *Server) authenticate(r *http.Request, body []byte) error {
	dev := r.Header.Get("X-Layer-Device")
	when := r.Header.Get("X-Layer-Time")
	sig, err := base64.StdEncoding.DecodeString(r.Header.Get("X-Layer-Sig"))
	if err != nil {
		return errors.New("bad signature encoding")
	}
	card, ok := s.l.roster.member(dev)
	if !ok {
		return errors.New("not a member device")
	}
	ms, err := strconv.ParseInt(when, 10, 64)
	if err != nil {
		return errors.New("bad time")
	}
	if d := time.Since(time.UnixMilli(ms)); d > clockSkew || d < -clockSkew {
		return errors.New("request time too far from server clock")
	}
	return card.verify(requestMessage(r.Method, r.URL.RequestURI(), when, body), sig)
}

// accept verifies an uploaded file, then stores it create-only.
func (s *Server) accept(p string, data []byte) (int, error) {
	l := s.l
	if m := rosterRe.FindStringSubmatch(p); m != nil {
		v, _ := strconv.Atoi(m[1])
		if v <= l.roster.Version {
			if have, err := l.store.Read(p); err == nil && bytes.Equal(have, data) {
				return http.StatusConflict, ErrExists
			}
			return http.StatusConflict, fmt.Errorf("%w (%s)", ErrRosterFork, p)
		}
		if v != l.roster.Version+1 {
			return http.StatusBadRequest, fmt.Errorf("roster v%d but server has v%d", v, l.roster.Version)
		}
		if _, err := openRoster(data, l.roster, l.pinned); err != nil {
			return http.StatusBadRequest, err
		}
		if err := l.store.Create(p, data); err != nil {
			return http.StatusConflict, err
		}
		return 0, l.syncRoster()
	}
	if m := ckptRe.FindStringSubmatch(p); m != nil {
		if l.dropped[p] {
			return 0, nil // already folded into a newer checkpoint here; nothing to keep
		}
		seq, _ := strconv.Atoi(m[2])
		_, err := l.openCheckpoint(data, m[1], seq)
		if errors.Is(err, errNotForUs) && l.dev == nil {
			err = l.relayableCheckpoint(m[1], seq)
		}
		if err != nil {
			return http.StatusBadRequest, fmt.Errorf("checkpoint rejected: %w", err)
		}
		if err := l.store.Create(p, data); err != nil {
			return http.StatusConflict, err
		}
		return 0, l.Sync()
	}
	if m := segmentRe.FindStringSubmatch(p); m != nil {
		seq, _ := strconv.Atoi(m[2])
		if seq <= l.covered[m[1]] {
			return 0, nil // covered by a checkpoint here: accept, don't keep
		}
		_, err := l.openSegment(data, m[1], seq)
		if errors.Is(err, errNotForUs) {
			// Keyless relay, or written before this server's device joined:
			// can't verify it here, but members that read it will.
			err = l.relayable(m[1], seq)
		}
		if err != nil {
			return http.StatusBadRequest, fmt.Errorf("segment rejected: %w", err)
		}
		if err := l.store.Create(p, data); err != nil {
			return http.StatusConflict, err
		}
		return 0, nil
	}
	return http.StatusBadRequest, errors.New("bad path")
}

// relayable says whether a segment this server can't read may be stored for
// others: its author must be a known device, and a removed device only up to
// its segment cutoff.
func (l *Layer) relayable(author string, seq int) error {
	if _, known := l.cards[author]; !known {
		return errors.New("author is not a known device")
	}
	if last, removed := l.roster.Removed[author]; removed && (seq == 0 || seq > last) {
		return errors.New("author was removed")
	}
	return nil
}

// relayableCheckpoint says whether a checkpoint a keyless relay can't read may
// be stored for others: its author must be a known device, and a removed device
// only up to its pre-removal checkpoint cutoff.
func (l *Layer) relayableCheckpoint(author string, seq int) error {
	if _, known := l.cards[author]; !known {
		return errors.New("author is not a known device")
	}
	if _, removed := l.roster.Removed[author]; removed {
		if lastCkpt := l.roster.RemovedCheckpoints[author]; seq <= 0 || seq > lastCkpt {
			return errors.New("author was removed")
		}
	}
	return nil
}

// HTTPStore is a remote peer's copy, as a Store for Replicate.
type HTTPStore struct {
	Base   string
	dev    *Device
	client *http.Client
}

// DialPeer returns the first of urls to answer a ping. They're in order of
// preference: each gets a short head start on the next, or none if it has
// already failed, so an address that only works at home costs nothing away.
func DialPeer(dev *Device, urls ...string) (*HTTPStore, error) {
	type answer struct {
		peer *HTTPStore
		err  error
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	answers := make(chan answer, len(urls))
	var errs []error
	next, waiting := 0, 0
	for next < len(urls) || waiting > 0 {
		var headStart <-chan time.Time
		if next < len(urls) {
			u := urls[next]
			next++
			waiting++
			go func() {
				peer, err := ping(ctx, dev, u)
				answers <- answer{peer, err}
			}()
			if next < len(urls) {
				headStart = time.After(peerHeadStart)
			}
		}
		select {
		case a := <-answers:
			waiting--
			if a.err == nil {
				go func(left int) { // any that answer too late
					for range left {
						(<-answers).peer.CloseIdleConnections()
					}
				}(waiting)
				return a.peer, nil
			}
			errs = append(errs, a.err)
		case <-headStart:
		}
	}
	return nil, fmt.Errorf("no peer reachable: %w", errors.Join(errs...))
}

const peerHeadStart = 200 * time.Millisecond

// ping connects to u and waits up to 2 seconds for an answer.
func ping(ctx context.Context, dev *Device, u string) (*HTTPStore, error) {
	// One connection per peer: the Bluetooth bridge carries a single stream,
	// so every request (ping included) must reuse the same connection.
	client := &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{MaxConnsPerHost: 1}}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u+"/v1/ping", nil)
	if err != nil {
		return nil, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	// Drain and close before cancelling: cancelling first makes the
	// transport discard the connection, and the next request would need
	// a second one, which the Bluetooth bridge can't carry.
	io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		client.CloseIdleConnections()
		return nil, fmt.Errorf("%s: %s", u, resp.Status)
	}
	return &HTTPStore{Base: u, dev: dev, client: client}, nil
}

// CloseIdleConnections closes any idle keep-alive connections held by this peer's HTTP transport.
func (h *HTTPStore) CloseIdleConnections() {
	if h != nil && h.client != nil {
		h.client.CloseIdleConnections()
	}
}

// Do sends a signed HTTP request to this peer using the device's Ed25519 + ML-DSA-65
// keys and returns the HTTP status code, response body, and response headers.
func (h *HTTPStore) Do(method, target string, body []byte) (int, []byte, http.Header, error) {
	when := strconv.FormatInt(time.Now().UnixMilli(), 10)
	sig, err := h.dev.sign(requestMessage(method, target, when, body))
	if err != nil {
		return 0, nil, nil, err
	}
	req, err := http.NewRequest(method, h.Base+target, bytes.NewReader(body))
	if err != nil {
		return 0, nil, nil, err
	}
	req.Header.Set("X-Layer-Device", h.dev.ID())
	req.Header.Set("X-Layer-Time", when)
	req.Header.Set("X-Layer-Sig", base64.StdEncoding.EncodeToString(sig))
	if method == http.MethodPost && len(body) > 0 {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := h.client.Do(req)
	if err != nil {
		return 0, nil, nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxFile+1))
	return resp.StatusCode, data, resp.Header.Clone(), err
}

func (h *HTTPStore) do(method, target string, body []byte) ([]byte, int, error) {
	code, data, _, err := h.Do(method, target, body)
	return data, code, err
}

func (h *HTTPStore) List(dir string) ([]string, error) {
	data, code, err := h.do(http.MethodGet, "/v1/list?dir="+url.QueryEscape(dir), nil)
	if err != nil {
		return nil, err
	}
	if code != http.StatusOK {
		return nil, fmt.Errorf("list %s: %d %s", dir, code, bytes.TrimSpace(data))
	}
	var names []string
	return names, json.Unmarshal(data, &names)
}

func (h *HTTPStore) Read(path string) ([]byte, error) {
	data, code, err := h.do(http.MethodGet, "/v1/file?path="+url.QueryEscape(path), nil)
	if err != nil {
		return nil, err
	}
	if code != http.StatusOK {
		return nil, fmt.Errorf("read %s: %d %s", path, code, bytes.TrimSpace(data))
	}
	return data, nil
}

func (h *HTTPStore) Create(path string, data []byte) error {
	msg, code, err := h.do(http.MethodPut, "/v1/file?path="+url.QueryEscape(path), data)
	if err != nil {
		return err
	}
	switch {
	case code == http.StatusCreated:
		return nil
	case code == http.StatusConflict && bytes.Contains(msg, []byte("forked")):
		return fmt.Errorf("%w (%s)", ErrRosterFork, path)
	case code == http.StatusConflict:
		return ErrExists
	}
	return fmt.Errorf("put %s: %d %s", path, code, bytes.TrimSpace(msg))
}

// Remove deletes a segment or checkpoint from the peer's copy. Only the peer's
// owner device may (a keyless relay pruning for its own device); compaction
// calls it through Layer.prune when the Layer's own store is the relay.
func (h *HTTPStore) Remove(path string) error {
	msg, code, err := h.do(http.MethodDelete, "/v1/file?path="+url.QueryEscape(path), nil)
	if err != nil {
		return err
	}
	if code != http.StatusNoContent {
		return fmt.Errorf("delete %s: %d %s", path, code, bytes.TrimSpace(msg))
	}
	return nil
}
