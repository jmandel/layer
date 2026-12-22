package core

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strconv"
	"strings"

	"filippo.io/age"
)

// Compaction. A checkpoint is a signed, encrypted snapshot of the whole
// state, written by any member (in practice the always-on desktop) to
// checkpoints/<device>/<seq>.ckpt. It records which segments it covers: for
// each device, every seq up to Covers[device], all of which its writer had
// applied. A device that adopts it applies its ops, treats covered segments
// as applied, deletes them from its own copy, and stops copying them to or
// from peers. So the log stays short, opening stays fast, a removed device
// can't read newer snapshots (they're encrypted to the current roster), and
// values erased with Purge leave the store once their segments are covered.

type checkpointBody struct {
	Device string         `json:"device"`
	Seq    int            `json:"seq"`
	Roster int            `json:"roster"`
	Covers map[string]int `json:"covers"`
	Ops    []Op           `json:"ops"`
}

// Remover is implemented by stores that can delete files (a device's own
// copy). Shared stores reached over the network don't delete for others.
type Remover interface {
	Remove(path string) error
}

func checkpointPath(device string, seq int) string {
	return fmt.Sprintf("checkpoints/%s/%010d.ckpt", device, seq)
}

// Checkpoint writes a snapshot covering every segment this device has applied
// contiguously from the start of each device's log, then prunes its copy.
func (l *Layer) Checkpoint() error {
	if err := l.Flush(); err != nil {
		return err
	}
	if err := l.Sync(); err != nil {
		return err
	}
	covers := map[string]int{}
	for d := range l.applied {
		n := l.covered[d]
		for l.applied[d][n+1] {
			n++
		}
		if n > 0 {
			covers[d] = n
		}
	}
	for d, n := range l.covered {
		covers[d] = max(covers[d], n)
	}
	seq := l.ckptSeq + 1
	body, err := json.Marshal(checkpointBody{Device: l.dev.ID(), Seq: seq, Roster: l.roster.Version, Covers: covers, Ops: l.state.ops()})
	if err != nil {
		return err
	}
	data, err := l.seal("checkpoint", body)
	if err != nil {
		return err
	}
	p := checkpointPath(l.dev.ID(), seq)
	if err := l.store.Create(p, data); err != nil {
		return err
	}
	l.ckptSeq = seq
	l.recordCkptMax(l.dev.ID(), seq)
	l.adopt(p, covers)
	if err := l.prune(); err != nil {
		return err
	}
	return l.saveVerified()
}

// seal signs body under a domain tag and encrypts it to every roster device.
func (l *Layer) seal(tag string, body []byte) ([]byte, error) {
	sig, err := l.dev.sign(append([]byte(tag+"\x00"), body...))
	if err != nil {
		return nil, err
	}
	plain, err := json.Marshal(sealedSegment{Body: body, Sig: sig})
	if err != nil {
		return nil, err
	}
	var recips []age.Recipient
	for _, c := range l.roster.Devices {
		r, err := age.ParseHybridRecipient(c.Recipient)
		if err != nil {
			return nil, fmt.Errorf("roster device %s: %w", c.ID, err)
		}
		recips = append(recips, r)
	}
	var buf bytes.Buffer
	w, err := age.Encrypt(&buf, recips...)
	if err != nil {
		return nil, err
	}
	if _, err := w.Write(plain); err != nil {
		return nil, err
	}
	if err := w.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func (l *Layer) openCheckpoint(data []byte, device string, seq int) (*checkpointBody, error) {
	if l.dev == nil {
		return nil, errNotForUs
	}
	rd, err := age.Decrypt(bytes.NewReader(data), l.dev.age)
	if err != nil {
		var noMatch *age.NoIdentityMatchError
		if errors.As(err, &noMatch) {
			return nil, errNotForUs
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
	var body checkpointBody
	if err := json.Unmarshal(ss.Body, &body); err != nil {
		return nil, err
	}
	if body.Device != device || body.Seq != seq {
		return nil, errors.New("checkpoint header does not match its path")
	}
	author, ok := l.cards[device]
	if !ok {
		return nil, errors.New("checkpoint author is not a known device")
	}
	if _, removed := l.roster.Removed[device]; removed {
		if lastCkpt := l.roster.RemovedCheckpoints[device]; seq > lastCkpt {
			return nil, errors.New("checkpoint author has been removed")
		}
	}
	if err := author.verify(append([]byte("checkpoint\x00"), ss.Body...), ss.Sig); err != nil {
		return nil, err
	}
	return &body, nil
}

// syncCheckpoints adopts checkpoints not seen yet (any order; their ops merge
// like any others, and coverage is the per-device maximum).
func (l *Layer) syncCheckpoints() error {
	devs, err := l.store.List("checkpoints")
	if err != nil {
		return err
	}
	for _, d := range devs {
		names, err := l.store.List("checkpoints/" + d)
		if err != nil {
			return err
		}
		for _, name := range names {
			p := "checkpoints/" + d + "/" + name
			if l.ckpts[p] != nil || l.dropped[p] {
				continue
			}
			seq, err := strconv.Atoi(strings.TrimSuffix(name, ".ckpt"))
			if err != nil {
				continue
			}
			data, err := l.store.Read(p)
			if err != nil {
				return err
			}
			body, err := l.openCheckpoint(data, d, seq)
			if errors.Is(err, errNotForUs) {
				l.dropped[p] = true // for a roster we're not in; nothing to use
				continue
			}
			if err != nil {
				l.Rejected = append(l.Rejected, fmt.Errorf("%s: %w", p, err))
				l.dropped[p] = true
				continue
			}
			for _, op := range body.Ops {
				l.clock.observe(op.At)
				l.state.apply(op)
				l.changed[op.Coll] = true
			}
			if d == l.dev.ID() && seq > l.ckptSeq {
				l.ckptSeq = seq
			}
			l.recordCkptMax(d, seq)
			l.adopt(p, body.Covers)
		}
	}
	return nil
}

func (l *Layer) adopt(p string, covers map[string]int) {
	l.unsaved += saveEvery // a checkpoint takes as long as many segments
	l.newlyRead++
	l.ckpts[p] = covers
	for d, n := range covers {
		if n > l.covered[d] {
			l.covered[d] = n
		}
	}
	if n := l.covered[l.dev.ID()]; n > l.ownSeq {
		l.ownSeq = n // never reuse a covered seq for a new segment
	}
}

// isCovered reports whether a store path is a segment or checkpoint this
// device has adopted a checkpoint for (so it needn't be kept or copied).
func (l *Layer) isCovered(p string) bool {
	if m := segmentRe.FindStringSubmatch(p); m != nil {
		seq, _ := strconv.Atoi(m[2])
		return seq <= l.covered[m[1]]
	}
	return l.dropped[p]
}

// prune deletes covered segments and dominated checkpoints from this
// device's own copy (if the store can delete).
func (l *Layer) prune() error {
	rm, ok := l.store.(Remover)
	// A checkpoint is dominated if another adopted one covers at least as much
	// of every device's log (its snapshot then includes everything this one has).
	for p, c := range l.ckpts {
		for q, o := range l.ckpts {
			if p != q && dominates(o, c) && (!dominates(c, o) || q > p) {
				l.dropped[p] = true
				delete(l.ckpts, p)
				if ok {
					if err := rm.Remove(p); err != nil {
						return err
					}
				}
				break
			}
		}
	}
	if !ok {
		return nil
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
			p := "logs/" + d + "/" + name
			if l.isCovered(p) {
				if err := rm.Remove(p); err != nil {
					return err
				}
			}
		}
	}
	for d, seqs := range l.applied { // covered seqs count as applied via l.covered
		for seq := range seqs {
			if seq <= l.covered[d] {
				delete(seqs, seq)
			}
		}
	}
	for d, seqs := range l.unreadable {
		for seq := range seqs {
			if seq <= l.covered[d] {
				delete(seqs, seq)
			}
		}
	}
	for d, seqs := range l.failed {
		for seq := range seqs {
			if seq <= l.covered[d] {
				delete(seqs, seq)
			}
		}
	}
	return nil
}

// Uncovered counts applied segments not yet folded into a checkpoint.
func (l *Layer) Uncovered() int {
	n := 0
	for _, seqs := range l.applied {
		n += len(seqs)
	}
	return n
}

func dominates(a, b map[string]int) bool {
	for d, n := range b {
		if a[d] < n {
			return false
		}
	}
	return true
}
