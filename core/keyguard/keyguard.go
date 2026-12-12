// Package keyguard keeps a desktop device key wrapped at rest. The device secret
// is sealed (AES-256-GCM) under a random data key; the data key is wrapped once
// per slot under a key-encryption key derived (HKDF-SHA256) from either a
// FIDO2 hmac-secret output (one slot per enrolled security key) or a long
// random recovery code. All of it is symmetric, so a quantum computer gains
// nothing against the file; without an enrolled key (PIN + touch) or the
// recovery code it is useless.
package keyguard

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base32"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	version   = 1
	domain    = "personal-layer/keyguard/v1"
	KindFIDO2 = "fido2"
	KindCode  = "recovery"
)

// File is the on-disk wrapped key (JSON). Everything but Sealed and each
// slot's Wrapped is public: the device's card, credential IDs, salts.
type File struct {
	Version int             `json:"version"`
	RPID    string          `json:"rp_id"` // FIDO2 relying party the credentials belong to
	Device  string          `json:"device"`
	Card    json.RawMessage `json:"card"` // the device's public card, so `layer card` needs no unlock
	Nonce   []byte          `json:"nonce"`
	Sealed  []byte          `json:"sealed"` // device secret under the data key
	Slots   []Slot          `json:"slots"`
	// Identities are this desktop's member identities for the Pass and Codes
	// vaults (core/vault), sealed under the same data key as the device
	// secret, so the one unlock that opens the device key opens them too
	// (identity.go). Keyed by vault name.
	Identities map[string]*Identity `json:"identities,omitempty"`
}

// Slot wraps the data key for one way of unlocking.
type Slot struct {
	ID        string    `json:"id"`
	Kind      string    `json:"kind"`
	Label     string    `json:"label,omitempty"`
	CredID    []byte    `json:"cred_id,omitempty"`    // FIDO2 credential (non-resident)
	PublicKey string    `json:"public_key,omitempty"` // its ES256 key (PEM), to check touch proofs
	Salt      []byte    `json:"salt"`                 // hmac-secret salt (FIDO2) / HKDF salt (code)
	Nonce     []byte    `json:"nonce"`
	Wrapped   []byte    `json:"wrapped"`
	Added     time.Time `json:"added"`
}

// Seal creates a keyguard file for a device secret with no slots yet; it returns the
// data key, which the caller passes to AddSlot and then wipes.
func Seal(rpID, deviceID string, card json.RawMessage, secret []byte) (*File, []byte, error) {
	dek := random(32)
	f := &File{Version: version, RPID: rpID, Device: deviceID, Card: card, Nonce: random(12)}
	f.Sealed = gcm(dek).Seal(nil, f.Nonce, secret, f.secretAAD())
	return f, dek, nil
}

func (f *File) secretAAD() []byte { return []byte(domain + "\x00secret\x00" + f.Device) }

func (s *Slot) aad(device string) []byte {
	return []byte(domain + "\x00slot\x00" + device + "\x00" + s.ID + "\x00" + s.Kind + "\x00" + hex.EncodeToString(s.CredID))
}

// kek derives a slot's key-encryption key from its unlock input (a FIDO2
// hmac-secret output, or a normalized recovery code).
func (s *Slot) kek(input []byte) ([]byte, error) {
	if len(input) < 32 {
		return nil, errors.New("unlock input too short")
	}
	return hkdf.Key(sha256.New, input, s.Salt, domain+"\x00kek\x00"+s.Kind+"\x00"+s.ID, 32)
}

// NewSlot prepares an empty slot of a kind; for FIDO2, fill CredID/PublicKey,
// get hmac-secret(Salt) from the authenticator, then AddSlot.
func NewSlot(kind, label string) Slot {
	return Slot{ID: hex.EncodeToString(random(4)), Kind: kind, Label: label, Salt: random(32), Added: time.Now().UTC().Truncate(time.Second)}
}

// AddSlot wraps the data key under the slot's input and appends the slot.
func (f *File) AddSlot(dek []byte, s Slot, input []byte) error {
	if _, err := f.openSecret(dek); err != nil {
		return fmt.Errorf("data key does not open this keyguard file: %w", err)
	}
	for _, o := range f.Slots {
		if o.ID == s.ID {
			return fmt.Errorf("slot %s exists", s.ID)
		}
	}
	k, err := s.kek(input)
	if err != nil {
		return err
	}
	s.Nonce = random(12)
	s.Wrapped = gcm(k).Seal(nil, s.Nonce, dek, s.aad(f.Device))
	wipe(k)
	f.Slots = append(f.Slots, s)
	return nil
}

// Open unwraps the device secret with one slot's input. It returns the
// secret and the data key; the caller wipes both when done.
func (f *File) Open(slotID string, input []byte) (secret, dek []byte, err error) {
	s := f.Slot(slotID)
	if s == nil {
		return nil, nil, fmt.Errorf("no slot %s", slotID)
	}
	k, err := s.kek(input)
	if err != nil {
		return nil, nil, err
	}
	dek, err = gcm(k).Open(nil, s.Nonce, s.Wrapped, s.aad(f.Device))
	wipe(k)
	if err != nil {
		return nil, nil, errors.New("wrong security key or code for this slot")
	}
	secret, err = f.openSecret(dek)
	if err != nil {
		wipe(dek)
		return nil, nil, err
	}
	return secret, dek, nil
}

func (f *File) openSecret(dek []byte) ([]byte, error) {
	if len(dek) != 32 {
		return nil, errors.New("bad data key")
	}
	secret, err := gcm(dek).Open(nil, f.Nonce, f.Sealed, f.secretAAD())
	if err != nil {
		return nil, errors.New("keyguard file is corrupt or was tampered with")
	}
	return secret, nil
}

func (f *File) Slot(id string) *Slot {
	for i := range f.Slots {
		if f.Slots[i].ID == id {
			return &f.Slots[i]
		}
	}
	return nil
}

// Slots of one kind.
func (f *File) SlotsOf(kind string) []Slot {
	var out []Slot
	for _, s := range f.Slots {
		if s.Kind == kind {
			out = append(out, s)
		}
	}
	return out
}

// RemoveSlot drops a slot. The last FIDO2 slot can't be removed: the file
// would then open only with the recovery code (or not at all).
func (f *File) RemoveSlot(id string) error {
	s := f.Slot(id)
	if s == nil {
		return fmt.Errorf("no slot %s", id)
	}
	if s.Kind == KindFIDO2 && len(f.SlotsOf(KindFIDO2)) == 1 {
		return errors.New("refusing to remove the last security key; enroll another first")
	}
	var keep []Slot
	for _, o := range f.Slots {
		if o.ID != id {
			keep = append(keep, o)
		}
	}
	f.Slots = keep
	return nil
}

// NewRecoveryCode returns a 160-bit code, in groups of four for writing down.
func NewRecoveryCode() string {
	s := base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(random(20))
	var g []string
	for i := 0; i < len(s); i += 4 {
		g = append(g, s[i:i+4])
	}
	return strings.Join(g, "-")
}

// CodeInput normalizes a typed recovery code into a slot input.
func CodeInput(code string) ([]byte, error) {
	c := strings.ToUpper(strings.NewReplacer("-", "", " ", "", "\t", "").Replace(strings.TrimSpace(code)))
	b, err := base32.StdEncoding.WithPadding(base32.NoPadding).DecodeString(c)
	if err != nil || len(b) != 20 {
		return nil, errors.New("not a recovery code (32 letters and digits)")
	}
	// HKDF wants >= 32 bytes of input; stretch the 20 code bytes deterministically.
	h := sha256.Sum256(append([]byte(domain+"\x00code\x00"), b...))
	return h[:], nil
}

// Load reads a keyguard file.
func Load(path string) (*File, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f File
	if err := json.Unmarshal(b, &f); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if f.Version != version {
		return nil, fmt.Errorf("%s: keyguard version %d not supported", path, f.Version)
	}
	return &f, nil
}

// Save writes the file atomically (temp file, fsync, rename), mode 0600.
func (f *File) Save(path string) error {
	b, err := json.MarshalIndent(f, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(path), ".keyguard-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(append(b, '\n')); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

func gcm(key []byte) cipher.AEAD {
	b, err := aes.NewCipher(key)
	if err != nil {
		panic(err)
	}
	a, err := cipher.NewGCM(b)
	if err != nil {
		panic(err)
	}
	return a
}

func random(n int) []byte {
	b := make([]byte, n)
	rand.Read(b)
	return b
}
