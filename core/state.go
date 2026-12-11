package core

import (
	"encoding/json"
	"sort"
	"time"
)

// Stamp orders writes: hybrid logical clock, then device ID to break ties.
type Stamp struct {
	Wall   int64  `json:"w"` // unix ms
	Count  uint32 `json:"c"`
	Device string `json:"d"`
}

func (a Stamp) After(b Stamp) bool {
	if a.Wall != b.Wall {
		return a.Wall > b.Wall
	}
	if a.Count != b.Count {
		return a.Count > b.Count
	}
	return a.Device > b.Device
}

// clock is a hybrid logical clock: wall time when it moves forward, a counter
// otherwise, and never behind any stamp it has seen.
type clock struct {
	wall  int64
	count uint32
	now   func() time.Time
}

func (c *clock) next(device string) Stamp {
	w := c.now().UnixMilli()
	if w > c.wall {
		c.wall, c.count = w, 0
	} else {
		c.count++
	}
	return Stamp{Wall: c.wall, Count: c.count, Device: device}
}

func (c *clock) observe(s Stamp) {
	if s.Wall > c.wall || (s.Wall == c.wall && s.Count > c.count) {
		c.wall, c.count = s.Wall, s.Count
	}
}

// Op is one change. Field == "" with Del deletes the whole record.
type Op struct {
	Coll  string          `json:"coll"`
	ID    string          `json:"id"`
	Field string          `json:"f,omitempty"`
	Value json.RawMessage `json:"v,omitempty"`
	Del   bool            `json:"del,omitempty"`
	At    Stamp           `json:"at"`
}

type cell struct {
	value json.RawMessage
	del   bool
	at    Stamp
}

type record struct {
	fields  map[string]cell
	deleted *Stamp // record tombstone; hides fields written at or before it
}

// State is the merged view: collection → record ID → field → value.
// Merging is last-writer-wins per field, so applying the same ops in any
// order gives the same result.
type State struct {
	colls map[string]map[string]*record
}

func newState() *State { return &State{colls: map[string]map[string]*record{}} }

func (s *State) apply(op Op) {
	recs := s.colls[op.Coll]
	if recs == nil {
		recs = map[string]*record{}
		s.colls[op.Coll] = recs
	}
	r := recs[op.ID]
	if r == nil {
		r = &record{fields: map[string]cell{}}
		recs[op.ID] = r
	}
	if op.Field == "" {
		if op.Del && (r.deleted == nil || op.At.After(*r.deleted)) {
			at := op.At
			r.deleted = &at
		}
		return
	}
	if cur, ok := r.fields[op.Field]; !ok || op.At.After(cur.at) {
		r.fields[op.Field] = cell{value: op.Value, del: op.Del, at: op.At}
	}
}

// Get returns a record's live fields, or nil if it doesn't exist.
func (s *State) Get(coll, id string) map[string]json.RawMessage {
	r := s.colls[coll][id]
	if r == nil {
		return nil
	}
	out := map[string]json.RawMessage{}
	for f, c := range r.fields {
		if c.del || (r.deleted != nil && !c.at.After(*r.deleted)) {
			continue
		}
		out[f] = c.value
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

// IDs lists the live record IDs in a collection, sorted.
func (s *State) IDs(coll string) []string {
	var ids []string
	for id := range s.colls[coll] {
		if s.Get(coll, id) != nil {
			ids = append(ids, id)
		}
	}
	sort.Strings(ids)
	return ids
}

// ops re-expresses the whole state as ops with their original stamps, for
// snapshots (e.g. so a newly added device can read current state).
func (s *State) ops() []Op {
	var out []Op
	for coll, recs := range s.colls {
		for id, r := range recs {
			if r.deleted != nil {
				out = append(out, Op{Coll: coll, ID: id, Del: true, At: *r.deleted})
			}
			for f, c := range r.fields {
				out = append(out, Op{Coll: coll, ID: id, Field: f, Value: c.value, Del: c.del, At: c.at})
			}
		}
	}
	return out
}

// Removed is a deleted record with the values it had when it was deleted,
// so an app can offer to restore it (by writing the fields again).
type Removed struct {
	ID     string                     `json:"id"`
	At     Stamp                      `json:"at"`
	Fields map[string]json.RawMessage `json:"fields"`
}

// Deleted lists records of a collection that are deleted now (not since
// re-created), newest deletion first.
func (s *State) Deleted(coll string) []Removed {
	var out []Removed
	for id, r := range s.colls[coll] {
		if r.deleted == nil || s.Get(coll, id) != nil {
			continue
		}
		fields := map[string]json.RawMessage{}
		for f, c := range r.fields {
			if !c.del {
				fields[f] = c.value
			}
		}
		if len(fields) > 0 {
			out = append(out, Removed{ID: id, At: *r.deleted, Fields: fields})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].At.After(out[j].At) })
	return out
}

// fieldNames lists every field a record has ever had, live or hidden.
func (s *State) fieldNames(coll, id string) []string {
	r := s.colls[coll][id]
	if r == nil {
		return nil
	}
	var out []string
	for f := range r.fields {
		out = append(out, f)
	}
	sort.Strings(out)
	return out
}

// Collections lists every collection with any record, live or deleted, sorted.
func (s *State) Collections() []string {
	var out []string
	for c := range s.colls {
		out = append(out, c)
	}
	sort.Strings(out)
	return out
}
