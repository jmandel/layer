package core

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// Verified state. Decrypting a segment and checking its two signatures is
// slow (about a millisecond on a desktop, several on a phone), and a segment
// never changes, so each device does it once. The merged result is kept in a
// file beside the store, encrypted and authenticated with a key only this
// device can derive, and Open continues from it: it reads just the segments
// that arrived since.
//
// The file is only ever a shortcut. It stands for exactly what reading the
// store under one roster version gives, so a different roster version, a
// missing or damaged file, or another device's file means reading everything
// again. Nothing in it is synced.

const verifiedVersion = 1

// saveEvery is how many newly read segments make the file worth rewriting; a
// start then has at most about this many left to check.
const saveEvery = 16

type verifiedCell struct {
	Value json.RawMessage `json:"v,omitempty"`
	Del   bool            `json:"d,omitempty"`
	At    Stamp           `json:"a"`
}

type verifiedRecord struct {
	Fields  map[string]verifiedCell `json:"f"`
	Deleted *Stamp                  `json:"x,omitempty"`
}

type verifiedState struct {
	Version    int                                  `json:"version"`
	Roster     int                                  `json:"roster"`
	Colls      map[string]map[string]verifiedRecord `json:"colls"`
	Wall       int64                                `json:"wall"`
	Count      uint32                               `json:"count"`
	Applied    map[string]map[int]bool              `json:"applied"`
	Unreadable map[string]map[int]bool              `json:"unreadable"`
	Failed     map[string]map[int]bool              `json:"failed"`
	Covered    map[string]int                       `json:"covered"`
	Ckpts      map[string]map[string]int            `json:"ckpts"`
	CkptMax    map[string]int                       `json:"ckpt_max"`
	Dropped    map[string]bool                      `json:"dropped"`
	CkptSeq    int                                  `json:"ckpt_seq"`
	OwnSeq     int                                  `json:"own_seq"`
}

// OpenVerified is Open, continuing from the verified state in file and keeping
// it up to date. The file must be on this device only, outside the store.
func OpenVerified(dev *Device, store Store, pinnedID, file string) (*Layer, error) {
	l := newLayer(dev, store, pinnedID)
	l.verifiedFile = file
	if err := l.syncRoster(); err != nil {
		return nil, err
	}
	start := time.Now()
	saved := l.loadVerified()
	loaded := time.Now()
	if err := l.Sync(); err != nil {
		return nil, err
	}
	l.opened = fmt.Sprintf("saved state %s in %d ms, then read %d in %d ms",
		saved, loaded.Sub(start).Milliseconds(), l.newlyRead, time.Since(loaded).Milliseconds())
	return l, nil
}

// Opened says how OpenVerified got its state, for the log.
func (l *Layer) Opened() string { return l.opened }

func (l *Layer) verifiedKey() (cipher.AEAD, error) {
	key, err := hkdf.Key(sha256.New, l.dev.ed.Seed(), nil, "personal-layer/v1 verified state "+l.dev.ID()+" "+l.pinned, 32)
	if err != nil {
		return nil, err
	}
	b, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(b)
}

// loadVerified takes up the saved state if it stands for the current roster,
// and says whether it could.
func (l *Layer) loadVerified() string {
	v, err := l.readVerified()
	switch {
	case errors.Is(err, os.ErrNotExist):
		return "missing"
	case err != nil:
		return "unusable (" + err.Error() + ")"
	case v.Version != verifiedVersion:
		return "of another version"
	case v.Roster != l.roster.Version:
		return fmt.Sprintf("for roster %d, now %d", v.Roster, l.roster.Version)
	}
	st := newState()
	for coll, recs := range v.Colls {
		m := make(map[string]*record, len(recs))
		for id, r := range recs {
			rec := &record{fields: make(map[string]cell, len(r.Fields)), deleted: r.Deleted}
			for f, c := range r.Fields {
				rec.fields[f] = cell{value: c.Value, del: c.Del, at: c.At}
			}
			m[id] = rec
		}
		st.colls[coll] = m
	}
	l.state = st
	l.clock.wall, l.clock.count = v.Wall, v.Count
	take := func(dst *map[string]map[int]bool, src map[string]map[int]bool) {
		if src != nil {
			*dst = src
		}
	}
	take(&l.applied, v.Applied)
	take(&l.unreadable, v.Unreadable)
	take(&l.failed, v.Failed)
	if v.Covered != nil {
		l.covered = v.Covered
	}
	if v.Ckpts != nil {
		l.ckpts = v.Ckpts
	}
	if v.CkptMax != nil {
		l.ckptMax = v.CkptMax
	}
	if v.Dropped != nil {
		l.dropped = v.Dropped
	}
	l.ckptSeq, l.ownSeq = v.CkptSeq, v.OwnSeq
	return "used"
}

func (l *Layer) readVerified() (*verifiedState, error) {
	data, err := os.ReadFile(l.verifiedFile)
	if err != nil {
		return nil, err
	}
	a, err := l.verifiedKey()
	if err != nil {
		return nil, err
	}
	if len(data) < a.NonceSize() {
		return nil, errors.New("verified state too short")
	}
	plain, err := a.Open(nil, data[:a.NonceSize()], data[a.NonceSize():], nil)
	if err != nil {
		return nil, err
	}
	var v verifiedState
	return &v, json.Unmarshal(plain, &v)
}

// saveVerified writes the state as it stands. Only what's in the store counts,
// so there must be no pending changes.
func (l *Layer) saveVerified() error {
	if l.verifiedFile == "" || l.dev == nil || len(l.pending) > 0 {
		return nil
	}
	v := verifiedState{
		Version: verifiedVersion, Roster: l.roster.Version,
		Colls: make(map[string]map[string]verifiedRecord, len(l.state.colls)),
		Wall:  l.clock.wall, Count: l.clock.count,
		Applied: l.applied, Unreadable: l.unreadable, Failed: l.failed,
		Covered: l.covered, Ckpts: l.ckpts, CkptMax: l.ckptMax, Dropped: l.dropped,
		CkptSeq: l.ckptSeq, OwnSeq: l.ownSeq,
	}
	for coll, recs := range l.state.colls {
		m := make(map[string]verifiedRecord, len(recs))
		for id, r := range recs {
			rec := verifiedRecord{Fields: make(map[string]verifiedCell, len(r.fields)), Deleted: r.deleted}
			for f, c := range r.fields {
				rec.Fields[f] = verifiedCell{Value: c.value, Del: c.del, At: c.at}
			}
			m[id] = rec
		}
		v.Colls[coll] = m
	}
	plain, err := json.Marshal(v)
	if err != nil {
		return err
	}
	a, err := l.verifiedKey()
	if err != nil {
		return err
	}
	nonce := make([]byte, a.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(l.verifiedFile), ".verified-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(a.Seal(nonce, nonce, plain, nil)); err != nil {
		tmp.Close()
		return err
	}
	if err := errors.Join(tmp.Sync(), tmp.Close()); err != nil {
		return err
	}
	if err := os.Rename(tmp.Name(), l.verifiedFile); err != nil {
		return err
	}
	l.unsaved = 0
	return nil
}
