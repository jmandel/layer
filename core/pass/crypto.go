// Package pass is the password manager on the layer (docs/proposals/
// password-manager.md): entries whose bodies are sealed with a vault key,
// and wraps that let each member device or YubiKey recover that key.
//
// Prototype: test data only. Nothing here reads ~/.password-store or gpg.
//
// Crypto:
//
//	vault key   32 random bytes, never stored unwrapped
//	vault id    first 8 bytes of HMAC-SHA256(key, "layer pass vault id"), hex
//	body        "pass1.<vault id>.<base64url(nonce || AES-256-GCM(key, nonce, text, aad))>"
//	            aad = "layer pass body\x00<entry id>\x00<vault id>", so a body
//	            can't be moved to another entry or read as another vault's
//	phone/desktop wrap   age hybrid (ML-KEM-768 + X25519) to the member's pass identity
//	yubikey wrap         AES-256-GCM(HKDF-SHA256(hmac-secret, salt, info), key)
package pass

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"strings"

	"filippo.io/age"
)

const KeySize = 32

var ErrWrongVault = errors.New("sealed with another vault key")

// NewVaultKey returns a fresh random vault key.
func NewVaultKey() []byte {
	k := make([]byte, KeySize)
	if _, err := rand.Read(k); err != nil {
		panic(err)
	}
	return k
}

// VaultID names a vault key without revealing it.
func VaultID(key []byte) string {
	m := hmac.New(sha256.New, key)
	m.Write([]byte("layer pass vault id"))
	return hex.EncodeToString(m.Sum(nil)[:8])
}

func gcm(key []byte) (cipher.AEAD, error) {
	if len(key) != KeySize {
		return nil, fmt.Errorf("key must be %d bytes", KeySize)
	}
	b, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(b)
}

func bodyAAD(entryID, vault string) []byte {
	return []byte("layer pass body\x00" + entryID + "\x00" + vault)
}

// Seal encrypts an entry's pass-format text for the record entryID.
func Seal(key []byte, entryID string, text []byte) (string, error) {
	a, err := gcm(key)
	if err != nil {
		return "", err
	}
	vault := VaultID(key)
	nonce := make([]byte, a.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	ct := a.Seal(nonce, nonce, text, bodyAAD(entryID, vault))
	return "pass1." + vault + "." + base64.RawURLEncoding.EncodeToString(ct), nil
}

// SealedVault returns the vault id a sealed body was made with ("" if malformed).
func SealedVault(sealed string) string {
	parts := strings.SplitN(sealed, ".", 3)
	if len(parts) != 3 || parts[0] != "pass1" {
		return ""
	}
	return parts[1]
}

// Open decrypts a body sealed for entryID.
func Open(key []byte, entryID, sealed string) ([]byte, error) {
	parts := strings.SplitN(sealed, ".", 3)
	if len(parts) != 3 || parts[0] != "pass1" {
		return nil, errors.New("not a sealed body")
	}
	vault := VaultID(key)
	if parts[1] != vault {
		return nil, ErrWrongVault
	}
	ct, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return nil, err
	}
	a, err := gcm(key)
	if err != nil {
		return nil, err
	}
	if len(ct) < a.NonceSize() {
		return nil, errors.New("sealed body too short")
	}
	pt, err := a.Open(nil, ct[:a.NonceSize()], ct[a.NonceSize():], bodyAAD(entryID, vault))
	if err != nil {
		return nil, errors.New("body failed to decrypt (tampered or wrong entry)")
	}
	return pt, nil
}

// ---- member identities (phones, desktops) ----

// NewIdentity generates a pass identity: an age hybrid (ML-KEM-768 + X25519)
// keypair, returned as the secret string ("AGE-SECRET-KEY-PQ-1...").
func NewIdentity() (string, error) {
	id, err := age.GenerateHybridIdentity()
	if err != nil {
		return "", err
	}
	return id.String(), nil
}

// RecipientOf returns the public half of an identity ("age1pq1...").
func RecipientOf(identity string) (string, error) {
	id, err := age.ParseHybridIdentity(strings.TrimSpace(identity))
	if err != nil {
		return "", err
	}
	return id.Recipient().String(), nil
}

// Fingerprint is a short code for a member's public key, shown on both
// phones when one asks to open the vault, so the person can compare them.
func Fingerprint(recipient string) string {
	h := sha256.Sum256([]byte(recipient))
	s := strings.ToUpper(hex.EncodeToString(h[:6]))
	return s[0:4] + "-" + s[4:8] + "-" + s[8:12]
}

// WrapTo encrypts the vault key to a member's recipient (base64 age file).
func WrapTo(recipient string, key []byte) (string, error) {
	r, err := age.ParseHybridRecipient(recipient)
	if err != nil {
		return "", fmt.Errorf("member key: %w", err)
	}
	var buf bytes.Buffer
	w, err := age.Encrypt(&buf, r)
	if err != nil {
		return "", err
	}
	if _, err := w.Write(key); err != nil {
		return "", err
	}
	if err := w.Close(); err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(buf.Bytes()), nil
}

// UnwrapWith recovers the vault key from a wrap made for identity.
func UnwrapWith(identity, blob string) ([]byte, error) {
	id, err := age.ParseHybridIdentity(strings.TrimSpace(identity))
	if err != nil {
		return nil, err
	}
	raw, err := base64.StdEncoding.DecodeString(blob)
	if err != nil {
		return nil, err
	}
	rd, err := age.Decrypt(bytes.NewReader(raw), id)
	if err != nil {
		return nil, err
	}
	key, err := io.ReadAll(io.LimitReader(rd, KeySize+1))
	if err != nil {
		return nil, err
	}
	if len(key) != KeySize {
		return nil, errors.New("wrap holds no vault key")
	}
	return key, nil
}

// ---- YubiKey wraps (FIDO2 hmac-secret) ----

func secretKEK(hmacSecret, salt []byte) ([]byte, error) {
	return hkdf.Key(sha256.New, hmacSecret, salt, "layer pass vault wrap", KeySize)
}

// WrapWithSecret encrypts the vault key under a key derived from a FIDO2
// hmac-secret output (and the salt that produced it).
func WrapWithSecret(hmacSecret, salt, key []byte) (string, error) {
	kek, err := secretKEK(hmacSecret, salt)
	if err != nil {
		return "", err
	}
	a, err := gcm(kek)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, a.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(a.Seal(nonce, nonce, key, []byte(VaultID(key)))), nil
}

// UnwrapWithSecret reverses WrapWithSecret; vault is the wrap's vault id.
func UnwrapWithSecret(hmacSecret, salt []byte, vault, blob string) ([]byte, error) {
	kek, err := secretKEK(hmacSecret, salt)
	if err != nil {
		return nil, err
	}
	a, err := gcm(kek)
	if err != nil {
		return nil, err
	}
	raw, err := base64.StdEncoding.DecodeString(blob)
	if err != nil || len(raw) < a.NonceSize() {
		return nil, errors.New("bad yubikey wrap")
	}
	key, err := a.Open(nil, raw[:a.NonceSize()], raw[a.NonceSize():], []byte(vault))
	if err != nil {
		return nil, errors.New("yubikey wrap failed to decrypt (wrong key or salt)")
	}
	return key, nil
}
