package main

import (
	"bufio"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"personal-layer/core"
	"personal-layer/core/pass"
	"personal-layer/core/vault"
)

// `layer pass`: the password manager on the layer (core/pass), prototype.
// TEST DATA ONLY: there is deliberately no import from ~/.password-store,
// and nothing here runs gpg. It runs as the owner (admin principal) against
// a normal $LAYER_HOME; helpers (LAYER_PRINCIPAL set) are refused.
//
// The desktop opens the vault through a vault.Unlocker:
//   - with device.keyguard (woodear after `layer key migrate`): its pass
//     identity sealed in device.keyguard (keyguard.VaultIdentity), opened by
//     the same PIN + touch that unlocks the device key for the command;
//   - with a plaintext device.key (scratch homes, tests): a test-grade 0600
//     file in $LAYER_HOME/pass/ (vault.TestIdentityFile: "test identity, not
//     YubiKey-protected");
//   - LAYER_PASS_UNLOCK=fido2: a YubiKey wrap of the vault key itself
//     (fido2-assert against $LAYER_PASS_FIDO2_DEVICE, a second PIN + touch).

const passUsage = `usage: layer pass <command>   (TEST VAULT, prototype)

Devices (phones and desktops ask and approve the same way):
  request [--name NAME]       publish this desktop's pass identity and print its key code;
                              an unlocked phone or desktop approves it
  init [--name NAME]          like request, but creates the vault if there is none
  pending                     devices waiting for access, with their key codes
  approve [-y] DEVICE|CODE    show the device's code, ask y/N, then wrap the vault key for it
  members                     devices with access, and those waiting
  revoke [-y] DEVICE|CODE     ask y/N, then remove a device and rotate the vault key
  yubikey add NAME            add a YubiKey (FIDO2 hmac-secret) wrap

Entries:
  ls [PREFIX] [--flat]        list entries (no unlock)
  find TERM...                entries whose path or url match (no unlock)
  show [-c[N]] PATH           print the entry, or copy line N (default 1) for 45 s
  otp [-c] PATH               current TOTP code from the entry's otpauth:// line
  insert [-m] [--url U] PATH  read the password (or with -m the whole entry) from stdin
  generate [-n] [-c] [--url U] PATH [LEN]   new random password (default 24; -n: no symbols)
  rm PATH                     delete (goes to the layer's Trash)
  samples                     add ~12 fake entries
  wipe                        delete every test entry, wrap and member
`

// passEnv is what `layer pass` and `layer codes` touch outside the layer
// (ident: this desktop's identity for that vault); tests replace it.
type passEnv struct {
	ident    vault.DesktopIdentity
	stdin    io.Reader
	stdout   io.Writer
	stderr   io.Writer
	unlocker func() vault.Unlocker
	clip     func(string) error
	now      func() time.Time
	// confirm, if set, answers y/N questions instead of reading stdin (an
	// unlock window asks the client).
	confirm func() bool
}

func defaultPassEnv() *passEnv {
	e := &passEnv{ident: pass.TestIdentityFile(filepath.Join(home(), "pass")), stdin: os.Stdin, stdout: os.Stdout, stderr: os.Stderr, clip: copyToClipboard, now: time.Now}
	e.unlocker = func() vault.Unlocker {
		if os.Getenv("LAYER_PASS_UNLOCK") == "fido2" {
			return pass.FIDO2Unlocker{Key: pass.Fido2Tool{Device: os.Getenv("LAYER_PASS_FIDO2_DEVICE")}}
		}
		return e.ident
	}
	return e
}

// layerRecords adapts core.Layer to pass.Records.
type layerRecords struct{ l *core.Layer }

func (r layerRecords) IDs(coll string) []string { return r.l.State().IDs(coll) }
func (r layerRecords) Get(coll, id string) map[string]json.RawMessage {
	return r.l.State().Get(coll, id)
}
func (r layerRecords) Set(coll, id string, f map[string]json.RawMessage) { r.l.Set(coll, id, f) }
func (r layerRecords) Delete(coll, id string)                            { r.l.Delete(coll, id) }

func cmdPass(l *core.Layer, args []string, e *passEnv) error {
	if principal() != owner {
		return errors.New("access denied: only the owner uses layer pass")
	}
	if len(args) == 0 {
		fmt.Fprint(e.stdout, passUsage)
		return nil
	}
	r := layerRecords{l}
	cmd, args := args[0], args[1:]
	if ok, err := passVault.devices(r, cmd, args, e); ok {
		return err
	}
	switch cmd {
	case "yubikey":
		if len(args) != 2 || args[0] != "add" {
			return errors.New("usage: layer pass yubikey add NAME")
		}
		key, err := vaultKey(r, e)
		if err != nil {
			return err
		}
		defer clear(key)
		return pass.EnrollYubiKey(r, key, pass.Fido2Tool{Device: os.Getenv("LAYER_PASS_FIDO2_DEVICE")}, args[1])
	case "ls":
		return passLs(r, args, e)
	case "find", "search":
		for _, en := range pass.LoadEntries(r) {
			if pass.Matches(en.Path, en.URL, strings.Join(args, " ")) {
				fmt.Fprintln(e.stdout, en.Path)
			}
		}
		return nil
	case "show":
		return passShow(r, args, e)
	case "otp":
		return passOTP(r, args, e)
	case "insert", "add":
		return passInsert(r, args, e)
	case "generate":
		return passGenerate(r, args, e)
	case "rm", "remove":
		if len(args) != 1 {
			return errors.New("usage: layer pass rm PATH")
		}
		return pass.Remove(r, args[0])
	case "samples":
		key, err := vaultKey(r, e)
		if err != nil {
			return err
		}
		defer clear(key)
		for _, s := range pass.SampleEntries() {
			if _, err := pass.Put(r, key, s.Path, s.URL, s.Text); err != nil {
				return err
			}
		}
		fmt.Fprintf(e.stdout, "added %d sample entries\n", len(pass.SampleEntries()))
		return nil
	case "wipe":
		n := pass.Wipe(r)
		fmt.Fprintf(e.stdout, "wiped %d test entries and every wrap and member\n", n)
		return nil
	}
	fmt.Fprint(e.stdout, passUsage)
	return fmt.Errorf("unknown pass command %q", cmd)
}

// passVault is Pass's vault for the shared device commands (vaultcmd.go).
var passVault = vaultCmd{
	spec: pass.Spec, cmd: "pass", app: "Pass", what: "TEST vault", word: "vault", items: "every entry",
	noVault: "there's no vault yet: create one on a phone, or here with `layer pass init`",
	create:  true,
	rotate:  pass.Rotate,
}

// vaultKey opens Pass's vault with this desktop's unlocker, saying on
// stderr what protects it.
func vaultKey(r pass.Records, e *passEnv) ([]byte, error) { return passVault.key(r, e) }

func passLs(r pass.Records, args []string, e *passEnv) error {
	flat := false
	prefix := ""
	for _, a := range args {
		if a == "--flat" {
			flat = true
		} else {
			prefix = strings.Trim(a, "/")
		}
	}
	var paths []string
	for _, en := range pass.LoadEntries(r) {
		if prefix == "" || en.Path == prefix || strings.HasPrefix(en.Path, prefix+"/") {
			paths = append(paths, en.Path)
		}
	}
	sort.Strings(paths)
	if flat {
		for _, p := range paths {
			fmt.Fprintln(e.stdout, p)
		}
		return nil
	}
	// A small tree, like pass's.
	if prefix == "" {
		fmt.Fprintln(e.stdout, "Password Store (TEST VAULT)")
	} else {
		fmt.Fprintln(e.stdout, prefix)
	}
	var last []string
	for _, p := range paths {
		parts := strings.Split(strings.TrimPrefix(strings.TrimPrefix(p, prefix), "/"), "/")
		common := 0
		for common < len(last) && common < len(parts)-1 && last[common] == parts[common] {
			common++
		}
		for i := common; i < len(parts); i++ {
			fmt.Fprintf(e.stdout, "%s└── %s\n", strings.Repeat("    ", i), parts[i])
		}
		last = parts[:len(parts)-1]
	}
	return nil
}

// clipFlag parses pass's -c / -cN / --clip[=N].
func clipFlag(args []string) (line int, rest []string) {
	for _, a := range args {
		switch {
		case a == "-c" || a == "--clip":
			line = 1
		case strings.HasPrefix(a, "-c") && len(a) > 2:
			line, _ = strconv.Atoi(a[2:])
		case strings.HasPrefix(a, "--clip="):
			line, _ = strconv.Atoi(strings.TrimPrefix(a, "--clip="))
		default:
			rest = append(rest, a)
		}
	}
	return line, rest
}

func reveal(r pass.Records, path string, e *passEnv) (pass.Body, error) {
	en, ok := pass.Find(r, strings.Trim(path, "/"))
	if !ok {
		return "", fmt.Errorf("%s is not in the vault", path)
	}
	key, err := vaultKey(r, e)
	if err != nil {
		return "", err
	}
	defer clear(key)
	return pass.Reveal(key, en)
}

func passShow(r pass.Records, args []string, e *passEnv) error {
	line, rest := clipFlag(args)
	if len(rest) != 1 {
		return errors.New("usage: layer pass show [-c[N]] PATH")
	}
	b, err := reveal(r, rest[0], e)
	if err != nil {
		return err
	}
	if line == 0 {
		fmt.Fprint(e.stdout, string(b))
		if !strings.HasSuffix(string(b), "\n") {
			fmt.Fprintln(e.stdout)
		}
		return nil
	}
	v := b.Line(line)
	if v == "" {
		return fmt.Errorf("no line %d", line)
	}
	if err := e.clip(v); err != nil {
		return err
	}
	fmt.Fprintf(e.stdout, "Copied %s to clipboard. Will clear in 45 seconds.\n", rest[0])
	return nil
}

func passOTP(r pass.Records, args []string, e *passEnv) error {
	line, rest := clipFlag(args)
	if len(rest) != 1 {
		return errors.New("usage: layer pass otp [-c] PATH")
	}
	b, err := reveal(r, rest[0], e)
	if err != nil {
		return err
	}
	u := b.OTPURL()
	if u == "" {
		return fmt.Errorf("%s has no otpauth:// line", rest[0])
	}
	code, _, err := pass.TOTP(u, e.now())
	if err != nil {
		return err
	}
	if line > 0 {
		return e.clip(code)
	}
	fmt.Fprintln(e.stdout, code)
	return nil
}

func passInsert(r pass.Records, args []string, e *passEnv) error {
	fs := flag.NewFlagSet("pass insert", flag.ContinueOnError)
	multi := fs.Bool("m", false, "read the whole entry until EOF")
	url := fs.String("url", "", "website or app id (for autofill)")
	fs.Bool("f", false, "overwrite without asking (always)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 1 {
		return errors.New("usage: layer pass insert [-m] [--url U] PATH")
	}
	var text string
	if *multi {
		b, err := io.ReadAll(e.stdin)
		if err != nil {
			return err
		}
		text = string(b)
	} else {
		pw, err := readSecret(e, "Enter password for "+fs.Arg(0)+": ")
		if err != nil {
			return err
		}
		text = pw + "\n"
	}
	key, err := vaultKey(r, e)
	if err != nil {
		return err
	}
	defer clear(key)
	_, err = pass.Put(r, key, fs.Arg(0), *url, text)
	return err
}

func passGenerate(r pass.Records, args []string, e *passEnv) error {
	fs := flag.NewFlagSet("pass generate", flag.ContinueOnError)
	noSym := fs.Bool("n", false, "no symbols")
	clip := fs.Bool("c", false, "copy instead of printing")
	url := fs.String("url", "", "website or app id (for autofill)")
	fs.Bool("f", false, "overwrite without asking (always)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() < 1 || fs.NArg() > 2 {
		return errors.New("usage: layer pass generate [-n] [-c] PATH [LEN]")
	}
	n := 24
	if fs.NArg() == 2 {
		var err error
		if n, err = strconv.Atoi(fs.Arg(1)); err != nil {
			return err
		}
	}
	classes := []string{pass.Lower, pass.Upper, pass.Digits}
	if !*noSym {
		classes = append(classes, pass.Symbols)
	}
	pw, err := pass.Generate(n, classes...)
	if err != nil {
		return err
	}
	key, err := vaultKey(r, e)
	if err != nil {
		return err
	}
	defer clear(key)
	// Keep the entry's other lines when regenerating.
	text := pw + "\n"
	if en, ok := pass.Find(r, strings.Trim(fs.Arg(0), "/")); ok {
		if old, err := pass.Reveal(key, en); err == nil {
			if _, rest, ok := strings.Cut(string(old), "\n"); ok {
				text = pw + "\n" + rest
			}
		}
	}
	if _, err := pass.Put(r, key, fs.Arg(0), *url, text); err != nil {
		return err
	}
	if *clip {
		return e.clip(pw)
	}
	fmt.Fprintf(e.stdout, "The generated password for %s is:\n%s\n", fs.Arg(0), pw)
	return nil
}

// confirm asks "[y/N]" on stdout and reads the answer from stdin.
func confirm(e *passEnv) bool {
	if e.confirm != nil {
		return e.confirm()
	}
	fmt.Fprint(e.stdout, "[y/N] ")
	line, _ := bufio.NewReader(e.stdin).ReadString('\n')
	a := strings.ToLower(strings.TrimSpace(line))
	return a == "y" || a == "yes"
}

// readSecret reads a line, without echo when stdin is a terminal.
func readSecret(e *passEnv, prompt string) (string, error) {
	if f, ok := e.stdin.(*os.File); ok {
		if st, err := f.Stat(); err == nil && st.Mode()&os.ModeCharDevice != 0 {
			fmt.Fprint(os.Stderr, prompt)
			stty := func(arg string) { c := exec.Command("stty", arg); c.Stdin = f; c.Run() }
			stty("-echo")
			defer func() { stty("echo"); fmt.Fprintln(os.Stderr) }()
		}
	}
	line, err := bufio.NewReader(e.stdin).ReadString('\n')
	if err != nil && line == "" {
		return "", err
	}
	return strings.TrimRight(line, "\r\n"), nil
}

// copyToClipboard puts v on the X clipboard with xclip and clears it after
// 45 s (PASSWORD_STORE_CLIP_TIME) if it still holds v. The background job
// compares hashes, so v isn't in its environment or arguments.
func copyToClipboard(v string) error {
	c := exec.Command("xclip", "-selection", "clipboard")
	c.Stdin = strings.NewReader(v)
	if err := c.Run(); err != nil {
		return fmt.Errorf("xclip: %w", err)
	}
	secs := 45
	if s, err := strconv.Atoi(os.Getenv("PASSWORD_STORE_CLIP_TIME")); err == nil && s > 0 {
		secs = s
	}
	h := sha256.Sum256([]byte(v))
	script := fmt.Sprintf(`sleep %d; [ "$(xclip -o -selection clipboard 2>/dev/null | sha256sum | cut -d' ' -f1)" = %s ] && printf '' | xclip -selection clipboard`, secs, hex.EncodeToString(h[:]))
	bg := exec.Command("sh", "-c", script)
	return bg.Start()
}
