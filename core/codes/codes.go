// Package codes is the desktop side of Codes (android/totp), the TOTP app:
// its records and its own vault (core/vault, Spec below), separate from
// Pass's. An account's issuer, label and logo stay readable without the
// vault key (logo helper, Trash, `layer codes ls`, the phone's "waiting for
// access" screen); its secret is sealed with the Codes vault key:
//
//	totp.account/<id>  {issuer, label, sealed, algo, digits, period, added, icon}
//	                   sealed = "codes1.<vault id>.<AES-256-GCM(secret)>", bound to <id>
//	                   secret = "" once sealed (accounts from before the vault
//	                   kept the base32 secret here; the phones seal and clear it)
//	totp.wrap/<member>, totp.member/<member>   the vault's members (core/vault)
package codes

import (
	"crypto/hmac"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"encoding/base32"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"sort"
	"strings"
	"time"

	"personal-layer/core/vault"
)

// Spec is Codes' vault: records under "totp.", real data (not test-marked).
var Spec = vault.Spec{Name: "codes", Prefix: "totp."}

const Accounts = "totp.account"

type Account struct {
	ID     string `json:"-"`
	Issuer string `json:"issuer"`
	Label  string `json:"label"`
	Secret string `json:"secret,omitempty"` // plaintext base32: accounts not sealed yet
	Sealed string `json:"sealed,omitempty"`
	Algo   string `json:"algo,omitempty"`
	Digits int    `json:"digits,omitempty"`
	Period int    `json:"period,omitempty"`
	Added  int64  `json:"added,omitempty"`
}

// Name is "issuer/label" (or just one of them), as `layer codes` shows it.
func (a Account) Name() string {
	switch {
	case a.Issuer == "":
		return a.Label
	case a.Label == "":
		return a.Issuer
	}
	return a.Issuer + "/" + a.Label
}

// State says how the secret is kept: "sealed", "plaintext" or "missing".
func (a Account) State() string {
	switch {
	case a.Secret != "":
		return "plaintext"
	case a.Sealed != "":
		return "sealed"
	}
	return "missing"
}

func decode(id string, rec map[string]json.RawMessage) (Account, bool) {
	var a Account
	if vault.Decode(rec, &a) != nil || (a.Issuer == "" && a.Label == "") {
		return a, false
	}
	a.ID = id
	return a, true
}

// LoadAccounts lists live accounts by name.
func LoadAccounts(r vault.Records) []Account {
	var out []Account
	for _, id := range r.IDs(Accounts) {
		if a, ok := decode(id, r.Get(Accounts, id)); ok {
			out = append(out, a)
		}
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i].Name()) < strings.ToLower(out[j].Name()) })
	return out
}

// Find picks one account by "issuer/label", issuer or label (case-insensitive),
// else by a unique substring of its name.
func Find(accts []Account, q string) (Account, error) {
	q = strings.ToLower(strings.TrimSpace(q))
	var exact, part []Account
	for _, a := range accts {
		n := strings.ToLower(a.Name())
		switch {
		case n == q || strings.ToLower(a.Issuer) == q || strings.ToLower(a.Label) == q:
			exact = append(exact, a)
		case strings.Contains(n, q):
			part = append(part, a)
		}
	}
	for _, hits := range [][]Account{exact, part} {
		switch len(hits) {
		case 0:
			continue
		case 1:
			return hits[0], nil
		}
		var names []string
		for _, h := range hits {
			names = append(names, h.Name())
		}
		return Account{}, fmt.Errorf("%q matches %d accounts: %s", q, len(hits), strings.Join(names, ", "))
	}
	return Account{}, fmt.Errorf("no account %q", q)
}

// Secret returns the account's base32 secret: opened with key when sealed,
// the plaintext for an account not sealed yet.
func Secret(key []byte, a Account) (string, error) {
	if a.Secret != "" {
		return a.Secret, nil
	}
	if a.Sealed == "" {
		return "", errors.New(a.Name() + " has no secret")
	}
	b, err := Spec.Open(key, a.ID, a.Sealed)
	return string(b), err
}

// Code is the TOTP code for secret with a's parameters at t, and the
// seconds left in its period.
func Code(a Account, secret string, t time.Time) (string, int, error) {
	key, err := base32.StdEncoding.WithPadding(base32.NoPadding).DecodeString(strings.ToUpper(strings.TrimRight(strings.ReplaceAll(secret, " ", ""), "=")))
	if err != nil || len(key) == 0 {
		return "", 0, errors.New("bad secret")
	}
	digits, period := a.Digits, a.Period
	if digits < 6 || digits > 10 {
		digits = 6
	}
	if period <= 0 {
		period = 30
	}
	var h func() hash.Hash
	switch strings.ToUpper(strings.ReplaceAll(a.Algo, "-", "")) {
	case "", "SHA1":
		h = sha1.New
	case "SHA256":
		h = sha256.New
	case "SHA512":
		h = sha512.New
	default:
		return "", 0, fmt.Errorf("unsupported algorithm %q", a.Algo)
	}
	sec := t.Unix()
	m := hmac.New(h, key)
	var c [8]byte
	binary.BigEndian.PutUint64(c[:], uint64(sec/int64(period)))
	m.Write(c[:])
	sum := m.Sum(nil)
	o := sum[len(sum)-1] & 0xf
	v := binary.BigEndian.Uint32(sum[o:o+4]) & 0x7fffffff
	mod := uint32(1)
	for range digits {
		mod *= 10
	}
	return fmt.Sprintf("%0*d", digits, v%mod), period - int(sec%int64(period)), nil
}

// Trash is implemented by records that can list deleted ones (the layer's
// State.Deleted): rotation re-seals accounts in Trash too, so they stay
// restorable.
type Trash interface {
	Deleted(coll string) map[string]map[string]json.RawMessage
}

// Rotate replaces the Codes vault key (after a revoke): every sealed secret,
// live or in Trash, is re-sealed and the new key wrapped for the remaining
// members. It refuses while any secret is sealed under another vault key
// (two phones each made a vault while apart), since rotation drops that
// vault's wraps; the phone that can open both re-seals them on unlock.
func Rotate(r vault.Records, oldKey []byte, by string) ([]byte, []string, error) {
	return Spec.Rotate(r, oldKey, by, vault.Rotation{Reseal: func(oldKey, newKey []byte) error {
		old := Spec.VaultID(oldKey)
		type rec struct {
			a       Account
			trashed bool
		}
		var all []rec
		for _, a := range LoadAccounts(r) {
			all = append(all, rec{a, false})
		}
		if t, ok := r.(Trash); ok {
			for id, f := range t.Deleted(Accounts) {
				if a, ok := decode(id, f); ok {
					all = append(all, rec{a, true})
				}
			}
		}
		type write struct {
			id      string
			sealed  string
			trashed bool
		}
		var writes []write
		for _, x := range all {
			if x.a.Sealed == "" {
				continue
			}
			if v := Spec.SealedVault(x.a.Sealed); v != old {
				return fmt.Errorf("%s is sealed with another vault key (%s); open Codes on the phone that made it, then try again", x.a.Name(), v)
			}
			pt, err := Spec.Open(oldKey, x.a.ID, x.a.Sealed)
			if err != nil {
				return fmt.Errorf("%s: %w", x.a.Name(), err)
			}
			s, err := Spec.Seal(newKey, x.a.ID, pt)
			clear(pt)
			if err != nil {
				return err
			}
			writes = append(writes, write{x.a.ID, s, x.trashed})
		}
		for _, w := range writes {
			b, _ := json.Marshal(w.sealed)
			r.Set(Accounts, w.id, map[string]json.RawMessage{"sealed": b})
			if w.trashed {
				r.Delete(Accounts, w.id) // stays in Trash, now under the new key
			}
		}
		return nil
	}})
}
