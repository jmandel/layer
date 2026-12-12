// Package access decides which principal may read or write which records,
// the same way on every device: the Android layer app asks it for each
// provider call (principal = calling package), and the desktop CLI asks it
// for each command (principal = $LAYER_PRINCIPAL, e.g. "helper:fetch-logos";
// unset = the owner at the terminal, the admin).
//
// Model:
//
//   - Everything is addressed as "coll/id". A prefix matches that string, so
//     "totp." covers every totp.* collection and "_meta.coll/totp." covers the
//     Trash descriptions of those collections. Prefixes end in "." or "/".
//   - Namespaces: each app declares the prefixes it owns (Android manifest
//     meta-data "dev.mandel.layer.namespaces"; helpers in the policy file).
//     An owner reads and writes its namespaces freely. A declaration is
//     refused if it overlaps another principal's namespace or a reservation
//     (well-known prefixes kept for their apps, so another app can't claim
//     "pass." first). "_meta.coll/<P>" may be declared only for a P inside the
//     principal's own namespaces.
//   - Shared prefixes (by default "test.") are open to every principal.
//   - Grants: explicit, local (never synced) cross-namespace access, given by
//     the owner in the layer app: {principal, prefix, write, fields}. With
//     fields set, reads return only those fields and writes may touch only
//     them.
//   - The admin principal (the layer app itself, or the desktop owner) may do
//     anything. Owner-only operations (Trash across apps, devices) live there.
//   - Listings (ids, list, deleted) are filtered, so names outside a
//     principal's view never leak.
package access

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"
)

type Grant struct {
	Principal string   `json:"principal"`
	Prefix    string   `json:"prefix"`
	Write     bool     `json:"write,omitempty"`
	Fields    []string `json:"fields,omitempty"` // empty: every field
	At        int64    `json:"at,omitempty"`
}

// Request is an app asking for a grant; the owner allows or denies it.
type Request struct {
	Grant
	Reason string `json:"reason,omitempty"`
}

// Event is one entry of the local access log.
type Event struct {
	At        int64  `json:"at"`
	Principal string `json:"principal"`
	Coll      string `json:"coll"`
	Op        string `json:"op"` // read, write, delete
	Records   int    `json:"records"`
	Denied    bool   `json:"denied,omitempty"`
}

const logMax = 300

// Policy is one device's access policy. Safe for concurrent use.
type Policy struct {
	mu         sync.Mutex
	Admin      string              `json:"admin"`
	Reserved   map[string]string   `json:"reserved,omitempty"`   // prefix → principal it's kept for
	Shared     []string            `json:"shared,omitempty"`     // prefixes open to all
	Namespaces map[string][]string `json:"namespaces,omitempty"` // principal → owned prefixes
	Grants     []Grant             `json:"grants,omitempty"`
	Requests   []Request           `json:"requests,omitempty"`
	Log        []Event             `json:"log,omitempty"`
}

// Well-known principals.
const (
	Codes      = "dev.mandel.layer.totp"
	Pass       = "dev.mandel.layer.pass"
	AntennaPod = "dev.mandel.antennapod"
	Voice      = "dev.mandel.voice"
	FetchLogos = "helper:fetch-logos"
)

// Default is the starting policy: reservations for the known apps, "test."
// shared, and the logo helper's namespace plus its field-scoped read of
// account names (never secrets).
func Default(admin string) *Policy {
	p := &Policy{
		Admin:      admin,
		Reserved:   map[string]string{},
		Shared:     []string{"test."},
		Namespaces: map[string][]string{},
	}
	for prefix, owner := range map[string]string{
		"totp.account/": Codes, "totp.usage/": Codes, "totp.wrap/": Codes, "totp.member/": Codes, "pass.": Pass, "antennapod.": AntennaPod, "voice.": Voice,
	} {
		p.Reserved[prefix] = owner
		p.Reserved["_meta.coll/"+prefix] = owner
	}
	// totp.logo is written by the helper and read by Codes.
	p.Reserved["totp.logo/"] = FetchLogos
	p.Namespaces[FetchLogos] = []string{"totp.logo/"}
	p.Grants = []Grant{
		{Principal: FetchLogos, Prefix: "totp.account/", Fields: []string{"issuer", "label"}},
		{Principal: Codes, Prefix: "totp.logo/"},
	}
	return p
}

// Load reads a policy file; a missing file gives Default(admin).
func Load(path, admin string) (*Policy, error) {
	p := Default(admin)
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return p, nil
	}
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(b, p); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	p.Admin = admin
	return p, nil
}

// MarshalJSON snapshots the policy under its lock.
func (p *Policy) JSON() []byte {
	p.mu.Lock()
	defer p.mu.Unlock()
	type plain Policy
	b, _ := json.MarshalIndent((*plain)(p), "", "  ")
	return b
}

func (p *Policy) Save(path string) error {
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, p.JSON(), 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

func validPrefix(s string) bool {
	return len(s) > 1 && (strings.HasSuffix(s, ".") || strings.HasSuffix(s, "/")) && !strings.ContainsAny(s, " ,")
}

func overlap(a, b string) bool { return strings.HasPrefix(a, b) || strings.HasPrefix(b, a) }

func has(prefixes []string, res string) bool {
	for _, p := range prefixes {
		if strings.HasPrefix(res, p) {
			return true
		}
	}
	return false
}

// Declare sets principal's namespaces to the acceptable subset of prefixes
// (the manifest is the source of truth, so dropped prefixes are released).
func (p *Policy) Declare(principal string, prefixes []string) (accepted, refused []string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if principal == "" || principal == p.Admin {
		return nil, prefixes
	}
	// Plain prefixes first, then "_meta.coll/<P>" checked against them.
	sorted := slices.Clone(prefixes)
	sort.SliceStable(sorted, func(i, j int) bool { return !strings.HasPrefix(sorted[i], "_") && strings.HasPrefix(sorted[j], "_") })
	for _, pre := range sorted {
		if p.acceptable(principal, pre, accepted) {
			accepted = append(accepted, pre)
		} else {
			refused = append(refused, pre)
		}
	}
	if len(accepted) == 0 {
		delete(p.Namespaces, principal)
	} else {
		p.Namespaces[principal] = accepted
	}
	return accepted, refused
}

func (p *Policy) acceptable(principal, pre string, mine []string) bool {
	if !validPrefix(pre) {
		return false
	}
	if strings.HasPrefix(pre, "_") {
		inner, ok := strings.CutPrefix(pre, "_meta.coll/")
		if !ok || inner == "" || strings.HasPrefix(inner, "_") {
			return false
		}
		// The described collection must be wholly inside one of its namespaces.
		if !has(mine, inner) {
			return false
		}
	}
	for r, owner := range p.Reserved {
		if owner != principal && overlap(r, pre) {
			return false
		}
	}
	for other, ns := range p.Namespaces {
		if other == principal {
			continue
		}
		for _, o := range ns {
			if overlap(o, pre) {
				return false
			}
		}
	}
	for _, s := range p.Shared {
		if overlap(s, pre) {
			return false
		}
	}
	return true
}

// view says what principal may do with record coll/id: whether it may read
// it, which fields (nil = all), and whether (and which fields) it may write.
type view struct {
	read, write           bool
	readAll, writeAll     bool
	readFields, writeFlds []string
}

// Meta is the layer's collection of Trash descriptions; its record ids are
// collection names, so its records are addressed "_meta.coll/<coll>/".
const Meta = "_meta.coll"

func resource(coll, id string) string {
	if coll == Meta {
		return coll + "/" + id + "/"
	}
	return coll + "/" + id
}

func (p *Policy) viewLocked(principal, coll, id string) view {
	res := resource(coll, id)
	if principal == p.Admin || has(p.Namespaces[principal], res) || has(p.Shared, res) {
		return view{read: true, write: true, readAll: true, writeAll: true}
	}
	var v view
	for _, g := range p.Grants {
		if g.Principal != principal || !strings.HasPrefix(res, g.Prefix) {
			continue
		}
		v.read = true
		if len(g.Fields) == 0 {
			v.readAll = true
		} else {
			v.readFields = append(v.readFields, g.Fields...)
		}
		if g.Write {
			v.write = true
			if len(g.Fields) == 0 {
				v.writeAll = true
			} else {
				v.writeFlds = append(v.writeFlds, g.Fields...)
			}
		}
	}
	return v
}

// CanSeeCollection reports whether any record of coll could be visible
// (used for a quick refusal before reading a collection).
func (p *Policy) CanSeeCollection(principal, coll string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if principal == p.Admin {
		return true
	}
	c := coll + "/"
	check := func(pre string) bool { return overlap(pre, c) }
	for _, pre := range p.Namespaces[principal] {
		if check(pre) {
			return true
		}
	}
	for _, pre := range p.Shared {
		if check(pre) {
			return true
		}
	}
	for _, g := range p.Grants {
		if g.Principal == principal && check(g.Prefix) {
			return true
		}
	}
	return false
}

// FilterIDs keeps the ids of coll whose records principal may read.
func (p *Policy) FilterIDs(principal, coll string, ids []string) []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := []string{}
	for _, id := range ids {
		if p.viewLocked(principal, coll, id).read {
			out = append(out, id)
		}
	}
	return out
}

// FilterRecord returns the fields of coll/id that principal may read, or nil
// if it may not read the record at all.
func (p *Policy) FilterRecord(principal, coll, id string, rec map[string]json.RawMessage) map[string]json.RawMessage {
	p.mu.Lock()
	v := p.viewLocked(principal, coll, id)
	p.mu.Unlock()
	if !v.read || rec == nil {
		return nil
	}
	if v.readAll {
		return rec
	}
	out := map[string]json.RawMessage{}
	for _, f := range v.readFields {
		if val, ok := rec[f]; ok {
			out[f] = val
		}
	}
	return out
}

// ErrDenied is wrapped by every refusal.
var ErrDenied = errors.New("access denied")

// CheckWrite allows setting fields of coll/id (fields nil = deleting the record).
func (p *Policy) CheckWrite(principal, coll, id string, fields []string) error {
	p.mu.Lock()
	v := p.viewLocked(principal, coll, id)
	p.mu.Unlock()
	switch {
	case v.writeAll:
		return nil
	case v.write && fields != nil:
		for _, f := range fields {
			if !slices.Contains(v.writeFlds, f) {
				return fmt.Errorf("%w: %s may not write %s.%s", ErrDenied, principal, coll, f)
			}
		}
		return nil
	}
	return fmt.Errorf("%w: %s may not write %s", ErrDenied, principal, coll)
}

// CheckRead allows reading coll/id.
func (p *Policy) CheckRead(principal, coll, id string) error {
	p.mu.Lock()
	v := p.viewLocked(principal, coll, id)
	p.mu.Unlock()
	if !v.read {
		return fmt.Errorf("%w: %s may not read %s", ErrDenied, principal, coll)
	}
	return nil
}

// Ask records a request for a grant (replacing an older one for the same
// principal and prefix). Requests for prefixes the principal can't be granted
// (another app's "_meta.coll" or the layer's own "_" collections) are refused.
func (p *Policy) Ask(r Request) error {
	if !validPrefix(r.Prefix) || strings.HasPrefix(r.Prefix, "_") {
		return fmt.Errorf("%w: can't request %q", ErrDenied, r.Prefix)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if r.At == 0 {
		r.At = time.Now().UnixMilli()
	}
	p.Requests = slices.DeleteFunc(p.Requests, func(o Request) bool { return o.Principal == r.Principal && o.Prefix == r.Prefix })
	p.Requests = append(p.Requests, r)
	return nil
}

// Allow turns a pending request into a grant.
func (p *Policy) Allow(principal, prefix string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	i := slices.IndexFunc(p.Requests, func(o Request) bool { return o.Principal == principal && o.Prefix == prefix })
	if i < 0 {
		return errors.New("no such request")
	}
	g := p.Requests[i].Grant
	g.At = time.Now().UnixMilli()
	p.Requests = slices.Delete(p.Requests, i, i+1)
	p.Grants = slices.DeleteFunc(p.Grants, func(o Grant) bool { return o.Principal == principal && o.Prefix == prefix })
	p.Grants = append(p.Grants, g)
	return nil
}

// Deny drops a pending request.
func (p *Policy) Deny(principal, prefix string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.Requests = slices.DeleteFunc(p.Requests, func(o Request) bool { return o.Principal == principal && o.Prefix == prefix })
}

// Revoke removes a grant.
func (p *Policy) Revoke(principal, prefix string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.Grants = slices.DeleteFunc(p.Grants, func(o Grant) bool { return o.Principal == principal && o.Prefix == prefix })
}

// Forget drops everything held for a principal (an uninstalled app).
func (p *Policy) Forget(principal string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	delete(p.Namespaces, principal)
	p.Grants = slices.DeleteFunc(p.Grants, func(o Grant) bool { return o.Principal == principal })
	p.Requests = slices.DeleteFunc(p.Requests, func(o Request) bool { return o.Principal == principal })
}

// Record appends to the local access log (admin access isn't logged).
func (p *Policy) Record(e Event) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if e.Principal == p.Admin {
		return
	}
	if e.At == 0 {
		e.At = time.Now().UnixMilli()
	}
	p.Log = append(p.Log, e)
	if len(p.Log) > logMax {
		p.Log = slices.Clone(p.Log[len(p.Log)-logMax:])
	}
}
