package vault

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"sort"
	"time"
)

// Spec names one vault (see the package doc).
type Spec struct {
	Name   string // "pass", "codes": in every crypto label and the sealed format
	Prefix string // "pass.", "totp.": its records are <Prefix>wrap and <Prefix>member
	// Test marks every wrap and member record test: true (the Pass prototype).
	Test bool
}

func (s Spec) Wraps() string   { return s.Prefix + "wrap" }   // {kind, vault, blob, member, name, by, created, [credential, salt, rp], test}
func (s Spec) Members() string { return s.Prefix + "member" } // {name, kind, recipient, created, removed, test}
// RP is the FIDO2 relying party for this vault's YubiKey wraps.
func (s Spec) RP() string { return "layer-" + s.Name }

// Records is what a vault needs from the layer (core.Layer on the desktop,
// LayerClient on the phone, a map in tests).
type Records interface {
	IDs(coll string) []string
	Get(coll, id string) map[string]json.RawMessage
	Set(coll, id string, fields map[string]json.RawMessage)
	Delete(coll, id string)
}

type Wrap struct {
	ID            string `json:"-"`
	Kind          string `json:"kind"` // phone, desktop, yubikey
	Vault         string `json:"vault"`
	Blob          string `json:"blob"`
	Member        string `json:"member,omitempty"`
	Name          string `json:"name,omitempty"`
	By            string `json:"by,omitempty"`
	Created       int64  `json:"created"`
	Credential    string `json:"credential,omitempty"`     // yubikey: FIDO2 credential id (base64)
	Salt          string `json:"salt,omitempty"`           // yubikey: hmac-secret salt (base64)
	RP            string `json:"rp,omitempty"`
	RecipientSeal string `json:"recipient_seal,omitempty"` // authenticated recipient pinned under the vault key at approval
	Test          bool   `json:"test"`
}

func wrapRecipientRecordID(memberID string) string {
	return "wrap-recipient:" + memberID
}

// Member is a device's identity for one vault, public half: what it
// publishes to ask for access.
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

// Decode fills v from a record's fields.
func Decode(rec map[string]json.RawMessage, v any) error {
	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}

// Encode turns v into record fields.
func Encode(v any) map[string]json.RawMessage {
	b, _ := json.Marshal(v)
	var m map[string]json.RawMessage
	json.Unmarshal(b, &m)
	return m
}

func (s Spec) LoadWraps(r Records) []Wrap {
	var out []Wrap
	for _, id := range r.IDs(s.Wraps()) {
		var w Wrap
		if Decode(r.Get(s.Wraps(), id), &w) == nil && w.Vault != "" {
			w.ID = id
			out = append(out, w)
		}
	}
	return out
}

func (s Spec) LoadMembers(r Records) []Member {
	var out []Member
	for _, id := range r.IDs(s.Members()) {
		var m Member
		if Decode(r.Get(s.Members(), id), &m) == nil && m.Recipient != "" {
			m.ID = id
			out = append(out, m)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Created < out[j].Created })
	return out
}

// CurrentVault picks the vault in use: the one with the most wraps, the
// oldest on a tie (two devices that each created a vault while apart).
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

// Join publishes a member's public half (asking for access).
func (s Spec) Join(r Records, m Member) {
	if m.Created == 0 {
		m.Created = time.Now().UnixMilli()
	}
	m.Test = s.Test
	m.Removed = false
	r.Set(s.Members(), m.ID, Encode(m))
}

// CreateVault makes a vault key and wraps it for m. Refuses if a vault exists.
func (s Spec) CreateVault(r Records, m Member) ([]byte, error) {
	if len(s.LoadWraps(r)) > 0 {
		return nil, errors.New("a vault already exists; ask an unlocked device to approve this one")
	}
	s.Join(r, m)
	key := NewVaultKey()
	return key, s.Approve(r, key, m, m.ID)
}

// Approve wraps the vault key for member m (a phone or desktop identity).
func (s Spec) Approve(r Records, key []byte, m Member, by string) error {
	blob, err := WrapTo(m.Recipient, key)
	if err != nil {
		return err
	}
	seal, err := s.Seal(key, wrapRecipientRecordID(m.ID), []byte(m.Recipient))
	if err != nil {
		return err
	}
	r.Set(s.Wraps(), m.ID, Encode(Wrap{
		Kind: m.Kind, Vault: s.VaultID(key), Blob: blob, Member: m.ID, Name: m.Name,
		By: by, Created: time.Now().UnixMilli(), RecipientSeal: seal, Test: s.Test,
	}))
	return nil
}

// AddYubiKey stores a FIDO2 hmac-secret wrap.
func (s Spec) AddYubiKey(r Records, key []byte, id, name, rp, credential, salt string, hmacSecret, saltBytes []byte) error {
	blob, err := s.WrapWithSecret(hmacSecret, saltBytes, key)
	if err != nil {
		return err
	}
	r.Set(s.Wraps(), id, Encode(Wrap{
		Kind: "yubikey", Vault: s.VaultID(key), Blob: blob, Name: name, RP: rp,
		Credential: credential, Salt: salt, Created: time.Now().UnixMilli(), Test: s.Test,
	}))
	return nil
}

// Revoke removes a device's wrap and marks its member record removed. Its
// copy of the vault key still opens old sealed values: follow with Rotate.
func (s Spec) Revoke(r Records, id string) {
	r.Delete(s.Wraps(), id)
	r.Set(s.Members(), id, map[string]json.RawMessage{"removed": json.RawMessage("true")})
}

// Rotation says what an app does when its vault key is replaced.
type Rotation struct {
	// Reseal re-seals every value the app sealed with oldKey under newKey.
	// Wraps of other vaults (two devices made one while apart) are removed
	// by Rotate, so an app whose values may still be sealed under one should
	// refuse here (Codes does) rather than lose them.
	Reseal func(oldKey, newKey []byte) error
	// PinnedRecipients optionally maps member ID -> locally pinned recipient
	// public key known to the rotating device (never synced via the layer).
	// When present for a member, it must match m.Recipient before re-wrapping.
	PinnedRecipients map[string]string
}

func (s Spec) verifiedApprovedRecipient(oldKey []byte, w Wrap) (string, bool) {
	if w.RecipientSeal == "" {
		return "", false
	}
	pt, err := s.Open(oldKey, wrapRecipientRecordID(w.Member), w.RecipientSeal)
	if err != nil || len(pt) == 0 {
		return "", false
	}
	return string(pt), true
}

func (s Spec) verifiedRotateTarget(oldKey []byte, by string, w Wrap, m Member, pinned map[string]string) (Member, bool) {
	if localPin := pinned[w.Member]; localPin != "" {
		if m.Recipient != localPin {
			if w.Member == by {
				m.Recipient = localPin
				return m, true
			}
			return Member{}, false
		}
		if w.RecipientSeal != "" {
			approved, ok := s.verifiedApprovedRecipient(oldKey, w)
			if !ok || approved != localPin {
				if w.Member == by {
					return m, true
				}
				return Member{}, false
			}
		}
		return m, true
	}
	approved, ok := s.verifiedApprovedRecipient(oldKey, w)
	if !ok || approved != m.Recipient {
		return Member{}, false
	}
	return m, true
}

// Rotate replaces the vault key: the app re-seals its values, then the new
// key is wrapped for every remaining phone or desktop member whose recipient
// matches its authenticated approval binding. Members with missing or
// mismatched approval bindings lose their wrap and must be re-approved.
// YubiKey wraps can't be redone without the key present, so they are removed
// and returned.
func (s Spec) Rotate(r Records, oldKey []byte, by string, rot Rotation) (newKey []byte, dropped []string, err error) {
	newKey = NewVaultKey()
	old := s.VaultID(oldKey)
	if rot.Reseal != nil {
		if err := rot.Reseal(oldKey, newKey); err != nil {
			return nil, nil, err
		}
	}
	members := map[string]Member{}
	for _, m := range s.LoadMembers(r) {
		if m.Removed {
			continue
		}
		members[m.ID] = m
	}
	for _, w := range s.LoadWraps(r) {
		m, isMember := members[w.Member]
		if w.Vault == old && isMember && w.Kind != "yubikey" {
			if target, ok := s.verifiedRotateTarget(oldKey, by, w, m, rot.PinnedRecipients); ok {
				if err := s.Approve(r, newKey, target, by); err != nil {
					return nil, nil, err
				}
				continue
			}
		}
		// YubiKey wraps, wraps of revoked or unverified members, and leftovers of other vaults.
		r.Delete(s.Wraps(), w.ID)
		if w.Kind == "yubikey" && w.Vault == old {
			dropped = append(dropped, w.Name)
		}
	}
	return newKey, dropped, nil
}

// Wipe deletes every wrap and member record of this vault.
func (s Spec) Wipe(r Records) {
	for _, id := range r.IDs(s.Wraps()) {
		r.Delete(s.Wraps(), id)
	}
	for _, id := range r.IDs(s.Members()) {
		r.Delete(s.Members(), id)
	}
}

// Unlocker recovers the vault key from one of the wraps. A desktop uses
// one of: TestIdentityFile (prototype) or FIDO2Unlocker (a YubiKey wrap).
type Unlocker interface {
	Unlock(wraps []Wrap, vault string) ([]byte, error)
	// Protection says what guards the secret behind this unlocker (shown by the CLI).
	Protection() string
}

// IdentityUnlocker opens the wrap made for a member identity of vault Spec.
type IdentityUnlocker struct {
	Spec     Spec
	MemberID string
	Identity string
}

var ErrNoWrap = errors.New("no wrap for this device: ask an unlocked device to approve it")

func (u IdentityUnlocker) Protection() string { return "member identity" }

func (u IdentityUnlocker) Unlock(wraps []Wrap, vault string) ([]byte, error) {
	s := u.Spec
	for _, w := range wraps {
		if w.Vault == vault && w.Member == u.MemberID && w.Kind != "yubikey" {
			key, err := UnwrapWith(u.Identity, w.Blob)
			if err != nil {
				return nil, err
			}
			if s.VaultID(key) != vault {
				return nil, errors.New("wrap holds the wrong vault key")
			}
			return key, nil
		}
	}
	return nil, ErrNoWrap
}
