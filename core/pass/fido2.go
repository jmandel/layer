package pass

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"os/exec"
	"strings"
)

// RP is the FIDO2 relying party for vault wraps.
const RP = "layer-pass"

// HmacSecret is a FIDO2 authenticator with the hmac-secret extension.
// Fido2Tool talks to a real one through libfido2's command-line tools;
// tests use a fake.
type HmacSecret interface {
	// Enroll makes a (non-resident) credential and returns its id.
	Enroll(rp string) ([]byte, error)
	// Secret returns hmac-secret(credential, salt): needs PIN + touch.
	Secret(rp string, credential, salt []byte) ([]byte, error)
}

// FIDO2Unlocker opens a YubiKey wrap of the vault.
type FIDO2Unlocker struct{ Key HmacSecret }

func (u FIDO2Unlocker) Protection() string { return "YubiKey (FIDO2 hmac-secret: PIN + touch)" }

func (u FIDO2Unlocker) Unlock(wraps []Wrap, vault string) ([]byte, error) {
	var errs []error
	for _, w := range wraps {
		if w.Kind != "yubikey" || w.Vault != vault {
			continue
		}
		cred, err1 := base64.StdEncoding.DecodeString(w.Credential)
		salt, err2 := base64.StdEncoding.DecodeString(w.Salt)
		if err1 != nil || err2 != nil {
			continue
		}
		rp := w.RP
		if rp == "" {
			rp = RP
		}
		secret, err := u.Key.Secret(rp, cred, salt)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s: %w", w.Name, err))
			continue
		}
		key, err := UnwrapWithSecret(secret, salt, vault, w.Blob)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s: %w", w.Name, err))
			continue
		}
		return key, nil
	}
	if len(errs) == 0 {
		return nil, errors.New("no YubiKey wrap for this vault (enroll one with `layer pass yubikey add`)")
	}
	return nil, errors.Join(errs...)
}

// EnrollYubiKey makes a credential, derives a secret with a fresh salt and
// stores the wrap: the whole "add a YubiKey" flow.
func EnrollYubiKey(r Records, key []byte, hs HmacSecret, name string) error {
	cred, err := hs.Enroll(RP)
	if err != nil {
		return err
	}
	salt := make([]byte, 32)
	rand.Read(salt)
	secret, err := hs.Secret(RP, cred, salt)
	if err != nil {
		return err
	}
	enc := base64.StdEncoding.EncodeToString
	return AddYubiKey(r, key, "yk-"+NewID(), name, RP, enc(cred), enc(salt), secret, salt)
}

// Fido2Tool runs fido2-cred / fido2-assert (libfido2) against Device
// (e.g. /dev/hidraw3; `fido2-token -L` lists them). They prompt for the PIN
// on the terminal; the key blinks for a touch.
type Fido2Tool struct {
	Device string
	// Run executes a command with stdin and returns stdout; nil = os/exec.
	Run func(name string, args []string, stdin string) (string, error)
}

func (t Fido2Tool) run(name string, args []string, stdin string) (string, error) {
	if t.Run != nil {
		return t.Run(name, args, stdin)
	}
	cmd := exec.Command(name, args...)
	cmd.Stdin = strings.NewReader(stdin)
	var out bytes.Buffer
	cmd.Stdout = &out
	cmd.Stderr = nil // PIN prompt goes to the tty
	if err := cmd.Run(); err != nil {
		return "", fmt.Errorf("%s: %w", name, err)
	}
	return out.String(), nil
}

func challenge() string {
	c := make([]byte, 32)
	rand.Read(c)
	h := sha256.Sum256(c)
	return base64.StdEncoding.EncodeToString(h[:])
}

// Enroll: fido2-cred -M -h, input = client data hash, rp id, user name, user
// id; output line 5 is the credential id.
func (t Fido2Tool) Enroll(rp string) ([]byte, error) {
	uid := make([]byte, 16)
	rand.Read(uid)
	in := strings.Join([]string{challenge(), rp, "layer-pass", base64.StdEncoding.EncodeToString(uid)}, "\n") + "\n"
	out, err := t.run("fido2-cred", []string{"-M", "-h", "-t", "pin=true", t.Device}, in)
	if err != nil {
		return nil, err
	}
	lines := strings.Split(strings.TrimSpace(out), "\n")
	if len(lines) < 5 {
		return nil, errors.New("fido2-cred: unexpected output")
	}
	return base64.StdEncoding.DecodeString(strings.TrimSpace(lines[4]))
}

// Secret: fido2-assert -G -h, input = client data hash, rp id, credential
// id, salt; with a non-resident credential the hmac-secret is the last line.
func (t Fido2Tool) Secret(rp string, credential, salt []byte) ([]byte, error) {
	enc := base64.StdEncoding.EncodeToString
	in := strings.Join([]string{challenge(), rp, enc(credential), enc(salt)}, "\n") + "\n"
	out, err := t.run("fido2-assert", []string{"-G", "-h", "-t", "pin=true", t.Device}, in)
	if err != nil {
		return nil, err
	}
	lines := strings.Split(strings.TrimSpace(out), "\n")
	if len(lines) < 5 {
		return nil, errors.New("fido2-assert: no hmac-secret in output")
	}
	s, err := base64.StdEncoding.DecodeString(strings.TrimSpace(lines[len(lines)-1]))
	if err != nil || len(s) != 32 {
		return nil, errors.New("fido2-assert: bad hmac-secret")
	}
	return s, nil
}
