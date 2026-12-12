// Package vaultmobile is the gomobile surface of core/vault for the apps
// with a vault, Pass (android/pass) and Codes (android/totp). Both link
// android/vault/libs/vaultcore.aar (built by android/build-core.sh) and run
// it in their own process, so a vault key and member identity never pass
// through the layer app. Only crypto lives here; the apps read and write
// records themselves. name is the vault ("pass", "codes"): it goes into
// every label, so one vault's sealed values and keys never open as another's.
package vaultmobile

import "personal-layer/core/vault"

func spec(name string) vault.Spec { return vault.Spec{Name: name} }

// NewIdentity returns a fresh member identity secret (age hybrid
// ML-KEM-768 + X25519); the app wraps it with a biometric-bound Keystore key.
func NewIdentity() ([]byte, error) {
	s, err := vault.NewIdentity()
	return []byte(s), err
}

// RecipientOf returns the identity's public half ("age1pq1...").
func RecipientOf(identity []byte) (string, error) { return vault.RecipientOf(string(identity)) }

// Fingerprint is the short code both devices show during approval.
func Fingerprint(recipient string) string { return vault.Fingerprint(recipient) }

func NewVaultKey() []byte                           { return vault.NewVaultKey() }
func VaultID(name string, key []byte) string        { return spec(name).VaultID(key) }
func SealedVault(name string, sealed string) string { return spec(name).SealedVault(sealed) }

// Wrap encrypts the vault key to a member's recipient (base64).
func Wrap(recipient string, key []byte) (string, error) { return vault.WrapTo(recipient, key) }

// Unwrap recovers the vault key with this device's identity.
func Unwrap(identity []byte, blob string) ([]byte, error) {
	return vault.UnwrapWith(string(identity), blob)
}

// Seal encrypts a secret value for record id.
func Seal(name string, key []byte, id string, text []byte) (string, error) {
	return spec(name).Seal(key, id, text)
}

// Open decrypts a value sealed for record id.
func Open(name string, key []byte, id, sealed string) ([]byte, error) {
	return spec(name).Open(key, id, sealed)
}
