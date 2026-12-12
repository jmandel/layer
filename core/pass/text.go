package pass

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"encoding/base32"
	"encoding/binary"
	"errors"
	"fmt"
	"hash"
	"math/big"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Body is a decrypted entry in pass format: the password on the first line,
// then free lines ("login: me", "otpauth://...").
type Body string

func (b Body) Password() string {
	first, _, _ := strings.Cut(string(b), "\n")
	return strings.TrimRight(first, "\r")
}

// Line returns line n (1 = password), "" if absent.
func (b Body) Line(n int) string {
	lines := strings.Split(string(b), "\n")
	if n < 1 || n > len(lines) {
		return ""
	}
	return strings.TrimRight(lines[n-1], "\r")
}

// Field returns the value of the first "key: value" line (case-insensitive).
func (b Body) Field(keys ...string) string {
	for _, l := range strings.Split(string(b), "\n")[1:] {
		k, v, ok := strings.Cut(l, ":")
		if !ok {
			continue
		}
		for _, want := range keys {
			if strings.EqualFold(strings.TrimSpace(k), want) {
				return strings.TrimSpace(v)
			}
		}
	}
	return ""
}

// Username as APS reads it.
func (b Body) Username() string { return b.Field("login", "username", "user", "email") }

// OTPURL returns the first otpauth:// line.
func (b Body) OTPURL() string {
	for _, l := range strings.Split(string(b), "\n") {
		if l = strings.TrimSpace(l); strings.HasPrefix(l, "otpauth://") {
			return l
		}
	}
	return ""
}

// TOTP computes the code for an otpauth://totp URL at t.
func TOTP(otpauth string, t time.Time) (code string, remaining int, err error) {
	u, err := url.Parse(otpauth)
	if err != nil || u.Scheme != "otpauth" {
		return "", 0, errors.New("not an otpauth URL")
	}
	if u.Host != "totp" {
		return "", 0, fmt.Errorf("unsupported otp type %q", u.Host)
	}
	q := u.Query()
	secret, err := base32.StdEncoding.WithPadding(base32.NoPadding).DecodeString(strings.ToUpper(strings.TrimRight(strings.ReplaceAll(q.Get("secret"), " ", ""), "=")))
	if err != nil || len(secret) == 0 {
		return "", 0, errors.New("bad otp secret")
	}
	digits, period := 6, 30
	if d, err := strconv.Atoi(q.Get("digits")); err == nil && d >= 6 && d <= 10 {
		digits = d
	}
	if p, err := strconv.Atoi(q.Get("period")); err == nil && p > 0 {
		period = p
	}
	var h func() hash.Hash
	switch strings.ToUpper(q.Get("algorithm")) {
	case "", "SHA1":
		h = sha1.New
	case "SHA256":
		h = sha256.New
	case "SHA512":
		h = sha512.New
	default:
		return "", 0, errors.New("unsupported otp algorithm")
	}
	sec := t.Unix()
	return HOTP(h, secret, uint64(sec/int64(period)), digits), period - int(sec%int64(period)), nil
}

// HOTP is RFC 4226 with a chosen hash.
func HOTP(h func() hash.Hash, secret []byte, counter uint64, digits int) string {
	m := hmac.New(h, secret)
	var c [8]byte
	binary.BigEndian.PutUint64(c[:], counter)
	m.Write(c[:])
	sum := m.Sum(nil)
	o := sum[len(sum)-1] & 0xf
	v := binary.BigEndian.Uint32(sum[o:o+4]) & 0x7fffffff
	mod := uint32(1)
	for range digits {
		mod *= 10
	}
	return fmt.Sprintf("%0*d", digits, v%mod)
}

// Character classes for Generate.
const (
	Lower   = "abcdefghijklmnopqrstuvwxyz"
	Upper   = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
	Digits  = "0123456789"
	Symbols = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
)

// Generate returns a random password of length n drawing from the given
// classes, with at least one character of each (like pass's pwgen use).
func Generate(n int, classes ...string) (string, error) {
	if len(classes) == 0 || n < len(classes) {
		return "", errors.New("length must cover every character class")
	}
	all := strings.Join(classes, "")
	pick := func(set string) byte {
		i, err := rand.Int(rand.Reader, big.NewInt(int64(len(set))))
		if err != nil {
			panic(err)
		}
		return set[i.Int64()]
	}
	for {
		out := make([]byte, n)
		for i := range out {
			out[i] = pick(all)
		}
		ok := true
		for _, c := range classes {
			if !strings.ContainsAny(string(out), c) {
				ok = false
			}
		}
		if ok {
			return string(out), nil
		}
	}
}

// Matches reports whether every word of query occurs in path or url
// (case-insensitive), the search used by `find`, the app and autofill.
func Matches(path, url, query string) bool {
	hay := strings.ToLower(path + " " + url)
	for _, w := range strings.Fields(strings.ToLower(query)) {
		if !strings.Contains(hay, w) {
			return false
		}
	}
	return true
}
