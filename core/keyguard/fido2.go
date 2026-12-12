package keyguard

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// Cred is an enrolled credential as the authenticator needs it.
type Cred struct {
	ID   []byte
	Salt []byte // hmac-secret salt (32 bytes)
}

// Authenticator is a FIDO2 security key, as the keyguard uses it. The real one
// (Tool) shells out to libfido2's fido2-token / fido2-cred / fido2-assert;
// tests use a fake (keyguardtest.Fake).
type Authenticator interface {
	// Enroll makes a new non-resident credential with the hmac-secret
	// extension for rpID on an attached key that holds none of exclude
	// (PIN + touch). It returns the credential ID and its ES256 public key (PEM).
	Enroll(rpID, label string, exclude [][]byte) (credID []byte, publicKeyPEM string, err error)
	// Secret finds which of creds is on an attached key and returns its index
	// and hmac-secret(Salt), always with user verification (PIN) and touch:
	// the authenticator's hmac-secret differs with and without UV.
	Secret(rpID string, creds []Cred) (int, []byte, error)
	// Presence asks for a touch (no PIN) and returns an assertion by one of
	// creds over the client data hash cdh: authenticator data and signature.
	Presence(rpID string, creds []Cred, cdh []byte) (idx int, authData, sig []byte, err error)
}

func fido2Creds(f *File) ([]Slot, []Cred) {
	slots := f.SlotsOf(KindFIDO2)
	creds := make([]Cred, len(slots))
	for i, s := range slots {
		creds[i] = Cred{ID: s.CredID, Salt: s.Salt}
	}
	return slots, creds
}

// UnlockFIDO2 opens the keyguard file with whichever enrolled security key is attached.
func UnlockFIDO2(f *File, a Authenticator) (secret, dek []byte, slot string, err error) {
	slots, creds := fido2Creds(f)
	if len(slots) == 0 {
		return nil, nil, "", errors.New("no security key enrolled in this keyguard file")
	}
	i, out, err := a.Secret(f.RPID, creds)
	if err != nil {
		return nil, nil, "", err
	}
	defer wipe(out)
	secret, dek, err = f.Open(slots[i].ID, out)
	return secret, dek, slots[i].ID, err
}

// UnlockCode opens the keyguard file with the recovery code.
func UnlockCode(f *File, code string) (secret, dek []byte, err error) {
	in, err := CodeInput(code)
	if err != nil {
		return nil, nil, err
	}
	defer wipe(in)
	slots := f.SlotsOf(KindCode)
	if len(slots) == 0 {
		return nil, nil, errors.New("this keyguard file has no recovery code")
	}
	return f.Open(slots[0].ID, in)
}

// EnrollFIDO2 adds a slot for a new security key (dek from an unlock).
func EnrollFIDO2(f *File, dek []byte, a Authenticator, label string) (Slot, error) {
	var exclude [][]byte
	for _, s := range f.SlotsOf(KindFIDO2) {
		exclude = append(exclude, s.CredID)
	}
	id, pub, err := a.Enroll(f.RPID, label, exclude)
	if err != nil {
		return Slot{}, err
	}
	s := NewSlot(KindFIDO2, label)
	s.CredID, s.PublicKey = id, pub
	_, out, err := a.Secret(f.RPID, []Cred{{ID: id, Salt: s.Salt}})
	if err != nil {
		return Slot{}, err
	}
	defer wipe(out)
	return s, f.AddSlot(dek, s, out)
}

// SetRecoveryCode replaces any recovery slot with a new code, returned once.
func SetRecoveryCode(f *File, dek []byte) (string, error) {
	var keep []Slot
	for _, s := range f.Slots {
		if s.Kind != KindCode {
			keep = append(keep, s)
		}
	}
	f.Slots = keep
	code := NewRecoveryCode()
	in, _ := CodeInput(code)
	defer wipe(in)
	return code, f.AddSlot(dek, NewSlot(KindCode, "recovery code"), in)
}

// VerifyPresence checks a touch proof: an assertion over cdh by the slot's
// credential for rpID, with the user-present flag (and UV if required).
func VerifyPresence(s Slot, rpID string, cdh, authData, sig []byte, requireUV bool) error {
	blk, _ := pem.Decode([]byte(s.PublicKey))
	if blk == nil {
		return errors.New("slot has no public key")
	}
	k, err := x509.ParsePKIXPublicKey(blk.Bytes)
	if err != nil {
		return err
	}
	pub, ok := k.(*ecdsa.PublicKey)
	if !ok {
		return errors.New("slot key is not ES256")
	}
	ad := RawAuthData(authData)
	if len(ad) < 37 {
		return errors.New("short authenticator data")
	}
	rp := sha256.Sum256([]byte(rpID))
	if !bytes.Equal(ad[:32], rp[:]) {
		return errors.New("assertion is for another relying party")
	}
	if ad[32]&0x01 == 0 {
		return errors.New("assertion without a touch")
	}
	if requireUV && ad[32]&0x04 == 0 {
		return errors.New("assertion without PIN verification")
	}
	h := sha256.Sum256(append(append([]byte{}, ad...), cdh...))
	if !ecdsa.VerifyASN1(pub, h[:], sig) {
		return errors.New("assertion signature invalid")
	}
	return nil
}

// RawAuthData strips the CBOR byte-string header fido2-assert puts around
// authenticator data (which is at least 37 bytes, so a 1- or 2-byte length).
func RawAuthData(b []byte) []byte {
	switch {
	case len(b) > 2 && b[0] == 0x58 && int(b[1]) == len(b)-2:
		return b[2:]
	case len(b) > 3 && b[0] == 0x59 && int(b[1])<<8|int(b[2]) == len(b)-3:
		return b[3:]
	}
	return b
}

// Tool is the real Authenticator: libfido2's command-line tools. The owner
// types the PIN at their prompt (they read it from the terminal) and touches
// the key. Nothing here stores the PIN or the hmac-secret output.
type Tool struct {
	Dir    string        // directory of the fido2-* tools; "" = $PATH
	Prompt io.Writer     // where to tell the owner what to do (stderr)
	Wait   time.Duration // how long to wait for a key to be inserted (default 60 s)
}

func (t Tool) cmd(name string, args ...string) *exec.Cmd {
	if t.Dir != "" {
		name = filepath.Join(t.Dir, name)
	}
	return exec.Command(name, args...)
}

func (t Tool) say(format string, a ...any) {
	w := t.Prompt
	if w == nil {
		w = os.Stderr
	}
	fmt.Fprintf(w, format+"\n", a...)
}

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

// devices lists attached FIDO2 devices (`fido2-token -L`: "path: description").
func (t Tool) devices() ([]string, error) {
	out, err := t.cmd("fido2-token", "-L").Output()
	if err != nil {
		return nil, fmt.Errorf("fido2-token -L: %w", err)
	}
	var devs []string
	for _, line := range strings.Split(string(out), "\n") {
		if p, _, ok := strings.Cut(line, ": "); ok && p != "" {
			devs = append(devs, p)
		}
	}
	return devs, nil
}

// has asks a device silently (no touch, no PIN) whether it holds a credential.
// known is false when the device didn't give a clear answer (still starting
// up after being plugged in, being unplugged): only FIDO_ERR_NO_CREDENTIALS
// means "doesn't hold it". Callers skip such a device and ask again.
func (t Tool) has(dev, rpID string, cred []byte) (held, known bool) {
	c := t.cmd("fido2-assert", "-G", "-t", "up=false", dev)
	c.Stdin = strings.NewReader(b64(random(32)) + "\n" + rpID + "\n" + b64(cred) + "\n")
	var stderr strings.Builder
	c.Stderr = &stderr
	if err := c.Run(); err == nil {
		return true, true
	}
	if strings.Contains(stderr.String(), "FIDO_ERR_NO_CREDENTIALS") {
		return false, true
	}
	return false, false
}

// find waits until an attached device holds one of creds (or, with match
// false, holds none of them) and returns it with the matching index.
func (t Tool) find(rpID string, creds [][]byte, match bool, what string) (string, int, error) {
	wait := t.Wait
	if wait == 0 {
		wait = 60 * time.Second
	}
	deadline := time.Now().Add(wait)
	asked := false
	for {
		devs, err := t.devices()
		if err != nil {
			return "", 0, err
		}
		for _, d := range devs {
			hit, unsure := -1, false
			for i, c := range creds {
				held, known := t.has(d, rpID, c)
				if !known {
					unsure = true
					break
				}
				if held {
					hit = i
					break
				}
			}
			if unsure {
				continue // not ready (just plugged in) or going away: ask again
			}
			if match && hit >= 0 {
				return d, hit, nil
			}
			if !match && hit < 0 {
				time.Sleep(500 * time.Millisecond) // let a just-inserted key settle before using it
				return d, -1, nil
			}
		}
		if time.Now().After(deadline) {
			return "", 0, fmt.Errorf("no %s found (attached: %v)", what, devs)
		}
		if !asked {
			t.say("Insert %s…", what)
			asked = true
		}
		time.Sleep(700 * time.Millisecond)
	}
}

func ids(creds []Cred) [][]byte {
	out := make([][]byte, len(creds))
	for i, c := range creds {
		out[i] = c.ID
	}
	return out
}

// lines runs a fido2 tool with input on stdin (the PIN prompt goes to the
// terminal) and returns its output lines.
func (t Tool) lines(c *exec.Cmd, input string) ([]string, error) {
	c.Stdin = strings.NewReader(input)
	c.Stderr = os.Stderr
	if t.Prompt != nil {
		c.Stderr = t.Prompt
	}
	out, err := c.Output()
	if err != nil {
		return nil, fmt.Errorf("%s: %w", filepath.Base(c.Path), err)
	}
	return strings.Split(strings.TrimRight(string(out), "\n"), "\n"), nil
}

func (t Tool) Secret(rpID string, creds []Cred) (int, []byte, error) {
	dev, i, err := t.find(rpID, ids(creds), true, "a security key enrolled for this device key")
	if err != nil {
		return 0, nil, err
	}
	t.say("Unlocking with %s: enter its PIN, then touch it.", dev)
	ls, err := t.lines(t.cmd("fido2-assert", "-G", "-h", "-p", "-v", dev),
		b64(random(32))+"\n"+rpID+"\n"+b64(creds[i].ID)+"\n"+b64(creds[i].Salt)+"\n")
	if err != nil {
		return 0, nil, err
	}
	// cdh, rp id, authdata, signature, hmac secret (non-resident: no user id).
	if len(ls) < 5 {
		return 0, nil, fmt.Errorf("fido2-assert: unexpected output (%d lines)", len(ls))
	}
	out, err := base64.StdEncoding.DecodeString(ls[len(ls)-1])
	if err != nil || len(out) != 32 {
		return 0, nil, errors.New("fido2-assert: no hmac-secret in output")
	}
	return i, out, nil
}

func (t Tool) Presence(rpID string, creds []Cred, cdh []byte) (int, []byte, []byte, error) {
	dev, i, err := t.find(rpID, ids(creds), true, "an enrolled security key")
	if err != nil {
		return 0, nil, nil, err
	}
	t.say("Touch %s to allow this read.", dev)
	ls, err := t.lines(t.cmd("fido2-assert", "-G", "-p", dev), b64(cdh)+"\n"+rpID+"\n"+b64(creds[i].ID)+"\n")
	if err != nil {
		return 0, nil, nil, err
	}
	if len(ls) < 4 {
		return 0, nil, nil, fmt.Errorf("fido2-assert: unexpected output (%d lines)", len(ls))
	}
	ad, err1 := base64.StdEncoding.DecodeString(ls[2])
	sig, err2 := base64.StdEncoding.DecodeString(ls[3])
	if err1 != nil || err2 != nil {
		return 0, nil, nil, errors.New("fido2-assert: bad output")
	}
	return i, ad, sig, nil
}

func (t Tool) Enroll(rpID, label string, exclude [][]byte) ([]byte, string, error) {
	dev, _, err := t.find(rpID, exclude, false, "the new security key (one not yet enrolled)")
	if err != nil {
		return nil, "", err
	}
	t.say("Enrolling %s as %q: enter its PIN, then touch it.", dev, label)
	made, err := t.lines(t.cmd("fido2-cred", "-M", "-h", "-v", dev),
		b64(random(32))+"\n"+rpID+"\n"+"layer"+"\n"+b64(random(16))+"\n")
	if err != nil {
		return nil, "", err
	}
	ver, err := t.lines(t.cmd("fido2-cred", "-V", "-h", "-v"), strings.Join(made, "\n")+"\n")
	if err != nil {
		return nil, "", fmt.Errorf("verifying the new credential: %w", err)
	}
	if len(ver) < 2 {
		return nil, "", errors.New("fido2-cred -V: unexpected output")
	}
	id, err := base64.StdEncoding.DecodeString(ver[0])
	if err != nil || len(id) == 0 {
		return nil, "", errors.New("fido2-cred -V: bad credential id")
	}
	pub := strings.Join(ver[1:], "\n") + "\n"
	if blk, _ := pem.Decode([]byte(pub)); blk == nil {
		return nil, "", errors.New("fido2-cred -V: no public key")
	}
	return id, pub, nil
}
