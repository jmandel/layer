package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"path/filepath"

	"personal-layer/core"
	"personal-layer/core/codes"
	"personal-layer/core/vault"
)

// `layer codes`: Codes' vault (core/codes) from the desktop. The device
// commands are the same code as `layer pass` (vaultcmd.go) on a separate
// vault: being allowed into Pass's vault grants nothing here. The desktop's
// Codes identity is sealed in device.keyguard (the same PIN + touch as the
// device key) once the key is migrated; with a plaintext device.key it is a
// test-grade 0600 file in $LAYER_HOME/codes/. Every command that opens the
// vault says which.

const codesUsage = `usage: layer codes <command>

Devices (phones and desktops ask and approve the same way; separate from layer pass):
  request [--name NAME]       publish this desktop's Codes identity and print its key code
                              (in device.keyguard; with a plaintext device.key,
                              a test-grade 0600 file)
  pending                     devices waiting for access, with their key codes
  approve [-y] DEVICE|CODE    show the device's code, ask y/N, then wrap the vault key for it
  members                     devices with access, and those waiting
  revoke [-y] DEVICE|CODE     ask y/N, then remove a device and rotate the vault key

Accounts:
  ls                          accounts and how each secret is kept (no unlock)
  otp ISSUER[/LABEL]          current code (opens the vault)

The Codes vault is created on a phone (Codes → Set up), which seals the
existing accounts; there is no init here.
`

var codesVault = vaultCmd{
	spec: codes.Spec, cmd: "codes", app: "Codes", what: "Codes vault", word: "Codes vault", items: "every account",
	noVault: "there's no Codes vault yet: set up Codes on a phone first (it creates the vault and seals the accounts)",
	rotate:  codes.Rotate,
}

func defaultCodesEnv() *passEnv {
	e := defaultPassEnv()
	e.ident = vault.TestIdentityFile{Spec: codes.Spec, Dir: filepath.Join(home(), "codes")}
	e.unlocker = func() vault.Unlocker { return e.ident }
	return e
}

// Deleted lets codes.Rotate re-seal accounts in Trash too.
func (r layerRecords) Deleted(coll string) map[string]map[string]json.RawMessage {
	out := map[string]map[string]json.RawMessage{}
	for _, d := range r.l.State().Deleted(coll) {
		out[d.ID] = d.Fields
	}
	return out
}

func cmdCodes(l *core.Layer, args []string, e *passEnv) error {
	if principal() != owner {
		return errors.New("access denied: only the owner uses layer codes")
	}
	if len(args) == 0 {
		fmt.Fprint(e.stdout, codesUsage)
		return nil
	}
	r := layerRecords{l}
	cmd, args := args[0], args[1:]
	if cmd == "init" {
		return errors.New("the Codes vault is made on a phone (Codes → Set up), which seals the existing accounts; use `layer codes request` here")
	}
	if ok, err := codesVault.devices(r, cmd, args, e); ok {
		return err
	}
	switch cmd {
	case "ls":
		for _, a := range codes.LoadAccounts(r) {
			fmt.Fprintf(e.stdout, "%-9s %s\n", a.State(), a.Name())
		}
		return nil
	case "otp":
		if len(args) != 1 {
			return errors.New("usage: layer codes otp ISSUER[/LABEL]")
		}
		a, err := codes.Find(codes.LoadAccounts(r), args[0])
		if err != nil {
			return err
		}
		var key []byte
		if a.Secret == "" {
			if key, err = codesVault.key(r, e); err != nil {
				return err
			}
			defer clear(key)
		} else {
			fmt.Fprintf(e.stderr, "%s is not sealed yet (plaintext secret)\n", a.Name())
		}
		secret, err := codes.Secret(key, a)
		if err != nil {
			return err
		}
		code, left, err := codes.Code(a, secret, e.now())
		if err != nil {
			return err
		}
		fmt.Fprintln(e.stdout, code)
		fmt.Fprintf(e.stderr, "%s, %d s left\n", a.Name(), left)
		return nil
	}
	fmt.Fprint(e.stdout, codesUsage)
	return fmt.Errorf("unknown codes command %q", cmd)
}

// cmdTrash prints a collection's deleted records with their last values
// (what Trash would restore), e.g. to check that no plaintext secret is left
// there. Owner only: it isn't filtered by the access policy.
func cmdTrash(l *core.Layer, args []string, out io.Writer) error {
	if principal() != owner {
		return errors.New("access denied: only the owner reads Trash")
	}
	if len(args) != 1 {
		return errors.New("usage: layer trash COLL")
	}
	d := l.State().Deleted(args[0])
	if d == nil {
		d = []core.Removed{}
	}
	b, _ := json.MarshalIndent(d, "", "  ")
	fmt.Fprintln(out, string(b))
	return nil
}
