package vault

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// TestIdentityFile is a desktop's identity for one vault kept as a 0600 file
// (<dir>/identity, with <dir>/member.json naming it). Prototype only: it
// sits behind the same Unlocker interface as FIDO2Unlocker, which replaces
// it once the identity (or the vault key directly) is wrapped by a YubiKey.
// The file is read only when the vault is unlocked.
type TestIdentityFile struct {
	Spec Spec
	Dir  string
}

const TestProtection = "test identity, not YubiKey-protected"

type memberFile struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

func (f TestIdentityFile) noIdentity() error {
	return fmt.Errorf("no %s identity on this desktop: run `layer %s request`", f.Spec.Name, f.Spec.Name)
}

func (f TestIdentityFile) Exists() bool {
	_, err := os.Stat(filepath.Join(f.Dir, "identity"))
	return err == nil
}

// Create makes the identity if there is none (named name) and returns the
// member record this desktop publishes.
func (f TestIdentityFile) Create(name string) (Member, error) {
	if !f.Exists() {
		if err := os.MkdirAll(f.Dir, 0o700); err != nil {
			return Member{}, err
		}
		id, err := NewIdentity()
		if err != nil {
			return Member{}, err
		}
		b, _ := json.Marshal(memberFile{ID: NewID(), Name: name})
		if err := os.WriteFile(filepath.Join(f.Dir, "member.json"), b, 0o600); err != nil {
			return Member{}, err
		}
		if err := os.WriteFile(filepath.Join(f.Dir, "identity"), []byte(id+"\n"), 0o600); err != nil {
			return Member{}, err
		}
	}
	return f.Member()
}

// Member is this desktop's member record (public half only).
func (f TestIdentityFile) Member() (Member, error) {
	b, err := os.ReadFile(filepath.Join(f.Dir, "member.json"))
	if err != nil {
		return Member{}, f.noIdentity()
	}
	var m memberFile
	if err := json.Unmarshal(b, &m); err != nil {
		return Member{}, err
	}
	id, err := os.ReadFile(filepath.Join(f.Dir, "identity"))
	if err != nil {
		return Member{}, f.noIdentity()
	}
	rcpt, err := RecipientOf(string(id))
	return Member{ID: m.ID, Name: m.Name, Kind: "desktop", Recipient: rcpt}, err
}

func (f TestIdentityFile) Unlock(wraps []Wrap, vault string) ([]byte, error) {
	m, err := f.Member()
	if err != nil {
		return nil, err
	}
	id, err := os.ReadFile(filepath.Join(f.Dir, "identity"))
	if err != nil {
		return nil, f.noIdentity()
	}
	defer clear(id)
	return IdentityUnlocker{Spec: f.Spec, MemberID: m.ID, Identity: string(id)}.Unlock(wraps, vault)
}

func (f TestIdentityFile) Protection() string {
	return TestProtection + " (" + filepath.Join(f.Dir, "identity") + ", mode 0600)"
}

func normCode(s string) string {
	return strings.ToUpper(strings.NewReplacer("-", "", " ", "").Replace(s))
}

// FindMember finds a member by id, name (case-insensitive) or key code
// (Fingerprint; dashes optional, a unique prefix of 4+ characters is enough).
func FindMember(members []Member, q string) (Member, error) {
	var hits []Member
	for _, m := range members {
		if m.ID == q || strings.EqualFold(m.Name, q) {
			return m, nil
		}
		if n := normCode(q); len(n) >= 4 && strings.HasPrefix(normCode(Fingerprint(m.Recipient)), n) {
			hits = append(hits, m)
		}
	}
	switch len(hits) {
	case 1:
		return hits[0], nil
	case 0:
		return Member{}, fmt.Errorf("no device %q", q)
	}
	return Member{}, fmt.Errorf("%q matches %d devices; give more of the code", q, len(hits))
}
