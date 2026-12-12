// Package pass is the password manager on the layer (docs/proposals/
// password-manager.md): entries whose bodies are sealed with Pass's vault
// key. The vault itself (key, member wraps, YubiKey wraps, approvals,
// rotation) is core/vault with Spec below; this package adds entries.
//
// Prototype: test data only. Nothing here reads ~/.password-store or gpg.
package pass

import (
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"

	"personal-layer/core/vault"
)

// Spec is Pass's vault: records under "pass.", every record marked test.
var Spec = vault.Spec{Name: "pass", Prefix: "pass.", Test: true}

// Collections (see docs/proposals/password-manager.md).
const (
	Entries = "pass.entry"  // {path, url, body (sealed), prev (sealed), changed, test}
	Wraps   = "pass.wrap"   // vault.Wrap
	Members = "pass.member" // vault.Member: a device's pass identity, public half
)

// RP is the FIDO2 relying party for Pass's YubiKey wraps.
const RP = "layer-pass"

type (
	Records    = vault.Records
	Wrap       = vault.Wrap
	Member     = vault.Member
	Unlocker   = vault.Unlocker
	HmacSecret = vault.HmacSecret
	Fido2Tool  = vault.Fido2Tool
)

var (
	ErrNoWrap     = vault.ErrNoWrap
	ErrWrongVault = vault.ErrWrongVault
)

const (
	KeySize        = vault.KeySize
	TestProtection = vault.TestProtection
)

type Entry struct {
	ID      string `json:"-"`
	Path    string `json:"path"`
	URL     string `json:"url,omitempty"`
	Body    string `json:"body"`
	Prev    string `json:"prev,omitempty"`
	Changed int64  `json:"changed"`
	Test    bool   `json:"test"`
}

func NewID() string                                       { return vault.NewID() }
func NewVaultKey() []byte                                 { return vault.NewVaultKey() }
func VaultID(key []byte) string                           { return Spec.VaultID(key) }
func SealedVault(sealed string) string                    { return Spec.SealedVault(sealed) }
func NewIdentity() (string, error)                        { return vault.NewIdentity() }
func RecipientOf(identity string) (string, error)         { return vault.RecipientOf(identity) }
func Fingerprint(recipient string) string                 { return vault.Fingerprint(recipient) }
func WrapTo(recipient string, key []byte) (string, error) { return vault.WrapTo(recipient, key) }
func UnwrapWith(identity, blob string) ([]byte, error) {
	return vault.UnwrapWith(identity, blob)
}

// Seal encrypts an entry's pass-format text for the record entryID.
func Seal(key []byte, entryID string, text []byte) (string, error) {
	return Spec.Seal(key, entryID, text)
}

// Open decrypts a body sealed for entryID.
func Open(key []byte, entryID, sealed string) ([]byte, error) {
	return Spec.Open(key, entryID, sealed)
}

func LoadEntries(r Records) []Entry {
	var out []Entry
	for _, id := range r.IDs(Entries) {
		var e Entry
		if vault.Decode(r.Get(Entries, id), &e) == nil && e.Path != "" {
			e.ID = id
			out = append(out, e)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Path < out[j].Path })
	return out
}

func LoadWraps(r Records) []Wrap     { return Spec.LoadWraps(r) }
func LoadMembers(r Records) []Member { return Spec.LoadMembers(r) }
func CurrentVault(wraps []Wrap) string {
	return vault.CurrentVault(wraps)
}
func Pending(members []Member, wraps []Wrap, v string) []Member {
	return vault.Pending(members, wraps, v)
}
func Join(r Records, m Member)                        { Spec.Join(r, m) }
func CreateVault(r Records, m Member) ([]byte, error) { return Spec.CreateVault(r, m) }
func Approve(r Records, key []byte, m Member, by string) error {
	return Spec.Approve(r, key, m, by)
}
func Revoke(r Records, id string) { Spec.Revoke(r, id) }
func FindMember(members []Member, q string) (Member, error) {
	return vault.FindMember(members, q)
}

// EnrollYubiKey adds a YubiKey (FIDO2 hmac-secret) wrap of Pass's vault.
func EnrollYubiKey(r Records, key []byte, hs HmacSecret, name string) error {
	return Spec.EnrollYubiKey(r, key, hs, name)
}

// Rotate replaces the vault key: every body (and prev) is re-sealed and the
// new key wrapped for every remaining phone or desktop member. YubiKey wraps
// can't be redone without the key present, so they are removed and returned.
func Rotate(r Records, oldKey []byte, by string) (newKey []byte, dropped []string, err error) {
	return Spec.Rotate(r, oldKey, by, vault.Rotation{Reseal: func(oldKey, newKey []byte) error {
		old := VaultID(oldKey)
		for _, e := range LoadEntries(r) {
			f := map[string]json.RawMessage{}
			for name, sealed := range map[string]string{"body": e.Body, "prev": e.Prev} {
				if sealed == "" || SealedVault(sealed) != old {
					continue
				}
				text, err := Open(oldKey, e.ID, sealed)
				if err != nil {
					return fmt.Errorf("%s: %w", e.Path, err)
				}
				s, err := Seal(newKey, e.ID, text)
				if err != nil {
					return err
				}
				f[name], _ = json.Marshal(s)
			}
			if len(f) > 0 {
				r.Set(Entries, e.ID, f)
			}
		}
		return nil
	}})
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
	r.Set(Entries, e.ID, vault.Encode(e))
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
	Spec.Wipe(r)
	return n
}

// IdentityUnlocker opens the wrap made for a member's pass identity.
type IdentityUnlocker struct {
	MemberID string
	Identity string
}

func (u IdentityUnlocker) v() vault.IdentityUnlocker {
	return vault.IdentityUnlocker{Spec: Spec, MemberID: u.MemberID, Identity: u.Identity}
}
func (u IdentityUnlocker) Protection() string { return u.v().Protection() }
func (u IdentityUnlocker) Unlock(wraps []Wrap, v string) ([]byte, error) {
	return u.v().Unlock(wraps, v)
}

// FIDO2Unlocker opens a YubiKey wrap of Pass's vault.
type FIDO2Unlocker struct{ Key HmacSecret }

func (u FIDO2Unlocker) v() vault.FIDO2Unlocker { return vault.FIDO2Unlocker{Spec: Spec, Key: u.Key} }
func (u FIDO2Unlocker) Protection() string     { return u.v().Protection() }
func (u FIDO2Unlocker) Unlock(wraps []Wrap, v string) ([]byte, error) {
	return u.v().Unlock(wraps, v)
}

// TestIdentityFile is the desktop's pass identity as a 0600 file
// (vault.TestIdentityFile for Pass's vault).
func TestIdentityFile(dir string) vault.TestIdentityFile {
	return vault.TestIdentityFile{Spec: Spec, Dir: dir}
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
