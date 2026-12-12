package mobile

import (
	"encoding/json"
	"strings"
	"sync"
	"time"

	"personal-layer/core/access"
)

// Access is the device's access policy (core/access) for the provider: the
// layer app asks it about every call, with the calling package as principal.
// Kept in the layer app's files, never synced.
type Access struct {
	p     *access.Policy
	path  string
	mu    sync.Mutex
	saved time.Time
	dirty bool
}

// OpenAccess loads the policy at path (default policy if absent); admin is
// the layer app's own package.
func OpenAccess(path, admin string) (*Access, error) {
	p, err := access.Load(path, admin)
	if err != nil {
		return nil, err
	}
	return &Access{p: p, path: path}, nil
}

func csv(s string) []string {
	var out []string
	for _, x := range strings.Split(s, ",") {
		if x = strings.TrimSpace(x); x != "" {
			out = append(out, x)
		}
	}
	return out
}

// Declare sets principal's namespaces from its manifest (comma-separated
// prefixes); returns the refused ones, comma-separated.
func (a *Access) Declare(principal, prefixes string) string {
	_, refused := a.p.Declare(principal, csv(prefixes))
	a.save(true)
	return strings.Join(refused, ",")
}

// CheckRead fails with "access denied: ..." if principal may not read coll/id.
func (a *Access) CheckRead(principal, coll, id string) error {
	return a.p.CheckRead(principal, coll, id)
}

// CanSeeCollection is a quick check before reading a whole collection.
func (a *Access) CanSeeCollection(principal, coll string) bool {
	return a.p.CanSeeCollection(principal, coll)
}

// FilterRecord returns the readable fields of a record (JSON object), or ""
// if none.
func (a *Access) FilterRecord(principal, coll, id, record string) string {
	var rec map[string]json.RawMessage
	if json.Unmarshal([]byte(record), &rec) != nil {
		return ""
	}
	out := a.p.FilterRecord(principal, coll, id, rec)
	if len(out) == 0 {
		return ""
	}
	b, _ := json.Marshal(out)
	return string(b)
}

// FilterIDs filters a JSON array of ids.
func (a *Access) FilterIDs(principal, coll, ids string) string {
	var in []string
	json.Unmarshal([]byte(ids), &in)
	b, _ := json.Marshal(a.p.FilterIDs(principal, coll, in))
	return string(b)
}

// FilterDeleted filters the provider's "deleted" JSON ([{id, at, fields}]).
func (a *Access) FilterDeleted(principal, coll, deleted string) string {
	var in []struct {
		ID     string                     `json:"id"`
		At     json.RawMessage            `json:"at"`
		Fields map[string]json.RawMessage `json:"fields"`
	}
	json.Unmarshal([]byte(deleted), &in)
	out := in[:0]
	for _, d := range in {
		if f := a.p.FilterRecord(principal, coll, d.ID, d.Fields); f != nil {
			d.Fields = f
			out = append(out, d)
		}
	}
	b, _ := json.Marshal(out)
	if len(out) == 0 {
		return "[]"
	}
	return string(b)
}

// CheckWrite allows setting the fields of record (a JSON object), or deleting
// the record when record is "".
func (a *Access) CheckWrite(principal, coll, id, record string) error {
	var fields []string
	if record != "" {
		var rec map[string]json.RawMessage
		if err := json.Unmarshal([]byte(record), &rec); err != nil {
			return err
		}
		fields = []string{}
		for f := range rec {
			fields = append(fields, f)
		}
	}
	return a.p.CheckWrite(principal, coll, id, fields)
}

// Ask records an app's request for a grant (fields comma-separated, "" = all).
func (a *Access) Ask(principal, prefix string, write bool, fields, reason string) error {
	err := a.p.Ask(access.Request{Grant: access.Grant{Principal: principal, Prefix: prefix, Write: write, Fields: csv(fields)}, Reason: reason})
	a.save(true)
	return err
}

func (a *Access) Allow(principal, prefix string) error {
	err := a.p.Allow(principal, prefix)
	a.save(true)
	return err
}

func (a *Access) Deny(principal, prefix string)   { a.p.Deny(principal, prefix); a.save(true) }
func (a *Access) Revoke(principal, prefix string) { a.p.Revoke(principal, prefix); a.save(true) }
func (a *Access) Forget(principal string)         { a.p.Forget(principal); a.save(true) }

// Record logs an access (saved at most every 10 s).
func (a *Access) Record(principal, coll, op string, records int, denied bool) {
	a.p.Record(access.Event{Principal: principal, Coll: coll, Op: op, Records: records, Denied: denied})
	a.save(false)
}

// Snapshot is the whole policy as JSON, for the "Apps with access" screen.
func (a *Access) Snapshot() string { return string(a.p.JSON()) }

func (a *Access) save(now bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.dirty = true
	if !now && time.Since(a.saved) < 10*time.Second {
		return
	}
	if a.p.Save(a.path) == nil {
		a.saved = time.Now()
		a.dirty = false
	}
}

// Flush saves a pending log write.
func (a *Access) Flush() {
	a.mu.Lock()
	dirty := a.dirty
	a.mu.Unlock()
	if dirty {
		a.save(true)
	}
}
