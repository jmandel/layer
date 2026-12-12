// Package keyguardtest has a fake FIDO2 authenticator for tests: no hardware,
// no PIN, no touch.
package keyguardtest

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/pem"
	"errors"

	"personal-layer/core/keyguard"
)

// Fake models several security keys; Plugged names the attached ones (by
// enrollment label). Each credential has its own signing key and hmac-secret.
type Fake struct {
	Plugged map[string]bool
	creds   map[string]*cred
	Calls   int // Secret + Presence calls (each a "touch")
}

type cred struct {
	key    *ecdsa.PrivateKey
	random []byte
	rpID   string
	label  string
}

func New() *Fake { return &Fake{Plugged: map[string]bool{}, creds: map[string]*cred{}} }

// Plug makes only the named key attached.
func (f *Fake) Plug(label string) { f.Plugged = map[string]bool{label: true} }

func (f *Fake) Enroll(rpID, label string, exclude [][]byte) ([]byte, string, error) {
	for _, e := range exclude {
		if c := f.creds[hex.EncodeToString(e)]; c != nil && c.label == label {
			return nil, "", errors.New("key already enrolled")
		}
	}
	f.Plug(label)
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	id := make([]byte, 64)
	rand.Read(id)
	r := make([]byte, 32)
	rand.Read(r)
	f.creds[hex.EncodeToString(id)] = &cred{key: k, random: r, rpID: rpID, label: label}
	der, _ := x509.MarshalPKIXPublicKey(&k.PublicKey)
	return id, string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der})), nil
}

func (f *Fake) find(rpID string, creds []keyguard.Cred) (int, *cred, error) {
	for i, c := range creds {
		if k := f.creds[hex.EncodeToString(c.ID)]; k != nil && k.rpID == rpID && f.Plugged[k.label] {
			return i, k, nil
		}
	}
	return 0, nil, errors.New("no enrolled security key attached")
}

func (f *Fake) Secret(rpID string, creds []keyguard.Cred) (int, []byte, error) {
	f.Calls++
	i, k, err := f.find(rpID, creds)
	if err != nil {
		return 0, nil, err
	}
	m := hmac.New(sha256.New, k.random)
	m.Write(creds[i].Salt)
	return i, m.Sum(nil), nil
}

func (f *Fake) Presence(rpID string, creds []keyguard.Cred, cdh []byte) (int, []byte, []byte, error) {
	f.Calls++
	i, k, err := f.find(rpID, creds)
	if err != nil {
		return 0, nil, nil, err
	}
	rp := sha256.Sum256([]byte(rpID))
	ad := append(rp[:], 0x01, 0, 0, 0, 1) // user present, sign count 1
	h := sha256.Sum256(append(append([]byte{}, ad...), cdh...))
	sig, err := ecdsa.SignASN1(rand.Reader, k.key, h[:])
	if err != nil {
		return 0, nil, nil, err
	}
	return i, append([]byte{0x58, byte(len(ad))}, ad...), sig, nil // CBOR-wrapped, as fido2-assert prints it
}
