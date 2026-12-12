// Package passmobile is the gomobile surface of core/pass for the Pass app
// (android/pass, built into android/pass/libs/passcore.aar by
// android/build-core.sh). It runs in the Pass app's own process, so the
// vault key and pass identity never pass through the layer app.
// Only crypto lives here; the app reads and writes records itself.
package passmobile

import (
	"personal-layer/core/pass"
)

// NewIdentity returns a fresh pass identity secret (age hybrid
// ML-KEM-768 + X25519); the app wraps it with a biometric-bound Keystore key.
func NewIdentity() ([]byte, error) {
	s, err := pass.NewIdentity()
	return []byte(s), err
}

// RecipientOf returns the identity's public half ("age1pq1...").
func RecipientOf(identity []byte) (string, error) { return pass.RecipientOf(string(identity)) }

// Fingerprint is the short code both phones show during approval.
func Fingerprint(recipient string) string { return pass.Fingerprint(recipient) }

func NewVaultKey() []byte              { return pass.NewVaultKey() }
func VaultID(key []byte) string        { return pass.VaultID(key) }
func SealedVault(sealed string) string { return pass.SealedVault(sealed) }

// Wrap encrypts the vault key to a member's recipient (base64).
func Wrap(recipient string, key []byte) (string, error) { return pass.WrapTo(recipient, key) }

// Unwrap recovers the vault key with this phone's identity.
func Unwrap(identity []byte, blob string) ([]byte, error) {
	return pass.UnwrapWith(string(identity), blob)
}

// Seal encrypts an entry body for record id.
func Seal(key []byte, id string, text []byte) (string, error) { return pass.Seal(key, id, text) }

// Open decrypts a body sealed for record id.
func Open(key []byte, id, sealed string) ([]byte, error) { return pass.Open(key, id, sealed) }
