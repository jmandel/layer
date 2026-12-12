package core

import (
	"crypto/ed25519"
	"crypto/mldsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"

	"filippo.io/age"
)

// Device is one member's secret key material: an age post-quantum identity
// for decryption and two signing keys (Ed25519 + ML-DSA-65) for authorship.
// It never leaves the device in the clear; callers wrap Secret() at rest.
type Device struct {
	Name   string
	age    *age.HybridIdentity
	ed     ed25519.PrivateKey
	mldsa  *mldsa.PrivateKey
	public Card
}

// Card is a device's public half, as listed in the roster.
type Card struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Recipient string `json:"age"`
	Ed25519   []byte `json:"ed25519"`
	MLDSA65   []byte `json:"mldsa65"`
}

type deviceSecret struct {
	Name  string `json:"name"`
	Age   string `json:"age"`
	Ed    []byte `json:"ed25519_seed"`
	MLDSA []byte `json:"mldsa65_seed"`
}

// NewDevice generates fresh keys for a device.
func NewDevice(name string) (*Device, error) {
	id, err := age.GenerateHybridIdentity()
	if err != nil {
		return nil, err
	}
	edSeed := make([]byte, ed25519.SeedSize)
	mlSeed := make([]byte, 32)
	if _, err := rand.Read(edSeed); err != nil {
		return nil, err
	}
	if _, err := rand.Read(mlSeed); err != nil {
		return nil, err
	}
	return buildDevice(deviceSecret{Name: name, Age: id.String(), Ed: edSeed, MLDSA: mlSeed})
}

// LoadDevice restores a device from Secret() bytes.
func LoadDevice(secret []byte) (*Device, error) {
	var s deviceSecret
	if err := json.Unmarshal(secret, &s); err != nil {
		return nil, fmt.Errorf("device secret: %w", err)
	}
	return buildDevice(s)
}

func buildDevice(s deviceSecret) (*Device, error) {
	id, err := age.ParseHybridIdentity(s.Age)
	if err != nil {
		return nil, err
	}
	if len(s.Ed) != ed25519.SeedSize {
		return nil, errors.New("device secret: bad ed25519 seed")
	}
	ml, err := mldsa.NewPrivateKey(mldsa.MLDSA65(), s.MLDSA)
	if err != nil {
		return nil, err
	}
	d := &Device{Name: s.Name, age: id, ed: ed25519.NewKeyFromSeed(s.Ed), mldsa: ml}
	d.public = Card{
		Name:      s.Name,
		Recipient: id.Recipient().String(),
		Ed25519:   d.ed.Public().(ed25519.PublicKey),
		MLDSA65:   ml.PublicKey().Bytes(),
	}
	d.public.ID = cardID(d.public)
	return d, nil
}

// cardID is an opaque, stable device ID derived from its public keys, so a
// roster entry can't be swapped for different keys under the same ID.
func cardID(c Card) string {
	h := sha256.New()
	h.Write([]byte(c.Recipient))
	h.Write(c.Ed25519)
	h.Write(c.MLDSA65)
	return hex.EncodeToString(h.Sum(nil)[:8])
}

// Secret serializes the device's private keys. Wrap it before storing.
func (d *Device) Secret() []byte {
	b, _ := json.Marshal(deviceSecret{
		Name:  d.Name,
		Age:   d.age.String(),
		Ed:    d.ed.Seed(),
		MLDSA: d.mldsa.Bytes(),
	})
	return b
}

// Wipe zeroes the Ed25519 key bytes this Device holds, when a short-lived
// process is done with it. The age and ML-DSA keys live in library structs it
// can't reach; they go with the process. The Device is unusable afterwards.
func (d *Device) Wipe() {
	for i := range d.ed {
		d.ed[i] = 0
	}
	d.age, d.mldsa = nil, nil
}

func (d *Device) Card() Card { return d.public }
func (d *Device) ID() string { return d.public.ID }

// sign returns Ed25519 || ML-DSA-65 signatures over msg.
func (d *Device) sign(msg []byte) (sig []byte, err error) {
	ml, err := d.mldsa.Sign(rand.Reader, msg, sigOpts)
	if err != nil {
		return nil, err
	}
	return append(ed25519.Sign(d.ed, msg), ml...), nil
}

// verify checks both signatures; both must pass.
func (c Card) verify(msg, sig []byte) error {
	if cardID(c) != c.ID {
		return errors.New("card ID does not match its keys")
	}
	if len(sig) != ed25519.SignatureSize+mldsa.MLDSA65SignatureSize {
		return errors.New("bad signature length")
	}
	if !ed25519.Verify(c.Ed25519, msg, sig[:ed25519.SignatureSize]) {
		return errors.New("ed25519 signature invalid")
	}
	pk, err := mldsa.NewPublicKey(mldsa.MLDSA65(), c.MLDSA65)
	if err != nil {
		return err
	}
	if err := mldsa.Verify(pk, msg, sig[ed25519.SignatureSize:], sigOpts); err != nil {
		return fmt.Errorf("ml-dsa signature invalid: %w", err)
	}
	return nil
}

// sigOpts domain-separates layer signatures from any other ML-DSA use.
var sigOpts = &mldsa.Options{Context: "personal-layer/v1"}
