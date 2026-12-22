// Package mobile is the gomobile surface of the core for the Android layer
// app. It sticks to strings, []byte and errors; JSON carries structure.
package mobile

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"personal-layer/core"
	"personal-layer/core/feedback"
	"personal-layer/core/vault"
)

// NewDeviceSecret generates a device; the app wraps the secret with the
// Android Keystore before storing it.
func NewDeviceSecret(name string) ([]byte, error) {
	d, err := core.NewDevice(name)
	if err != nil {
		return nil, err
	}
	return d.Secret(), nil
}

// DeviceCard is the device's public card, base64url JSON (what `layer add` takes).
func DeviceCard(secret []byte) (string, error) {
	d, err := core.LoadDevice(secret)
	if err != nil {
		return "", err
	}
	b, err := json.Marshal(d.Card())
	if err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

func DeviceID(secret []byte) (string, error) {
	d, err := core.LoadDevice(secret)
	if err != nil {
		return "", err
	}
	return d.ID(), nil
}

// SignRequest signs an HTTP request (method, target RequestURI, unix-ms timestamp, body)
// using the device's Ed25519 + ML-DSA-65 keys and returns the base64 X-Layer-Sig value.
func SignRequest(secret []byte, method, target, when string, body []byte) (string, error) {
	d, err := core.LoadDevice(secret)
	if err != nil {
		return "", err
	}
	defer d.Wipe()
	sig, err := d.SignHTTP(method, target, when, body)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(sig), nil
}

// VaultFingerprint is a vault member's key code, the one the vault apps
// (core/vaultmobile) and `layer codes pending` show, for the layer app's
// "Waiting for you".
func VaultFingerprint(recipient string) string { return vault.Fingerprint(recipient) }

// Node is an open layer: one device's local copy plus sync.
// mu guards in-memory Layer state (held only for fast local operations);
// syncMu serializes network peer syncs so slow network I/O never blocks
// local reads or writes.
type Node struct {
	mu     sync.RWMutex
	syncMu sync.Mutex
	l      *core.Layer
	srv    *http.Server
	ln     net.Listener
	lastOK map[string]int64 // peer URL → unix ms of last successful sync
}

func split(csv string) []string {
	var out []string
	for _, s := range strings.Split(csv, ",") {
		if s = strings.TrimSpace(s); s != "" {
			out = append(out, s)
		}
	}
	return out
}

// OpenNode opens the local copy under home. If it is empty (first run after
// joining), it first fetches roster and logs from the first reachable peer.
func OpenNode(home string, secret []byte, pinned string, peersCSV string) (*Node, error) {
	d, err := core.LoadDevice(secret)
	if err != nil {
		return nil, err
	}
	local := core.DirStore{Root: filepath.Join(home, "store")}
	if names, _ := local.List("roster"); len(names) == 0 {
		peer, err := core.DialPeer(d, split(peersCSV)...)
		if err != nil {
			return nil, err
		}
		defer peer.CloseIdleConnections()
		if _, err := core.Replicate(local, peer); err != nil {
			return nil, fmt.Errorf("first sync (is this device added on woodear?): %w", err)
		}
	}
	l, err := core.OpenVerified(d, local, pinned, filepath.Join(home, "verified"))
	if err != nil {
		return nil, err
	}
	return &Node{l: l, lastOK: map[string]int64{}}, nil
}

// Opened says how the state was got when opening: saved, or read again and why.
func (n *Node) Opened() string { return n.l.Opened() }

// Set writes fields (a JSON object) of a record.
func (n *Node) Set(coll, id, fieldsJSON string) error {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal([]byte(fieldsJSON), &fields); err != nil {
		return err
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	n.l.Set(coll, id, fields)
	return nil
}

// Get returns a record as a JSON object, or "" if it doesn't exist.
func (n *Node) Get(coll, id string) string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	rec := n.l.State().Get(coll, id)
	if rec == nil {
		return ""
	}
	b, _ := json.Marshal(rec)
	return string(b)
}

// IDs returns the live record IDs of a collection as a JSON array.
func (n *Node) IDs(coll string) string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	ids := n.l.State().IDs(coll)
	if ids == nil {
		ids = []string{}
	}
	b, _ := json.Marshal(ids)
	return string(b)
}

// Changed returns, as a JSON array, the collections that changes from other
// devices touched since the last call. The layer app notifies apps watching
// those collections.
func (n *Node) Changed() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	c := n.l.TakeChanged()
	if c == nil {
		c = []string{}
	}
	b, _ := json.Marshal(c)
	return string(b)
}

// Deleted returns a collection's deleted records with their last values, as
// a JSON array [{id, at:{w,c,d}, fields}], newest first: an app restores one
// by setting its fields again.
func (n *Node) Deleted(coll string) string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	d := n.l.State().Deleted(coll)
	if d == nil {
		d = []core.Removed{}
	}
	b, _ := json.Marshal(d)
	return string(b)
}

// Collections returns every collection name as a JSON array.
func (n *Node) Collections() string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	c := n.l.State().Collections()
	if c == nil {
		c = []string{}
	}
	b, _ := json.Marshal(c)
	return string(b)
}

// Purge erases a deleted record's last values everywhere (no restore).
func (n *Node) Purge(coll, id string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.l.Purge(coll, id)
}

func (n *Node) Delete(coll, id string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.l.Delete(coll, id)
}

// Checkpoint writes a checkpoint now (core.Layer.Checkpoint): a snapshot of
// current state covering every segment this phone has applied, after which
// those segments (and older checkpoints) are deleted here, and on each peer
// once it adopts it. Used after an app clears secrets from its records, so
// the old values leave the store without waiting for woodear's compaction.
// Returns how many segments it folded.
func (n *Node) Checkpoint() (int, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	c := n.l.Uncovered()
	return c, n.l.Checkpoint()
}

// Refresh applies files that arrived in the local copy from elsewhere
// (e.g. a peer that synced with this node's loopback server).
func (n *Node) Refresh() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.l.Sync()
}

// Flush writes pending changes to the local copy as a segment.
func (n *Node) Flush() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.l.Flush()
}

// SyncPeers syncs with the first reachable of the given URLs and returns a
// JSON report {peer, sent, received, ms}. Network I/O runs under syncMu only,
// never holding mu across HTTP round-trips so local reads/writes stay instant.
func (n *Node) SyncPeers(urlsCSV string) (string, error) {
	n.syncMu.Lock()
	defer n.syncMu.Unlock()

	start := time.Now()

	n.mu.Lock()
	if err := n.l.Flush(); err != nil {
		n.mu.Unlock()
		return "", err
	}
	dev := n.l.Device()
	store := n.l.Store()
	coveredFn := n.l.CoveredSnapshot()
	n.mu.Unlock()

	peer, err := core.DialPeer(dev, split(urlsCSV)...)
	if err != nil {
		return "", err
	}
	defer peer.CloseIdleConnections()
	view := core.Snapshot(peer)
	got, err := core.FetchCheckpoints(store, view, coveredFn)
	if err != nil {
		return "", err
	}

	n.mu.Lock()
	if err := n.l.Sync(); err != nil {
		n.mu.Unlock()
		return "", err
	}
	coveredFn = n.l.CoveredSnapshot()
	n.mu.Unlock()

	rep, err := core.ReplicateSkipping(store, view, coveredFn)
	rep.Received += got
	if err != nil {
		return "", err
	}

	n.mu.Lock()
	err = n.l.Sync()
	if err == nil {
		n.lastOK[peer.Base] = time.Now().UnixMilli()
	}
	n.mu.Unlock()
	if err != nil {
		return "", err
	}

	b, _ := json.Marshal(map[string]any{
		"peer": peer.Base, "sent": rep.Sent, "received": rep.Received,
		"ms": time.Since(start).Milliseconds(),
	})
	return string(b), nil
}

// Status is a JSON summary for the app's screen.
func (n *Node) Status() string {
	n.mu.RLock()
	defer n.mu.RUnlock()
	r := n.l.Roster()
	type dev struct {
		ID   string `json:"id"`
		Name string `json:"name"`
		Me   bool   `json:"me,omitempty"`
	}
	var devs []dev
	for _, c := range r.Devices {
		devs = append(devs, dev{c.ID, c.Name, c.ID == n.l.Device().ID()})
	}
	var rejected []string
	for _, e := range n.l.Rejected {
		rejected = append(rejected, e.Error())
	}
	b, _ := json.Marshal(map[string]any{
		"device": n.l.Device().ID(), "name": n.l.Device().Name,
		"roster": r.Version, "devices": devs, "pending": n.l.Pending(),
		"rejected": rejected,
	})
	return string(b)
}

func (n *Node) AddDevice(card string) error {
	b, err := base64.RawURLEncoding.DecodeString(card)
	if err != nil {
		return err
	}
	var c core.Card
	if err := json.Unmarshal(b, &c); err != nil {
		return err
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.l.AddDevice(c)
}

func (n *Node) RemoveDevice(id string) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.l.RemoveDevice(id)
}

// ServeLoopback serves this node on 127.0.0.1 (for the Bluetooth bridge,
// which pipes the other phone's connection to it) and returns the port.
func (n *Node) ServeLoopback() (int, error) {
	n.mu.Lock()
	if n.srv != nil {
		port := n.ln.Addr().(*net.TCPAddr).Port
		n.mu.Unlock()
		return port, nil
	}
	n.mu.Unlock()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	srv := &http.Server{Handler: core.NewServerWithLock(n.l, &n.mu), ReadHeaderTimeout: 10 * time.Second}
	n.mu.Lock()
	n.srv, n.ln = srv, ln
	n.mu.Unlock()
	go srv.Serve(ln)
	return ln.Addr().(*net.TCPAddr).Port, nil
}

// SignRequest signs an HTTP request using this open node's Ed25519 + ML-DSA-65
// keys and returns the base64 X-Layer-Sig value.
func (n *Node) SignRequest(method, target, when string, body []byte) (string, error) {
	n.mu.RLock()
	dev := n.l.Device()
	n.mu.RUnlock()
	sig, err := dev.SignHTTP(method, target, when, body)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(sig), nil
}

// StopServe stops the loopback HTTP server.
func (n *Node) StopServe() {
	n.mu.Lock()
	srv := n.srv
	n.srv, n.ln = nil, nil
	n.mu.Unlock()
	if srv != nil {
		srv.Close()
	}
}

// FeedbackResponse is the HTTP result returned by Node.FeedbackRequest.
type FeedbackResponse struct {
	Status int
	Body   string
	Peer   string
}

// FeedbackRequest sends an authenticated HTTP request (Ed25519 + ML-DSA-65 signed)
// to the first peer in urlsCSV that hosts the /v1/feedback mailbox.
//
// It never holds syncMu (so feedback calls never stall behind KV SyncPeers) and only
// briefly holds mu.RLock to fetch the device handle. A 404 from a peer without the
// mailbox enabled (e.g. another phone) falls through to try the remaining peers.
func (n *Node) FeedbackRequest(urlsCSV, method, pathAndQuery string, body []byte) (*FeedbackResponse, error) {
	urls := split(urlsCSV)
	if len(urls) == 0 {
		return nil, errors.New("no peers configured")
	}
	method = strings.ToUpper(strings.TrimSpace(method))
	switch method {
	case http.MethodGet, http.MethodPost, http.MethodDelete:
	default:
		return nil, fmt.Errorf("unsupported feedback method %q", method)
	}
	parsed, err := url.Parse(pathAndQuery)
	if err != nil {
		return nil, fmt.Errorf("invalid feedback path %q: %w", pathAndQuery, err)
	}
	if parsed.Path != "/v1/feedback" && parsed.Path != "/v1/feedback/attachments" {
		return nil, fmt.Errorf("disallowed feedback path %q", parsed.Path)
	}

	n.mu.RLock()
	dev := n.l.Device()
	n.mu.RUnlock()

	var fallback404 *FeedbackResponse
	var errs []error
	for _, u := range urls {
		target, err := withFeedbackNonce(parsed)
		if err != nil {
			return nil, err
		}
		peer, err := core.DialPeer(dev, u)
		if err != nil {
			errs = append(errs, err)
			continue
		}
		code, data, hdr, err := peer.Do(method, target, body)
		peer.CloseIdleConnections()
		if err != nil {
			errs = append(errs, err)
			continue
		}
		if code == http.StatusNotFound && hdr.Get("X-Layer-Feedback") != "enabled" {
			if fallback404 == nil {
				fallback404 = &FeedbackResponse{Status: code, Body: string(data), Peer: peer.Base}
			}
			continue
		}
		return &FeedbackResponse{Status: code, Body: string(data), Peer: peer.Base}, nil
	}
	if fallback404 != nil {
		return fallback404, nil
	}
	return nil, fmt.Errorf("no feedback peer reachable: %w", errors.Join(errs...))
}

func withFeedbackNonce(base *url.URL) (string, error) {
	cp := *base
	q := cp.Query()
	if q.Get("nonce") == "" {
		var rnd [16]byte
		if _, err := rand.Read(rnd[:]); err != nil {
			return "", err
		}
		q.Set("nonce", hex.EncodeToString(rnd[:]))
		cp.RawQuery = q.Encode()
	}
	return cp.RequestURI(), nil
}

// FeedbackGenerateReplyKey creates a fresh X25519 age keypair for receiving sealed
// replies from woodear and returns JSON {"identity":"AGE-SECRET-KEY-1...","recipient":"age1..."}.
func FeedbackGenerateReplyKey() (string, error) {
	identity, recipient, err := feedback.GenerateReplyKey()
	if err != nil {
		return "", err
	}
	b, err := json.Marshal(map[string]string{
		"identity":  identity,
		"recipient": recipient,
	})
	if err != nil {
		return "", err
	}
	return string(b), nil
}

// FeedbackSeal encrypts plaintext to an age X25519 recipient ("age1...").
func FeedbackSeal(recipient string, plaintext []byte) ([]byte, error) {
	return feedback.SealToRecipient(recipient, plaintext)
}

// FeedbackUnseal decrypts age ciphertext using an age X25519 identity ("AGE-SECRET-KEY-1...").
func FeedbackUnseal(identity string, ciphertext []byte) ([]byte, error) {
	return feedback.UnsealWithIdentity(identity, ciphertext)
}

// FeedbackVerifyReply verifies woodear's Ed25519 reply signature against pubB64.
func FeedbackVerifyReply(pubB64, id, status string, repliedAt int64, message, sigB64 string) error {
	return feedback.VerifyReply(pubB64, id, status, repliedAt, message, sigB64)
}
