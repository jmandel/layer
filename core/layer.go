package core

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"
	"time"

	"filippo.io/age"
)

// Layer is one device's view of the shared store: it applies verified
// segments from every device and appends its own changes as new segments.
type Layer struct {
	dev    *Device
	store  Store
	pinned string // device ID that signed roster v1

	roster        *Roster
	cards         map[string]Card // every device ever in any roster version
	state         *State
	clock         clock
	applied       map[string]map[int]bool // device ID → segment seqs actually applied (safe to cover)
	unreadable    map[string]map[int]bool // device ID → segment seqs returning errNotForUs (never covered)
	failed        map[string]map[int]bool // device ID → segment seqs that permanently failed verification (never covered)
	unknownAuthor map[string]map[int]int  // device ID → seq → roster version when rejected for unknown author

	changed map[string]bool // collections touched by segments applied since TakeChanged

	// Compaction (checkpoint.go): adopted checkpoints and what they cover.
	covered map[string]int            // device → every seq ≤ this is in an adopted checkpoint
	ckpts   map[string]map[string]int // adopted checkpoint path → its coverage
	ckptMax map[string]int            // device → highest adopted checkpoint seq (survives prune)
	dropped map[string]bool           // checkpoint paths pruned or unusable here
	ckptSeq int                       // this device's last checkpoint seq
	ownSeq  int
	pending []Op

	verifiedFile string // verified.go; "" keeps nothing
	opened       string // how OpenVerified got its state
	newlyRead    int    // segments and checkpoints read since opening
	unsaved      int    // segments and checkpoints read or written since it was saved

	// Rejected collects segments that failed verification (tampering, a
	// removed device writing after removal, ...). They are skipped, not fatal.
	Rejected []error
}

type segmentBody struct {
	Device string `json:"device"`
	Seq    int    `json:"seq"`
	Roster int    `json:"roster"`
	Ops    []Op   `json:"ops"`
}

type sealedSegment struct {
	Body json.RawMessage `json:"body"`
	Sig  []byte          `json:"sig"`
}

// OpenRelay opens a store without any device key, for a keyless relay
// (`layer serve`): it follows and verifies the roster (public keys only) but
// can't read segments or checkpoints. Its Server relays uploads from known
// roster authors unverified; the devices that read them verify them.
func OpenRelay(store Store, pinnedID string) (*Layer, error) {
	return Open(nil, store, pinnedID)
}

// Create starts a new store with dev as its only member.
func Create(dev *Device, store Store) (*Layer, error) {
	r := &Roster{Version: 1, Devices: []Card{dev.Card()}}
	data, err := r.seal(dev)
	if err != nil {
		return nil, err
	}
	if err := store.Create(rosterPath(1), data); err != nil {
		return nil, fmt.Errorf("create roster: %w", err)
	}
	return Open(dev, store, dev.ID())
}

func newLayer(dev *Device, store Store, pinnedID string) *Layer {
	return &Layer{
		dev: dev, store: store, pinned: pinnedID,
		cards: map[string]Card{}, state: newState(),
		applied: map[string]map[int]bool{}, unreadable: map[string]map[int]bool{},
		failed: map[string]map[int]bool{}, unknownAuthor: map[string]map[int]int{},
		changed: map[string]bool{},
		covered: map[string]int{}, ckpts: map[string]map[string]int{},
		ckptMax: map[string]int{}, dropped: map[string]bool{},
		clock: clock{now: time.Now},
	}
}

// Open joins an existing store, trusting the roster chain that starts with a
// v1 signed by pinnedID.
func Open(dev *Device, store Store, pinnedID string) (*Layer, error) {
	l := newLayer(dev, store, pinnedID)
	if err := l.Sync(); err != nil {
		return nil, err
	}
	return l, nil
}

func (l *Layer) State() *State   { return l.state }
func (l *Layer) Device() *Device { return l.dev }
func (l *Layer) Store() Store    { return l.store }

// CoveredSnapshot returns a concurrency-safe predicate equivalent to
// isCovered at the moment of the call, copying the covered/dropped maps so
// network replication can run without holding the Layer lock.
func (l *Layer) CoveredSnapshot() func(string) bool {
	covered := make(map[string]int, len(l.covered))
	for k, v := range l.covered {
		covered[k] = v
	}
	dropped := make(map[string]bool, len(l.dropped))
	for k, v := range l.dropped {
		dropped[k] = v
	}
	return func(p string) bool {
		if m := segmentRe.FindStringSubmatch(p); m != nil {
			seq, _ := strconv.Atoi(m[2])
			return seq <= covered[m[1]]
		}
		return dropped[p]
	}
}

// Pending is the number of local changes not yet written as a segment.
func (l *Layer) Pending() int    { return len(l.pending) }
func (l *Layer) Roster() *Roster { return l.roster }

// Sync follows roster updates and applies every segment in the local copy it
// hasn't applied yet, in any order (merging is per-field by stamp).
func (l *Layer) Sync() error {
	if err := l.syncRoster(); err != nil {
		return err
	}
	if l.dev == nil {
		return nil // keyless relay: there's nothing it can read
	}
	if err := l.syncCheckpoints(); err != nil {
		return err
	}
	devs, err := l.store.List("logs")
	if err != nil {
		return err
	}
	for _, d := range devs {
		names, err := l.store.List("logs/" + d)
		if err != nil {
			return err
		}
		for _, name := range names {
			seq, err := strconv.Atoi(strings.TrimSuffix(name, ".seg"))
			if err != nil || l.applied[d][seq] || l.unreadable[d][seq] || l.failed[d][seq] || seq <= l.covered[d] {
				continue
			}
			if l.roster != nil && l.unknownAuthor[d][seq] == l.roster.Version {
				continue
			}
			if d == l.dev.ID() && seq > l.ownSeq {
				l.ownSeq = seq
			}
			data, err := l.store.Read(segmentPath(d, seq))
			if err != nil {
				return err // transient I/O error: do not mark applied or permanently skip
			}
			body, err := l.openSegment(data, d, seq)
			if errors.Is(err, errNotForUs) {
				l.markUnreadable(d, seq)
				continue
			}
			if errors.Is(err, errUnknownAuthor) {
				l.Rejected = append(l.Rejected, fmt.Errorf("logs/%s/%s: %w", d, name, err))
				if l.roster != nil {
					l.markUnknownAuthor(d, seq, l.roster.Version)
				}
				continue
			}
			if err != nil {
				l.Rejected = append(l.Rejected, fmt.Errorf("logs/%s/%s: %w", d, name, err))
				l.markFailed(d, seq)
				continue
			}
			for _, op := range body.Ops {
				l.clock.observe(op.At)
				l.state.apply(op)
				if l.changed != nil {
					l.changed[op.Coll] = true
				}
			}
			l.markApplied(d, seq)
		}
	}
	if err := l.prune(); err != nil {
		return err
	}
	if l.unsaved >= saveEvery {
		return l.saveVerified()
	}
	return nil
}

func (l *Layer) syncRoster() error {
	v := 1
	if l.roster != nil {
		v = l.roster.Version + 1
	}
	for ; ; v++ {
		data, err := l.store.Read(rosterPath(v))
		if err != nil {
			if l.roster == nil {
				return fmt.Errorf("read roster v1: %w", err)
			}
			return nil // no newer version
		}
		r, err := openRoster(data, l.roster, l.pinned)
		if err != nil {
			return err
		}
		l.roster = r
		for _, c := range r.Devices {
			l.cards[c.ID] = c
		}
	}
}

var (
	errNotForUs      = errors.New("segment not encrypted to this device")
	errUnknownAuthor = errors.New("author is not a known device")
)

func segmentPath(device string, seq int) string {
	return fmt.Sprintf("logs/%s/%010d.seg", device, seq)
}

// TakeChanged returns the collections that segments from other devices
// changed since the last call (sorted), and starts tracking afresh. Apps use
// it to reload only when their data actually changed.
func (l *Layer) TakeChanged() []string {
	var out []string
	for c := range l.changed {
		out = append(out, c)
	}
	sort.Strings(out)
	l.changed = map[string]bool{}
	return out
}

// openSegment decrypts and verifies a segment claimed to be logs/device/seq.
func (l *Layer) openSegment(data []byte, device string, seq int) (*segmentBody, error) {
	if l.dev == nil {
		return nil, errNotForUs
	}
	rd, err := age.Decrypt(bytes.NewReader(data), l.dev.age)
	if err != nil {
		var noMatch *age.NoIdentityMatchError
		if errors.As(err, &noMatch) {
			return nil, errNotForUs // written before we joined, or after we left
		}
		return nil, err
	}
	plain, err := io.ReadAll(rd)
	if err != nil {
		return nil, err
	}
	var ss sealedSegment
	if err := json.Unmarshal(plain, &ss); err != nil {
		return nil, err
	}
	var body segmentBody
	if err := json.Unmarshal(ss.Body, &body); err != nil {
		return nil, err
	}
	// The path is unauthenticated; the signed body must agree with it, so the
	// store can't replay a segment under another name.
	if body.Device != device || body.Seq != seq {
		return nil, errors.New("segment header does not match its path")
	}
	author, ok := l.cards[device]
	if !ok {
		return nil, errUnknownAuthor
	}
	if last, removed := l.roster.Removed[device]; removed && seq > last {
		return nil, errors.New("author was removed before writing this segment")
	}
	if err := author.verify(append([]byte("segment\x00"), ss.Body...), ss.Sig); err != nil {
		return nil, err
	}
	return &body, nil
}

// Set writes fields of a record. Values are JSON; they're applied locally at
// once and reach the store on the next Flush.
func (l *Layer) Set(coll, id string, fields map[string]json.RawMessage) {
	at := l.clock.next(l.dev.ID())
	for f, v := range fields {
		l.queue(Op{Coll: coll, ID: id, Field: f, Value: v, At: at})
	}
}

// Delete removes a whole record.
func (l *Layer) Delete(coll, id string) {
	l.queue(Op{Coll: coll, ID: id, Del: true, At: l.clock.next(l.dev.ID())})
}

// Purge erases a deleted record's last values (they stop being listed by
// State.Deleted and can't be restored), by writing a delete over every field.
// Older segments still hold the values until compaction drops them.
func (l *Layer) Purge(coll, id string) {
	for _, f := range l.state.fieldNames(coll, id) {
		l.queue(Op{Coll: coll, ID: id, Field: f, Del: true, At: l.clock.next(l.dev.ID())})
	}
}

func (l *Layer) queue(op Op) {
	l.state.apply(op)
	l.pending = append(l.pending, op)
}

// Flush writes pending changes as this device's next segment.
func (l *Layer) Flush() error {
	if len(l.pending) == 0 {
		return nil
	}
	if err := l.writeSegment(l.pending); err != nil {
		return err
	}
	l.pending = nil
	return nil
}

func (l *Layer) writeSegment(ops []Op) error {
	seq := l.ownSeq + 1
	body, err := json.Marshal(segmentBody{Device: l.dev.ID(), Seq: seq, Roster: l.roster.Version, Ops: ops})
	if err != nil {
		return err
	}
	data, err := l.seal("segment", body)
	if err != nil {
		return err
	}
	if err := l.store.Create(segmentPath(l.dev.ID(), seq), data); err != nil {
		return err
	}
	l.ownSeq = seq
	l.markApplied(l.dev.ID(), seq)
	return nil
}

// AddDevice adds a member and writes a snapshot of current state encrypted to
// the new member set, so the new device can read everything current.
func (l *Layer) AddDevice(c Card) error {
	if cardID(c) != c.ID {
		return errors.New("card ID does not match its keys")
	}
	return l.changeRoster(func(r *Roster) error {
		if _, ok := r.member(c.ID); ok {
			return errors.New("already a member")
		}
		if _, ok := r.Removed[c.ID]; ok {
			return errors.New("device was removed; generate new keys to re-add it")
		}
		r.Devices = append(r.Devices, c)
		return nil
	}, true)
}

// RemoveDevice drops a member. Segments and checkpoints it wrote after the
// last ones this device has seen are rejected everywhere; new segments and
// checkpoints are not encrypted to it. A fresh checkpoint from the removing
// device supersedes any checkpoint the removed device previously authored.
func (l *Layer) RemoveDevice(id string) error {
	if err := l.changeRoster(func(r *Roster) error {
		var keep []Card
		for _, c := range r.Devices {
			if c.ID != id {
				keep = append(keep, c)
			}
		}
		if len(keep) == len(r.Devices) {
			return errors.New("not a member")
		}
		r.Devices = keep
		r.Removed[id] = l.lastApplied(id)
		if l.ckptMax[id] > 0 {
			r.RemovedCheckpoints[id] = l.ckptMax[id]
		}
		return nil
	}, false); err != nil {
		return err
	}
	return l.Checkpoint()
}

func (l *Layer) changeRoster(edit func(*Roster) error, snapshot bool) error {
	if err := l.Flush(); err != nil {
		return err
	}
	for attempt := 0; attempt < 3; attempt++ {
		if err := l.Sync(); err != nil {
			return err
		}
		next := &Roster{
			Version:            l.roster.Version + 1,
			Removed:            map[string]int{},
			RemovedCheckpoints: map[string]int{},
		}
		next.Devices = append(next.Devices, l.roster.Devices...)
		for id, seq := range l.roster.Removed {
			next.Removed[id] = seq
		}
		for id, seq := range l.roster.RemovedCheckpoints {
			next.RemovedCheckpoints[id] = seq
		}
		if err := edit(next); err != nil {
			return err
		}
		if len(next.RemovedCheckpoints) == 0 {
			next.RemovedCheckpoints = nil
		}
		data, err := next.seal(l.dev)
		if err != nil {
			return err
		}
		err = l.store.Create(rosterPath(next.Version), data)
		if errors.Is(err, ErrExists) {
			continue // another device changed the roster first; retry on top
		}
		if err != nil {
			return err
		}
		if err := l.syncRoster(); err != nil {
			return err
		}
		if snapshot {
			return l.writeSegment(l.state.ops())
		}
		return nil
	}
	return errors.New("roster kept changing; try again")
}

func (l *Layer) markApplied(device string, seq int) {
	l.unsaved++
	l.newlyRead++
	if l.applied == nil {
		l.applied = map[string]map[int]bool{}
	}
	if l.applied[device] == nil {
		l.applied[device] = map[int]bool{}
	}
	l.applied[device][seq] = true
}

func (l *Layer) markUnreadable(device string, seq int) {
	l.unsaved++
	l.newlyRead++
	if l.unreadable == nil {
		l.unreadable = map[string]map[int]bool{}
	}
	if l.unreadable[device] == nil {
		l.unreadable[device] = map[int]bool{}
	}
	l.unreadable[device][seq] = true
}

func (l *Layer) markFailed(device string, seq int) {
	if l.failed == nil {
		l.failed = map[string]map[int]bool{}
	}
	if l.failed[device] == nil {
		l.failed[device] = map[int]bool{}
	}
	l.failed[device][seq] = true
}

func (l *Layer) markUnknownAuthor(device string, seq, rosterVersion int) {
	if l.unknownAuthor == nil {
		l.unknownAuthor = map[string]map[int]int{}
	}
	if l.unknownAuthor[device] == nil {
		l.unknownAuthor[device] = map[int]int{}
	}
	l.unknownAuthor[device][seq] = rosterVersion
}

func (l *Layer) recordCkptMax(device string, seq int) {
	if l.ckptMax == nil {
		l.ckptMax = map[string]int{}
	}
	if seq > l.ckptMax[device] {
		l.ckptMax[device] = seq
	}
}

func (l *Layer) lastApplied(device string) int {
	last := l.covered[device]
	for seq := range l.applied[device] {
		last = max(last, seq)
	}
	return last
}

// SyncWith exchanges files with a peer's copy (woodear, the other phone over
// Bluetooth, a bucket...), then applies whatever arrived.
func (l *Layer) SyncWith(peer Store) (Report, error) {
	if err := l.Flush(); err != nil {
		return Report{}, err
	}
	peer = Snapshot(peer)
	// Take the peer's checkpoints first, so segments they cover aren't sent.
	got, err := FetchCheckpoints(l.store, peer, l.isCovered)
	if err != nil {
		return Report{Received: got}, err
	}
	if err := l.Sync(); err != nil {
		return Report{}, err
	}
	rep, err := ReplicateSkipping(l.store, peer, l.isCovered)
	rep.Received += got
	if err != nil {
		return rep, err
	}
	return rep, l.Sync()
}
