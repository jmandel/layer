package pass

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
)

// Collections (see docs/proposals/password-manager.md).
const (
	Entries = "pass.entry"  // {path, url, body (sealed), prev (sealed), changed, test}
	Wraps   = "pass.wrap"   // {kind, vault, blob, member, name, by, created, [credential, salt, rp], test}
	Members = "pass.member" // {name, kind, recipient, created, test}: a device's pass identity, public half
)

// Records is what the vault needs from the layer (core.Layer on the desktop,
// LayerClient on the phone, a map in tests).
type Records interface {
	IDs(coll string) []string
	Get(coll, id string) map[string]json.RawMessage
	Set(coll, id string, fields map[string]json.RawMessage)
	Delete(coll, id string)
}

type Entry struct {
	ID      string `json:"-"`
	Path    string `json:"path"`
	URL     string `json:"url,omitempty"`
	Body    string `json:"body"`
	Prev    string `json:"prev,omitempty"`
	Changed int64  `json:"changed"`
	Test    bool   `json:"test"`
}

type Wrap struct {
	ID         string `json:"-"`
	Kind       string `json:"kind"` // phone, desktop, yubikey
	Vault      string `json:"vault"`
	Blob       string `json:"blob"`
	Member     string `json:"member,omitempty"`
	Name       string `json:"name,omitempty"`
	By         string `json:"by,omitempty"`
	Created    int64  `json:"created"`
	Credential string `json:"credential,omitempty"` // yubikey: FIDO2 credential id (base64)
	Salt       string `json:"salt,omitempty"`       // yubikey: hmac-secret salt (base64)
	RP         string `json:"rp,omitempty"`
	Test       bool   `json:"test"`
}

type Member struct {
	ID        string `json:"-"`
	Name      string `json:"name"`
	Kind      string `json:"kind"`
	Recipient string `json:"recipient"`
	Created   int64  `json:"created"`
	Test      bool   `json:"test"`
	// Removed: revoked, or its request denied. Kept (not deleted) so the device
	// can tell that from a wipe and waits to be asked again; Join clears it.
	Removed bool `json:"removed"`
}

func NewID() string {
	b := make([]byte, 8)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func decode(rec map[string]json.RawMessage, v any) error {
	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}

func encode(v any) map[string]json.RawMessage {
	b, _ := json.Marshal(v)
	var m map[string]json.RawMessage
	json.Unmarshal(b, &m)
	return m
}

func LoadEntries(r Records) []Entry {
	var out []Entry
	for _, id := range r.IDs(Entries) {
		var e Entry
		if decode(r.Get(Entries, id), &e) == nil && e.Path != "" {
			e.ID = id
			out = append(out, e)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Path < out[j].Path })
	return out
}

func LoadWraps(r Records) []Wrap {
	var out []Wrap
	for _, id := range r.IDs(Wraps) {
		var w Wrap
		if decode(r.Get(Wraps, id), &w) == nil && w.Vault != "" {
			w.ID = id
			out = append(out, w)
		}
	}
	return out
}

func LoadMembers(r Records) []Member {
	var out []Member
	for _, id := range r.IDs(Members) {
		var m Member
		if decode(r.Get(Members, id), &m) == nil && m.Recipient != "" {
			m.ID = id
			out = append(out, m)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Created < out[j].Created })
	return out
}

// CurrentVault picks the vault in use: the one with the most wraps, the
// oldest on a tie (two phones that each created a vault while apart).
func CurrentVault(wraps []Wrap) string {
	count := map[string]int{}
	first := map[string]int64{}
	for _, w := range wraps {
		count[w.Vault]++
		if f, ok := first[w.Vault]; !ok || w.Created < f {
			first[w.Vault] = w.Created
		}
	}
	best := ""
	for v := range count {
		if best == "" || count[v] > count[best] || (count[v] == count[best] && (first[v] < first[best] || first[v] == first[best] && v < best)) {
			best = v
		}
	}
	return best
}

// Pending lists members with no wrap for vault: devices asking to open it.
func Pending(members []Member, wraps []Wrap, vault string) []Member {
	have := map[string]bool{}
	for _, w := range wraps {
		if w.Vault == vault {
			have[w.Member] = true
		}
	}
	var out []Member
	for _, m := range members {
		if !have[m.ID] && !m.Removed {
			out = append(out, m)
		}
	}
	return out
}

// Join publishes a member's public half.
func Join(r Records, m Member) {
	if m.Created == 0 {
		m.Created = time.Now().UnixMilli()
	}
	m.Test = true
	m.Removed = false
	r.Set(Members, m.ID, encode(m))
}

// CreateVault makes a vault key and wraps it for m. Refuses if a vault exists.
func CreateVault(r Records, m Member) ([]byte, error) {
	if len(LoadWraps(r)) > 0 {
		return nil, errors.New("a vault already exists; ask an unlocked device to approve this one")
	}
	Join(r, m)
	key := NewVaultKey()
	return key, Approve(r, key, m, m.ID)
}

// Approve wraps the vault key for member m (a phone or desktop identity).
func Approve(r Records, key []byte, m Member, by string) error {
	blob, err := WrapTo(m.Recipient, key)
	if err != nil {
		return err
	}
	r.Set(Wraps, m.ID, encode(Wrap{
		Kind: m.Kind, Vault: VaultID(key), Blob: blob, Member: m.ID, Name: m.Name,
		By: by, Created: time.Now().UnixMilli(), Test: true,
	}))
	return nil
}

// AddYubiKey stores a FIDO2 hmac-secret wrap made by WrapWithSecret.
func AddYubiKey(r Records, key []byte, id, name, rp, credential, salt string, hmacSecret, saltBytes []byte) error {
	blob, err := WrapWithSecret(hmacSecret, saltBytes, key)
	if err != nil {
		return err
	}
	r.Set(Wraps, id, encode(Wrap{
		Kind: "yubikey", Vault: VaultID(key), Blob: blob, Name: name, RP: rp,
		Credential: credential, Salt: salt, Created: time.Now().UnixMilli(), Test: true,
	}))
	return nil
}

// Revoke removes a device's wrap and marks its member record removed. Its copy of the vault
// key still works on old bodies: follow with Rotate.
func Revoke(r Records, id string) {
	r.Delete(Wraps, id)
	r.Set(Members, id, map[string]json.RawMessage{"removed": json.RawMessage("true")})
}

// Rotate replaces the vault key: every body (and prev) is re-sealed and the
// new key wrapped for every remaining phone or desktop member. YubiKey wraps
// can't be redone without the key present, so they are removed and returned.
func Rotate(r Records, oldKey []byte, by string) (newKey []byte, dropped []string, err error) {
	newKey = NewVaultKey()
	old := VaultID(oldKey)
	for _, e := range LoadEntries(r) {
		f := map[string]json.RawMessage{}
		for name, sealed := range map[string]string{"body": e.Body, "prev": e.Prev} {
			if sealed == "" || SealedVault(sealed) != old {
				continue
			}
			text, err := Open(oldKey, e.ID, sealed)
			if err != nil {
				return nil, nil, fmt.Errorf("%s: %w", e.Path, err)
			}
			s, err := Seal(newKey, e.ID, text)
			if err != nil {
				return nil, nil, err
			}
			f[name], _ = json.Marshal(s)
		}
		if len(f) > 0 {
			r.Set(Entries, e.ID, f)
		}
	}
	members := map[string]Member{}
	for _, m := range LoadMembers(r) {
		if m.Removed {
			continue
		}
		members[m.ID] = m
	}
	for _, w := range LoadWraps(r) {
		m, isMember := members[w.Member]
		if w.Vault == old && isMember && w.Kind != "yubikey" {
			if err := Approve(r, newKey, m, by); err != nil {
				return nil, nil, err
			}
			continue
		}
		// YubiKey wraps, wraps of revoked members, and leftovers of other vaults.
		r.Delete(Wraps, w.ID)
		if w.Kind == "yubikey" && w.Vault == old {
			dropped = append(dropped, w.Name)
		}
	}
	return newKey, dropped, nil
}

// Find returns the entry at path.
func Find(r Records, path string) (Entry, bool) {
	for _, e := range LoadEntries(r) {
		if e.Path == path {
			return e, true
		}
	}
	return Entry{}, false
}

// Put writes text to the entry at path (creating it), keeping the previous
// body in prev.
func Put(r Records, key []byte, path, url, text string) (Entry, error) {
	path = strings.Trim(path, "/")
	if path == "" {
		return Entry{}, errors.New("empty path")
	}
	e, ok := Find(r, path)
	if !ok {
		e = Entry{ID: NewID(), Path: path}
	}
	sealed, err := Seal(key, e.ID, []byte(text))
	if err != nil {
		return Entry{}, err
	}
	if ok {
		e.Prev = e.Body
	}
	e.Body = sealed
	if url != "" {
		e.URL = url
	}
	e.Changed = time.Now().UnixMilli()
	e.Test = true
	r.Set(Entries, e.ID, encode(e))
	return e, nil
}

// Remove deletes the entry at path (it goes to the layer's Trash).
func Remove(r Records, path string) error {
	e, ok := Find(r, path)
	if !ok {
		return fmt.Errorf("%s: not in the vault", path)
	}
	r.Delete(Entries, e.ID)
	return nil
}

// Reveal decrypts an entry's body.
func Reveal(key []byte, e Entry) (Body, error) {
	b, err := Open(key, e.ID, e.Body)
	return Body(b), err
}

// Wipe deletes every test entry and every wrap and member record.
func Wipe(r Records) int {
	n := 0
	for _, e := range LoadEntries(r) {
		if e.Test {
			r.Delete(Entries, e.ID)
			n++
		}
	}
	for _, id := range r.IDs(Wraps) {
		r.Delete(Wraps, id)
	}
	for _, id := range r.IDs(Members) {
		r.Delete(Members, id)
	}
	return n
}

// Unlocker recovers the vault key from one of the wraps. A desktop uses
// one of: TestIdentityFile (prototype) or FIDO2Unlocker (a YubiKey wrap).
type Unlocker interface {
	Unlock(wraps []Wrap, vault string) ([]byte, error)
	// Protection says what guards the secret behind this unlocker (shown by the CLI).
	Protection() string
}

// IdentityUnlocker opens the wrap made for a member identity.
type IdentityUnlocker struct {
	MemberID string
	Identity string
}

var ErrNoWrap = errors.New("no wrap for this device: ask an unlocked device to approve it")

func (u IdentityUnlocker) Protection() string { return "member identity" }

func (u IdentityUnlocker) Unlock(wraps []Wrap, vault string) ([]byte, error) {
	for _, w := range wraps {
		if w.Vault == vault && w.Member == u.MemberID && w.Kind != "yubikey" {
			key, err := UnwrapWith(u.Identity, w.Blob)
			if err != nil {
				return nil, err
			}
			if VaultID(key) != vault {
				return nil, errors.New("wrap holds the wrong vault key")
			}
			return key, nil
		}
	}
	return nil, ErrNoWrap
}

// SampleEntries are obviously fake entries for trying the app ("Add sample entries").
func SampleEntries() []struct{ Path, URL, Text string } {
	gen := func() string { p, _ := Generate(20, Lower, Upper, Digits, Symbols); return p }
	return []struct{ Path, URL, Text string }{
		{"example/bank", "bank.example.com", gen() + "\nlogin: test-user\nnote: TEST DATA, not a real account"},
		{"example/email", "mail.example.com", gen() + "\nlogin: test@example.com"},
		{"example/shop", "shop.example.org", gen() + "\nlogin: shopper\nsecurity question: blue"},
		{"social/example-chat", "chat.example.net", gen() + "\nusername: tester"},
		{"social/example-photos", "photos.example.net", gen() + "\nemail: tester@example.net"},
		{"work/example-vpn", "vpn.example.com", gen() + "\nlogin: t.user"},
		{"work/example-wiki", "wiki.example.com", gen() + "\nlogin: t.user\nurl: https://wiki.example.com/login"},
		// RFC 6238 test secret ("12345678901234567890" in base32).
		{"2fa-test/example-totp", "totp.example.com", gen() + "\nlogin: otp-tester\notpauth://totp/Example:otp-tester?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Example"},
		{"wifi/example-home", "", gen() + "\nssid: EXAMPLE-NET"},
		{"apps/example-android", "com.example.android", gen() + "\nlogin: app-tester"},
		{"misc/example-pin", "", "0000\nnote: fake PIN"},
		{"misc/example-notes", "", gen() + "\nline one\nline two\nkey: value"},
	}
}
