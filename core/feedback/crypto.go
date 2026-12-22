// Package feedback implements the end-to-end encrypted feedback mailbox store
// and cryptographic helpers for Layer's phone-to-woodear feedback pipeline.
package feedback

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"filippo.io/age"
)

const (
	keyVersion        = 1
	replySignDomain   = "layer-feedback-reply-v1"
	DefaultKeyEnvVar  = "LAYER_FEEDBACK_KEY"
)

// MailboxKey holds woodear's private feedback mailbox keys (stored at mode 0600,
// outside YubiKey keyguard so local triage tools can decrypt reports and sign replies).
type MailboxKey struct {
	Version          int    `json:"version"`
	AgeIdentity      string `json:"age_identity"`
	ReplyEd25519Seed string `json:"reply_ed25519_seed"` // base64 std 32-byte seed
}

// PublicKeyDescriptor is published once in Layer KV under collection "layer.feedback.key",
// record ID "mailbox", for authenticated distribution of the mailbox public keys to phones.
type PublicKeyDescriptor struct {
	Version      int    `json:"version"`
	AgeRecipient string `json:"ageRecipient"`
	ReplyPub     string `json:"replyPub"` // base64 std 32-byte Ed25519 public key
}

// ReplyPayload is the signed inner JSON sealed to a report's replyRecipient.
type ReplyPayload struct {
	ID        string `json:"id"`
	Status    string `json:"status"`
	Message   string `json:"message"`
	RepliedAt int64  `json:"repliedAt"`
	Sig       string `json:"sig"`
}

// DefaultKeyPath returns the default path for woodear's mailbox private key
// ($LAYER_FEEDBACK_KEY if set, otherwise ~/.config/layer/feedback.key).
func DefaultKeyPath() (string, error) {
	if p := os.Getenv(DefaultKeyEnvVar); p != "" {
		return p, nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(home, ".config", "layer", "feedback.key"), nil
}

// GenerateMailboxKey creates a fresh X25519 age identity and Ed25519 reply signing seed.
func GenerateMailboxKey() (*MailboxKey, error) {
	id, err := age.GenerateX25519Identity()
	if err != nil {
		return nil, fmt.Errorf("generate age identity: %w", err)
	}
	seed := make([]byte, ed25519.SeedSize)
	if _, err := rand.Read(seed); err != nil {
		return nil, fmt.Errorf("generate reply seed: %w", err)
	}
	return &MailboxKey{
		Version:          keyVersion,
		AgeIdentity:      id.String(),
		ReplyEd25519Seed: base64.StdEncoding.EncodeToString(seed),
	}, nil
}

// Validate checks that k contains a valid age identity and Ed25519 seed.
func (k *MailboxKey) Validate() error {
	if k == nil {
		return errors.New("nil mailbox key")
	}
	if _, err := age.ParseX25519Identity(strings.TrimSpace(k.AgeIdentity)); err != nil {
		return fmt.Errorf("invalid age_identity: %w", err)
	}
	if _, err := k.ReplySeed(); err != nil {
		return err
	}
	return nil
}

// ReplySeed decodes and validates the 32-byte Ed25519 private key seed.
func (k *MailboxKey) ReplySeed() ([]byte, error) {
	seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(k.ReplyEd25519Seed))
	if err != nil {
		return nil, fmt.Errorf("invalid reply_ed25519_seed base64: %w", err)
	}
	if len(seed) != ed25519.SeedSize {
		return nil, fmt.Errorf("invalid reply_ed25519_seed length %d (want %d)", len(seed), ed25519.SeedSize)
	}
	return seed, nil
}

// Public derives the public key descriptor safe to publish in Layer KV.
func (k *MailboxKey) Public() (*PublicKeyDescriptor, error) {
	id, err := age.ParseX25519Identity(strings.TrimSpace(k.AgeIdentity))
	if err != nil {
		return nil, fmt.Errorf("invalid age_identity: %w", err)
	}
	seed, err := k.ReplySeed()
	if err != nil {
		return nil, err
	}
	priv := ed25519.NewKeyFromSeed(seed)
	pub := priv.Public().(ed25519.PublicKey)
	return &PublicKeyDescriptor{
		Version:      keyVersion,
		AgeRecipient: id.Recipient().String(),
		ReplyPub:     base64.StdEncoding.EncodeToString(pub),
	}, nil
}

// LoadMailboxKey reads and validates a MailboxKey JSON file from path.
func LoadMailboxKey(path string) (*MailboxKey, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var k MailboxKey
	if err := json.Unmarshal(data, &k); err != nil {
		return nil, fmt.Errorf("parse mailbox key %s: %w", path, err)
	}
	if err := k.Validate(); err != nil {
		return nil, fmt.Errorf("mailbox key %s: %w", path, err)
	}
	return &k, nil
}

// SaveMailboxKey writes k atomically to path with mode 0600 (parent dir 0700).
func SaveMailboxKey(path string, key *MailboxKey) error {
	if err := key.Validate(); err != nil {
		return err
	}
	if key.Version == 0 {
		key.Version = keyVersion
	}
	b, err := json.MarshalIndent(key, "", "  ")
	if err != nil {
		return err
	}
	return writeFileAtomic(path, append(b, '\n'), 0o600)
}

// GenerateReplyKey creates a fresh X25519 age keypair for a phone to receive
// sealed replies from woodear. Returns (secretIdentity, publicRecipient).
func GenerateReplyKey() (identity string, recipient string, err error) {
	id, err := age.GenerateX25519Identity()
	if err != nil {
		return "", "", err
	}
	return id.String(), id.Recipient().String(), nil
}

// SealToRecipient encrypts plaintext to a single age recipient (e.g. "age1...").
func SealToRecipient(recipient string, plaintext []byte) ([]byte, error) {
	r, err := age.ParseX25519Recipient(strings.TrimSpace(recipient))
	if err != nil {
		return nil, fmt.Errorf("invalid age recipient: %w", err)
	}
	var out bytes.Buffer
	w, err := age.Encrypt(&out, r)
	if err != nil {
		return nil, fmt.Errorf("age encrypt: %w", err)
	}
	if _, err := w.Write(plaintext); err != nil {
		return nil, fmt.Errorf("age write: %w", err)
	}
	if err := w.Close(); err != nil {
		return nil, fmt.Errorf("age close: %w", err)
	}
	return out.Bytes(), nil
}

// UnsealWithIdentity decrypts age ciphertext using an age identity ("AGE-SECRET-KEY-1...").
func UnsealWithIdentity(identity string, ciphertext []byte) ([]byte, error) {
	id, err := age.ParseX25519Identity(strings.TrimSpace(identity))
	if err != nil {
		return nil, fmt.Errorf("invalid age identity: %w", err)
	}
	r, err := age.Decrypt(bytes.NewReader(ciphertext), id)
	if err != nil {
		return nil, fmt.Errorf("age decrypt: %w", err)
	}
	plain, err := io.ReadAll(r)
	if err != nil {
		return nil, fmt.Errorf("age read: %w", err)
	}
	return plain, nil
}

func replySigningMessage(id, status string, repliedAt int64, message string) []byte {
	return []byte(replySignDomain + "\n" + id + "\n" + status + "\n" + strconv.FormatInt(repliedAt, 10) + "\n" + message)
}

// SignReply produces a base64-encoded Ed25519 signature over the canonical reply payload.
func SignReply(seed []byte, id, status string, repliedAt int64, message string) (string, error) {
	if len(seed) != ed25519.SeedSize {
		return "", fmt.Errorf("invalid ed25519 seed length %d", len(seed))
	}
	priv := ed25519.NewKeyFromSeed(seed)
	sig := ed25519.Sign(priv, replySigningMessage(id, status, repliedAt, message))
	return base64.StdEncoding.EncodeToString(sig), nil
}

// VerifyReply verifies a base64-encoded Ed25519 signature against pubB64 and the canonical reply payload.
func VerifyReply(pubB64 string, id, status string, repliedAt int64, message, sigB64 string) error {
	pub, err := base64.StdEncoding.DecodeString(strings.TrimSpace(pubB64))
	if err != nil || len(pub) != ed25519.PublicKeySize {
		return errors.New("invalid reply public key")
	}
	sig, err := base64.StdEncoding.DecodeString(strings.TrimSpace(sigB64))
	if err != nil || len(sig) != ed25519.SignatureSize {
		return errors.New("invalid reply signature encoding")
	}
	if !ed25519.Verify(ed25519.PublicKey(pub), replySigningMessage(id, status, repliedAt, message), sig) {
		return errors.New("reply signature verification failed")
	}
	return nil
}

// SealReply signs a reply with key and age-seals it to replyRecipient, returning base64 ciphertext.
func SealReply(key *MailboxKey, replyRecipient, id, status string, repliedAt int64, message string) (string, error) {
	seed, err := key.ReplySeed()
	if err != nil {
		return "", err
	}
	sig, err := SignReply(seed, id, status, repliedAt, message)
	if err != nil {
		return "", err
	}
	payload := ReplyPayload{
		ID:        id,
		Status:    status,
		Message:   message,
		RepliedAt: repliedAt,
		Sig:       sig,
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	sealed, err := SealToRecipient(replyRecipient, raw)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(sealed), nil
}

// UnsealAndVerifyReply decrypts sealedReplyB64 using identity, verifies the Ed25519 signature
// against pubB64, and checks expectedID if non-empty.
func UnsealAndVerifyReply(identity, pubB64, sealedReplyB64, expectedID string) (*ReplyPayload, error) {
	ct, err := base64.StdEncoding.DecodeString(strings.TrimSpace(sealedReplyB64))
	if err != nil {
		return nil, fmt.Errorf("decode sealed reply: %w", err)
	}
	plain, err := UnsealWithIdentity(identity, ct)
	if err != nil {
		return nil, err
	}
	var p ReplyPayload
	if err := json.Unmarshal(plain, &p); err != nil {
		return nil, fmt.Errorf("parse reply payload: %w", err)
	}
	if expectedID != "" && p.ID != expectedID {
		return nil, fmt.Errorf("reply id mismatch: got %q want %q", p.ID, expectedID)
	}
	if err := VerifyReply(pubB64, p.ID, p.Status, p.RepliedAt, p.Message, p.Sig); err != nil {
		return nil, err
	}
	return &p, nil
}
