//go:build !linux

package keyguard

import "errors"

func Harden() error { return errors.New("key hardening is only implemented on Linux") }

func Lock(b []byte) {}
