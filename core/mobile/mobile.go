// Package mobile is the gomobile surface of the core for the Android layer
// app. It sticks to strings, []byte and errors; JSON carries structure.
package mobile

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"personal-layer/core"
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
		if _, err := core.Replicate(local, peer); err != nil {
			return nil, fmt.Errorf("first sync (is this device added on woodear?): %w", err)
		}
	}
	l, err := core.Open(d, local, pinned)
	if err != nil {
		return nil, err
	}
	return &Node{l: l, lastOK: map[string]int64{}}, nil
}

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
	got, err := core.FetchCheckpoints(store, peer, coveredFn)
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

	rep, err := core.ReplicateSkipping(store, peer, coveredFn)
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
