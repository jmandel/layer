package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"

	"personal-layer/core"
	"personal-layer/core/codes"
	"personal-layer/core/keyguard"
	"personal-layer/core/pass"
	"personal-layer/core/vault"
)

// defaultRPID names the FIDO2 relying party the device-key credentials are
// made for. It never leaves this machine; it only has to stay the same.
const defaultRPID = "layer.woodear"

func cmdKey(args []string, out io.Writer) error {
	if len(args) == 0 {
		return errUsage
	}
	sub, args := args[0], args[1:]
	switch sub {
	case "migrate":
		return keyMigrate(args, out)
	case "list":
		return keyList(out)
	case "enroll", "remove", "recovery-code", "unwrap":
		return keyChange(sub, args, out)
	}
	return errUsage
}

// keyMigrate wraps the plaintext device.key: enroll a first security key,
// write device.keyguard, unlock it again to prove the round trip, then shred
// device.key. Test-grade vault identities ($LAYER_HOME/pass, codes) move
// into device.keyguard too (same member, so existing approvals stay) and
// are shredded with it. Touches: two to enroll (make the credential, read
// its hmac-secret), one to verify.
func keyMigrate(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("key migrate", flag.ContinueOnError)
	label := fs.String("label", "yubikey 1", "name for this security key")
	rpID := fs.String("rp-id", defaultRPID, "FIDO2 relying party id")
	withCode := fs.Bool("recovery-code", false, "also add a recovery code (printed once)")
	if fs.Parse(args) != nil || fs.NArg() != 0 {
		return errUsage
	}
	c, err := loadConfig()
	if err != nil {
		return err
	}
	vpath := homeFile(guardFile)
	if _, err := os.Stat(vpath); err == nil {
		return errors.New("device.keyguard already exists; use 'layer key enroll'")
	}
	if err := keyguard.Harden(); err != nil {
		return err
	}
	d, secret, err := loadPlainDevice()
	if err != nil {
		return err
	}
	defer keyguard.Wipe(secret)
	defer d.Wipe()
	card, _ := json.Marshal(d.Card())
	f, dek, err := keyguard.Seal(*rpID, d.ID(), card, secret)
	if err != nil {
		return err
	}
	defer keyguard.Wipe(dek)
	fmt.Fprintf(out, "Enrolling the first security key for device %s (%s).\n", d.ID(), d.Name)
	if _, err := keyguard.EnrollFIDO2(f, dek, authenticator, *label); err != nil {
		return err
	}
	code := ""
	if *withCode {
		if code, err = keyguard.SetRecoveryCode(f, dek); err != nil {
			return err
		}
	}
	var moved []vault.TestIdentityFile
	for _, t := range testIdentities() {
		if !t.Exists() {
			continue
		}
		m, id, err := t.Read()
		if err != nil {
			return err
		}
		err = f.SetIdentity(dek, t.Spec.Name, m, id)
		keyguard.Wipe(id)
		if err != nil {
			return err
		}
		moved = append(moved, t)
	}
	tmp := vpath + ".new"
	if err := f.Save(tmp); err != nil {
		return err
	}
	fmt.Fprintln(out, "Checking that the wrapped key opens: unlock once more.")
	check, err := keyguard.Load(tmp)
	if err != nil {
		return err
	}
	got, dek2, _, err := keyguard.UnlockFIDO2(check, authenticator)
	if err != nil {
		os.Remove(tmp)
		return fmt.Errorf("round trip failed, device.key kept: %w", err)
	}
	same := bytes.Equal(got, secret)
	for _, t := range moved {
		_, want, _ := t.Read()
		have, err := check.OpenIdentity(dek2, t.Spec.Name)
		same = same && err == nil && bytes.Equal(have, want)
		keyguard.Wipe(have, want)
	}
	keyguard.Wipe(got, dek2)
	if !same {
		os.Remove(tmp)
		return errors.New("round trip returned a different key; device.key kept")
	}
	if err := os.Rename(tmp, vpath); err != nil {
		return err
	}
	if c.Self == "" {
		c.Self = d.ID()
		if err := saveConfig(c); err != nil {
			return err
		}
	}
	if err := shred(homeFile("device.key")); err != nil {
		return fmt.Errorf("device.keyguard written, but removing device.key failed: %w", err)
	}
	fmt.Fprintf(out, "device.keyguard written (slot %q); device.key overwritten and removed.\n", *label)
	for _, t := range moved {
		for _, p := range t.Paths() {
			if err := shred(p); err != nil {
				return fmt.Errorf("%s identity moved into device.keyguard, but removing %s failed: %w", t.Spec.Name, p, err)
			}
		}
		os.Remove(t.Dir) // only if empty
		fmt.Fprintf(out, "%s identity moved into device.keyguard; %s overwritten and removed.\n", t.Spec.Name, t.Paths()[0])
	}
	if code != "" {
		printCode(out, code)
	}
	fmt.Fprintln(out, "Enroll your other keys now: layer key enroll --label \"yubikey 2\"")
	return nil
}

func printCode(out io.Writer, code string) {
	fmt.Fprintf(out, "\nRecovery code (shown once; write it down, keep it offline):\n\n    %s\n\n", code)
}

// keyChange unlocks the vault (an enrolled key, or --recovery for the code)
// and then changes it.
func keyChange(sub string, args []string, out io.Writer) error {
	fs := flag.NewFlagSet("key "+sub, flag.ContinueOnError)
	label := fs.String("label", "", "name for the new security key")
	withCode := fs.Bool("recovery", false, "unlock with the recovery code instead of a security key")
	if fs.Parse(args) != nil {
		return errUsage
	}
	if (sub == "remove") != (fs.NArg() == 1) || fs.NArg() > 1 {
		return errUsage
	}
	vpath := homeFile(guardFile)
	f, err := keyguard.Load(vpath)
	if err != nil {
		return err
	}
	if sub == "remove" && f.Slot(fs.Arg(0)) == nil {
		return fmt.Errorf("no slot %s (see 'layer key list')", fs.Arg(0))
	}
	if sub == "unwrap" {
		if _, err := os.Stat(homeFile("device.key")); err == nil {
			return errors.New("device.key already exists")
		}
	}
	if err := keyguard.Harden(); err != nil {
		return err
	}
	var secret, dek []byte
	if *withCode {
		code, err := readSecretLine("Recovery code: ")
		if err != nil {
			return err
		}
		secret, dek, err = keyguard.UnlockCode(f, code)
		if err != nil {
			return err
		}
	} else {
		fmt.Fprintln(out, "Unlock with an enrolled security key first.")
		if secret, dek, _, err = keyguard.UnlockFIDO2(f, authenticator); err != nil {
			return err
		}
	}
	defer keyguard.Wipe(secret, dek)
	switch sub {
	case "enroll":
		if *label == "" {
			*label = fmt.Sprintf("yubikey %d", len(f.SlotsOf(keyguard.KindFIDO2))+1)
		}
		fmt.Fprintln(out, "Now the new security key (unplug the others if several are attached).")
		s, err := keyguard.EnrollFIDO2(f, dek, authenticator, *label)
		if err != nil {
			return err
		}
		fmt.Fprintf(out, "enrolled %q as slot %s\n", s.Label, s.ID)
	case "remove":
		if err := f.RemoveSlot(fs.Arg(0)); err != nil {
			return err
		}
		fmt.Fprintf(out, "removed slot %s\n", fs.Arg(0))
	case "recovery-code":
		code, err := keyguard.SetRecoveryCode(f, dek)
		if err != nil {
			return err
		}
		if err := f.Save(vpath); err != nil {
			return err
		}
		printCode(out, code)
		return nil
	case "unwrap":
		if err := os.WriteFile(homeFile("device.key"), secret, 0o600); err != nil {
			return err
		}
		fmt.Fprintln(out, "wrote device.key in plaintext (mode 0600); device.keyguard kept")
		for _, t := range testIdentities() {
			id := f.Identities[t.Spec.Name]
			if id == nil {
				continue
			}
			sec, err := f.OpenIdentity(dek, t.Spec.Name)
			if err != nil {
				return err
			}
			err = t.Write(id.MemberOf(), sec)
			keyguard.Wipe(sec)
			if err != nil {
				return err
			}
			fmt.Fprintf(out, "wrote the %s identity to %s (test-grade, mode 0600)\n", t.Spec.Name, t.Paths()[0])
		}
		fmt.Fprintf(out, "move device.keyguard away (e.g. mv %s %s.unwrapped) so commands use device.key\n", homeFile(guardFile), homeFile(guardFile))
		return nil
	}
	return f.Save(vpath)
}

func keyList(out io.Writer) error {
	f, err := keyguard.Load(homeFile(guardFile))
	if err != nil {
		return err
	}
	var card core.Card
	json.Unmarshal(f.Card, &card)
	fmt.Fprintf(out, "device %s (%s), relying party %s\n", f.Device, card.Name, f.RPID)
	for _, s := range f.Slots {
		fmt.Fprintf(out, "  %s  %-8s  %-20s  added %s\n", s.ID, s.Kind, s.Label, s.Added.Format("2006-01-02"))
	}
	for _, t := range testIdentities() {
		if id := f.Identities[t.Spec.Name]; id != nil {
			fmt.Fprintf(out, "%s vault identity: %s, key code %s (member %s)\n", t.Spec.Name, id.Name, vault.Fingerprint(id.Recipient), id.Member)
		}
	}
	return nil
}

// testIdentities are the test-grade vault identity files a desktop with a
// plaintext device.key uses (vault.TestIdentityFile).
func testIdentities() []vault.TestIdentityFile {
	return []vault.TestIdentityFile{
		pass.TestIdentityFile(homeFile("pass")),
		{Spec: codes.Spec, Dir: homeFile("codes")},
	}
}

// readSecretLine reads a line from the terminal without echo.
func readSecretLine(prompt string) (string, error) {
	tty, err := os.OpenFile("/dev/tty", os.O_RDWR, 0)
	if err != nil {
		return "", errors.New("needs a terminal")
	}
	defer tty.Close()
	fmt.Fprint(tty, prompt)
	stty := func(arg string) {
		c := exec.Command("stty", arg)
		c.Stdin = tty
		c.Run()
	}
	stty("-echo")
	defer stty("echo")
	line, err := bufio.NewReader(tty).ReadString('\n')
	fmt.Fprintln(tty)
	return strings.TrimSpace(line), err
}

// shred overwrites a file with random bytes, syncs, and removes it. On a
// journaling or copy-on-write filesystem or an SSD the old blocks may
// survive (docs/key-protection.md); this is what can be done from here.
func shred(path string) error {
	fi, err := os.Stat(path)
	if err != nil {
		return err
	}
	f, err := os.OpenFile(path, os.O_WRONLY, 0)
	if err != nil {
		return err
	}
	junk := make([]byte, fi.Size())
	rand.Read(junk)
	_, err = f.WriteAt(junk, 0)
	if err == nil {
		err = f.Sync()
	}
	f.Close()
	if err != nil {
		return err
	}
	return os.Remove(path)
}
