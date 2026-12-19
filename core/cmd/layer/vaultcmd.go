package main

import (
	"errors"
	"flag"
	"fmt"
	"os"
	"strings"

	"personal-layer/core/vault"
)

// vaultCmd is what `layer pass` and `layer codes` share: the device
// commands of a core/vault vault (request, pending, approve, members,
// revoke) and opening it on this desktop. Phones and desktops ask and
// approve the same way; each vault has its own members, so access to
// Pass's vault grants nothing in Codes' and the other way round.
type vaultCmd struct {
	spec vault.Spec
	cmd  string // "pass", "codes": `layer <cmd>`
	app  string // the phone app: "Pass", "Codes"
	what string // "TEST vault", "Codes vault"
	// word names the vault in approve prompts ("vault", "Codes vault");
	// items names what rotation re-encrypts ("every entry", "every account").
	word, items string
	// noVault is the hint when there is no vault yet.
	noVault string
	// create lets `init` make the vault on this desktop (Pass only: Codes'
	// vault is made on a phone, which seals the existing accounts).
	create bool
	// rotate replaces the key after a revoke, re-sealing the app's values.
	rotate func(r vault.Records, oldKey []byte, by string) ([]byte, []string, error)
}

// request publishes this desktop's member record (making its test
// identity first if needed). With create (init) and no vault anywhere, it
// creates the vault instead.
func (v vaultCmd) request(r vault.Records, create bool, args []string, e *passEnv) error {
	fs := flag.NewFlagSet(v.cmd+" request", flag.ContinueOnError)
	h, _ := os.Hostname()
	name := fs.String("name", h, "this desktop's name, as phones will show it")
	if err := fs.Parse(args); err != nil {
		return err
	}
	wraps := v.spec.LoadWraps(r)
	cur := vault.CurrentVault(wraps)
	if cur == "" && (!create || !v.create) {
		return errors.New(v.noVault)
	}
	m, err := e.ident.Create(*name)
	if err != nil {
		return err
	}
	fmt.Fprintf(e.stdout, "this desktop: %s, %s\n", m.Name, e.ident.Protection())
	if cur == "" {
		if _, err := v.spec.CreateVault(r, m); err != nil {
			return err
		}
		fmt.Fprintf(e.stdout, "created the %s; key code %s\n", v.what, vault.Fingerprint(m.Recipient))
		return nil
	}
	for _, w := range wraps {
		if w.Vault == cur && w.Member == m.ID {
			fmt.Fprintf(e.stdout, "already has access; key code %s\n", vault.Fingerprint(m.Recipient))
			return nil
		}
	}
	v.spec.Join(r, m)
	fmt.Fprintf(e.stdout, "asked for access. Key code: %s\n", vault.Fingerprint(m.Recipient))
	fmt.Fprintf(e.stdout, "On a phone (%s, unlocked) or a desktop with access (`layer %s approve`), allow the device showing this code.\n", v.app, v.cmd)
	fmt.Fprintf(e.stdout, "Then sync (`layer sync`) and this desktop can open the %s.\n", v.what)
	return nil
}

func (v vaultCmd) pending(r vault.Records, e *passEnv) error {
	wraps := v.spec.LoadWraps(r)
	cur := vault.CurrentVault(wraps)
	if cur == "" {
		fmt.Fprintln(e.stdout, "no vault yet")
		return nil
	}
	p := vault.Pending(v.spec.LoadMembers(r), wraps, cur)
	if len(p) == 0 {
		fmt.Fprintln(e.stdout, "no devices waiting")
	}
	for _, m := range p {
		fmt.Fprintf(e.stdout, "%s  %-8s %-20s %s\n", vault.Fingerprint(m.Recipient), m.Kind, m.Name, m.ID)
	}
	return nil
}

func (v vaultCmd) members(r vault.Records, e *passEnv) error {
	wraps := v.spec.LoadWraps(r)
	cur := vault.CurrentVault(wraps)
	members := v.spec.LoadMembers(r)
	byID := map[string]vault.Member{}
	for _, m := range members {
		byID[m.ID] = m
	}
	me, _ := e.ident.Member()
	if cur == "" {
		fmt.Fprintln(e.stdout, "no vault yet")
	} else {
		fmt.Fprintf(e.stdout, "vault %s, with access:\n", cur)
	}
	for _, w := range wraps {
		if w.Vault != cur {
			continue
		}
		code := "               "
		if m, ok := byID[w.Member]; ok {
			code = vault.Fingerprint(m.Recipient)
		}
		mark := ""
		if w.Member != "" && w.Member == me.ID {
			mark = "  (this desktop)"
		}
		fmt.Fprintf(e.stdout, "  %s  %-8s %s%s\n", code, w.Kind, w.Name, mark)
	}
	if p := vault.Pending(members, wraps, cur); len(p) > 0 && cur != "" {
		fmt.Fprintln(e.stdout, "waiting:")
		for _, m := range p {
			fmt.Fprintf(e.stdout, "  %s  %-8s %s\n", vault.Fingerprint(m.Recipient), m.Kind, m.Name)
		}
	}
	return nil
}

func (v vaultCmd) approve(r vault.Records, args []string, e *passEnv) error {
	fs := flag.NewFlagSet(v.cmd+" approve", flag.ContinueOnError)
	yes := fs.Bool("y", false, "don't ask")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 1 {
		return fmt.Errorf("usage: layer %s approve [-y] DEVICE|CODE", v.cmd)
	}
	wraps := v.spec.LoadWraps(r)
	cur := vault.CurrentVault(wraps)
	if cur == "" {
		return errors.New("no vault yet")
	}
	m, err := vault.FindMember(vault.Pending(v.spec.LoadMembers(r), wraps, cur), fs.Arg(0))
	if err != nil {
		return fmt.Errorf("%w among waiting devices (see layer %s pending)", err, v.cmd)
	}
	fmt.Fprintf(e.stdout, "Allow %s (%s) to open the %s?\nIt should show the key code %s.\n", m.Name, m.Kind, v.word, vault.Fingerprint(m.Recipient))
	if !*yes && !confirm(e) {
		fmt.Fprintln(e.stdout, "not allowed")
		return nil
	}
	key, err := v.key(r, e)
	if err != nil {
		return err
	}
	defer clear(key)
	me, _ := e.ident.Member()
	if err := v.spec.Approve(r, key, m, me.ID); err != nil {
		return err
	}
	fmt.Fprintf(e.stdout, "allowed %s; it can open the %s after its next sync\n", m.Name, v.word)
	return nil
}

func (v vaultCmd) revoke(r vault.Records, args []string, e *passEnv) error {
	fs := flag.NewFlagSet(v.cmd+" revoke", flag.ContinueOnError)
	yes := fs.Bool("y", false, "don't ask")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 1 {
		return fmt.Errorf("usage: layer %s revoke [-y] DEVICE|CODE", v.cmd)
	}
	m, err := vault.FindMember(v.spec.LoadMembers(r), fs.Arg(0))
	if err != nil {
		return err
	}
	fmt.Fprintf(e.stdout, "Remove %s (%s, key code %s)? It loses access and the vault key is rotated (%s re-encrypted).\n", m.Name, m.Kind, vault.Fingerprint(m.Recipient), v.items)
	if !*yes && !confirm(e) {
		fmt.Fprintln(e.stdout, "not removed")
		return nil
	}
	key, err := v.key(r, e)
	if err != nil {
		return err
	}
	defer clear(key)
	me, _ := e.ident.Member()
	v.spec.Revoke(r, m.ID)
	newKey, dropped, err := v.rotate(r, key, me.ID)
	if err != nil {
		return err
	}
	clear(newKey)
	fmt.Fprintf(e.stdout, "removed %s; vault key rotated and %s re-encrypted\n", m.Name, v.items)
	if len(dropped) > 0 {
		fmt.Fprintf(e.stdout, "YubiKey wraps removed (re-add with `layer %s yubikey add`): %s\n", v.cmd, strings.Join(dropped, ", "))
	}
	return nil
}

// key opens the vault with this desktop's unlocker, saying on stderr what
// protects it.
func (v vaultCmd) key(r vault.Records, e *passEnv) ([]byte, error) {
	wraps := v.spec.LoadWraps(r)
	cur := vault.CurrentVault(wraps)
	if cur == "" {
		return nil, errors.New(v.noVault)
	}
	u := e.unlocker()
	key, err := u.Unlock(wraps, cur)
	if err != nil {
		return nil, err
	}
	if w, ok := u.(*windowIdentity); ok {
		fmt.Fprintln(e.stderr, w.openedNote())
	} else {
		fmt.Fprintf(e.stderr, "vault opened with %s\n", u.Protection())
	}
	return key, nil
}

// devices runs the shared device commands; ok is false for other commands.
func (v vaultCmd) devices(r vault.Records, cmd string, args []string, e *passEnv) (ok bool, err error) {
	switch cmd {
	case "request":
		return true, v.request(r, false, args, e)
	case "init":
		return true, v.request(r, true, args, e)
	case "pending":
		return true, v.pending(r, e)
	case "members":
		return true, v.members(r, e)
	case "approve":
		return true, v.approve(r, args, e)
	case "revoke":
		return true, v.revoke(r, args, e)
	}
	return false, nil
}
