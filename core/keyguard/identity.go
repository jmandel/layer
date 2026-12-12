package keyguard

import (
	"crypto/hkdf"
	"crypto/sha256"
	"errors"
	"fmt"
	"time"

	"personal-layer/core/vault"
)

// Identity is this desktop's member identity for one vault (core/vault:
// Pass, Codes): an age hybrid (ML-KEM-768 + X25519) secret, the counterpart
// of a phone's Keystore-wrapped identity. The member record (ID, name,
// recipient) is public; the secret is sealed with AES-256-GCM under
//
//	HKDF-SHA256(data key, Salt, "personal-layer/keyguard/v1\0identity\0<vault>")
//
// so it opens with the same unlock as the device key (one PIN + touch, or
// the recovery code) but under its own key and salt. The AAD binds the
// device, the vault name and the public member record, so a sealed secret
// can't be moved to another vault or paired with another recipient.
type Identity struct {
	Member    string    `json:"member"`
	Name      string    `json:"name"`
	Recipient string    `json:"recipient"`
	Salt      []byte    `json:"salt"`
	Nonce     []byte    `json:"nonce"`
	Sealed    []byte    `json:"sealed"`
	Added     time.Time `json:"added"`
}

func (f *File) identityKey(dek []byte, vaultName string, id *Identity) ([]byte, error) {
	if len(dek) != 32 {
		return nil, errors.New("bad data key")
	}
	return hkdf.Key(sha256.New, dek, id.Salt, domain+"\x00identity\x00"+vaultName, 32)
}

func (f *File) identityAAD(vaultName string, id *Identity) []byte {
	return []byte(domain + "\x00identity\x00" + f.Device + "\x00" + vaultName + "\x00" + id.Member + "\x00" + id.Recipient)
}

// SetIdentity seals secret (an age identity string) as this desktop's
// identity for vaultName, replacing any. dek must open this file.
func (f *File) SetIdentity(dek []byte, vaultName string, m vault.Member, secret []byte) error {
	if _, err := f.openSecret(dek); err != nil {
		return fmt.Errorf("data key does not open this keyguard file: %w", err)
	}
	rcpt, err := vault.RecipientOf(string(secret))
	if err != nil {
		return fmt.Errorf("%s identity: %w", vaultName, err)
	}
	if m.Recipient != "" && m.Recipient != rcpt {
		return fmt.Errorf("%s identity doesn't match its member record", vaultName)
	}
	id := &Identity{Member: m.ID, Name: m.Name, Recipient: rcpt, Salt: random(32), Nonce: random(12), Added: time.Now().UTC().Truncate(time.Second)}
	k, err := f.identityKey(dek, vaultName, id)
	if err != nil {
		return err
	}
	defer wipe(k)
	id.Sealed = gcm(k).Seal(nil, id.Nonce, secret, f.identityAAD(vaultName, id))
	if f.Identities == nil {
		f.Identities = map[string]*Identity{}
	}
	f.Identities[vaultName] = id
	return nil
}

// OpenIdentity returns the identity secret for vaultName; the caller wipes it.
func (f *File) OpenIdentity(dek []byte, vaultName string) ([]byte, error) {
	id := f.Identities[vaultName]
	if id == nil {
		return nil, fmt.Errorf("no %s identity in this keyguard file", vaultName)
	}
	k, err := f.identityKey(dek, vaultName, id)
	if err != nil {
		return nil, err
	}
	defer wipe(k)
	secret, err := gcm(k).Open(nil, id.Nonce, id.Sealed, f.identityAAD(vaultName, id))
	if err != nil {
		return nil, fmt.Errorf("%s identity is corrupt or was tampered with", vaultName)
	}
	if rcpt, err := vault.RecipientOf(string(secret)); err != nil || rcpt != id.Recipient {
		wipe(secret)
		return nil, fmt.Errorf("%s identity doesn't match its recipient", vaultName)
	}
	return secret, nil
}

// MemberOf is the public member record of the identity for vaultName.
func (id *Identity) MemberOf() vault.Member {
	return vault.Member{ID: id.Member, Name: id.Name, Kind: "desktop", Recipient: id.Recipient}
}

// Protection is what VaultIdentity.Protection reports.
const Protection = "YubiKey-protected identity (device.keyguard: FIDO2 hmac-secret, the same PIN + touch as the device key)"

// VaultIdentity is a desktop's identity for one vault kept in a keyguard
// file that this process has unlocked (DEK). It is the production
// vault.DesktopIdentity on woodear; vault.TestIdentityFile is the
// test-grade one for scratch homes and tests. Save persists File after
// Create adds an identity.
type VaultIdentity struct {
	Spec vault.Spec
	File *File
	DEK  []byte
	Save func() error
}

func (v VaultIdentity) Protection() string { return Protection }

// Member is this desktop's member record for the vault (public half).
func (v VaultIdentity) Member() (vault.Member, error) {
	id := v.File.Identities[v.Spec.Name]
	if id == nil {
		return vault.Member{}, fmt.Errorf("no %s identity on this desktop: run `layer %s request`", v.Spec.Name, v.Spec.Name)
	}
	return id.MemberOf(), nil
}

// Create makes the identity if there is none (named name), seals it into
// the keyguard file and saves it; it returns the member record to publish.
func (v VaultIdentity) Create(name string) (vault.Member, error) {
	if m, err := v.Member(); err == nil {
		return m, nil
	}
	secret, err := vault.NewIdentity()
	if err != nil {
		return vault.Member{}, err
	}
	b := []byte(secret)
	defer wipe(b)
	if err := v.File.SetIdentity(v.DEK, v.Spec.Name, vault.Member{ID: vault.NewID(), Name: name}, b); err != nil {
		return vault.Member{}, err
	}
	if err := v.Save(); err != nil {
		return vault.Member{}, err
	}
	return v.Member()
}

// Unlock opens the vault key from the wrap made for this identity.
func (v VaultIdentity) Unlock(wraps []vault.Wrap, vaultID string) ([]byte, error) {
	m, err := v.Member()
	if err != nil {
		return nil, err
	}
	secret, err := v.File.OpenIdentity(v.DEK, v.Spec.Name)
	if err != nil {
		return nil, err
	}
	defer wipe(secret)
	return vault.IdentityUnlocker{Spec: v.Spec, MemberID: m.ID, Identity: string(secret)}.Unlock(wraps, vaultID)
}
