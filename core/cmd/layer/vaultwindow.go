package main

import (
	"bytes"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"sort"
	"strings"
	"time"

	"personal-layer/core"
	"personal-layer/core/access"
	"personal-layer/core/codes"
	"personal-layer/core/keyguard"
	"personal-layer/core/pass"
	"personal-layer/core/vault"
)

// The vault window is opt-in: `layer unlock --for 10m --vaults` opens this
// desktop's Pass and Codes vault identities from device.keyguard with the
// same PIN + touch as the device key and hands them to the unlock agent,
// which holds them (mlocked, in its non-dumpable process) until the window
// ends or `layer lock`, then wipes them. In the window the agent runs
// `layer pass`, `codes` and `trash` for the owner; each prints one stderr
// line saying it went through the window. Helpers (LAYER_PRINCIPAL set)
// are refused, by the client and again by the agent. Without --vaults the
// agent answers Fallback and those commands unlock for themselves as before.

var vaultCommands = map[string]bool{"pass": true, "codes": true, "trash": true}

// errFallback: the window doesn't serve this command; unlock for it here.
var errFallback = errors.New("not served by the unlock window")

// What a forwarded vault command uses on the client side; tests swap them.
var (
	cliStdin  io.Reader = os.Stdin
	errOut    io.Writer = os.Stderr
	clipboard           = copyToClipboard
)

// vaultSpecs are the vaults whose identities device.keyguard can hold.
var vaultSpecs = []vault.Spec{pass.Spec, codes.Spec}

// vaultIdentities opens this desktop's vault identities with the data key
// this session's unlock produced (no further touch). The caller wipes them.
func (s *session) vaultIdentities() (map[string][]byte, error) {
	if s.guard == nil || s.dek == nil {
		return nil, errors.New("--vaults needs a wrapped device key (device.keyguard; see 'layer key migrate')")
	}
	ids := map[string][]byte{}
	for _, spec := range vaultSpecs {
		if s.guard.Identities[spec.Name] == nil {
			continue
		}
		sec, err := s.guard.OpenIdentity(s.dek, spec.Name)
		if err != nil {
			wipeAll(ids)
			return nil, err
		}
		keyguard.Lock(sec)
		ids[spec.Name] = sec
	}
	if len(ids) == 0 {
		return nil, errors.New("device.keyguard holds no vault identity yet ('layer pass request' / 'layer codes request')")
	}
	return ids, nil
}

// vaultCommand runs `layer pass|codes|trash`: through an unlock window with
// the vaults open if there is one, else unlocking for this command.
func vaultCommand(cmd string, args []string, out io.Writer) error {
	if principal() != owner {
		return fmt.Errorf("%w: only the owner uses layer %s", access.ErrDenied, cmd)
	}
	if path, _ := agentPath(); path != "" {
		err := forwardVault(path, cmd, args, out)
		if !errors.Is(err, errNoAgent) && !errors.Is(err, errFallback) {
			return err
		}
	}
	return withSession(func(s *session, l *core.Layer) error {
		switch cmd {
		case "pass":
			return cmdPass(l, args, s.passEnv(out))
		case "codes":
			return cmdCodes(l, args, s.codesEnv(out))
		}
		return cmdTrash(l, args, out)
	})
}

// forwardVault runs a vault command in the agent. Input is read here first
// (pass insert); a y/N question (approve, revoke) is shown and answered
// here, then the command runs again with the answer.
func forwardVault(path, cmd string, args []string, out io.Writer) error {
	req := agentRequest{Args: append([]string{cmd}, args...), Interactive: interactive(), Principal: principal()}
	if cmd == "pass" && len(args) > 0 && (args[0] == "insert" || args[0] == "add") {
		// Read stdin only if the window has the vaults open; otherwise the
		// command reads it itself after unlocking.
		st, err := call(path, agentRequest{Args: []string{"_status"}})
		if err != nil {
			return err
		}
		if len(st.Vaults) == 0 {
			return errFallback
		}
		if req.Stdin, err = passInput(args[1:]); err != nil {
			return err
		}
	}
	resp, err := call(path, req)
	if err != nil {
		return err
	}
	shown := ""
	if resp.Confirm && !resp.Fallback {
		io.WriteString(out, resp.Out)
		shown = resp.Out
		req.Answer = "n"
		if confirm(&passEnv{stdin: cliStdin, stdout: out}) {
			req.Answer = "y"
		}
		if resp, err = call(path, req); err != nil {
			return err
		}
	}
	if resp.Fallback {
		return errFallback
	}
	io.WriteString(out, strings.TrimPrefix(resp.Out, shown))
	io.WriteString(errOut, resp.Stderr)
	if resp.Note != "" {
		fmt.Fprintln(errOut, resp.Note)
	}
	if resp.Clip != "" {
		if err := clipboard(resp.Clip); err != nil {
			return err
		}
	}
	if resp.Usage {
		return errUsage
	}
	if resp.Err != "" {
		return errors.New(resp.Err)
	}
	return nil
}

// passInput reads what `pass insert` would read from stdin: everything
// with -m, else one line (without echo on a terminal).
func passInput(args []string) ([]byte, error) {
	fs := flag.NewFlagSet("pass insert", flag.ContinueOnError)
	fs.SetOutput(io.Discard)
	multi := fs.Bool("m", false, "")
	fs.String("url", "", "")
	fs.Bool("f", false, "")
	if fs.Parse(args) != nil || fs.NArg() != 1 {
		return nil, nil // the agent reports the usage error
	}
	if *multi {
		return io.ReadAll(cliStdin)
	}
	pw, err := readSecret(&passEnv{stdin: cliStdin}, "Enter password for "+fs.Arg(0)+": ")
	if err != nil {
		return nil, err
	}
	return []byte(pw + "\n"), nil
}

// status is the agent's answer to `layer status`.
func (a *agent) status() agentResponse {
	a.mu.Lock()
	defer a.mu.Unlock()
	until := a.until.Format("15:04:05")
	out := fmt.Sprintf("unlocked until %s (agent pid %d)\n", until, os.Getpid())
	names := a.vaultNames()
	if len(names) > 0 {
		out += fmt.Sprintf("vaults open until %s (%s): layer pass, codes and trash run without PIN or touch\n", until, strings.Join(names, ", "))
	} else {
		out += "vaults closed: layer pass, codes and trash ask for PIN + touch ('layer unlock --vaults' opens them)\n"
	}
	return agentResponse{Out: out, Vaults: names}
}

func (a *agent) vaultNames() []string {
	var names []string
	for n := range a.vaults {
		names = append(names, n)
	}
	sort.Strings(names)
	return names
}

// doVault runs a vault command in the window, with the held identities.
func (a *agent) doVault(req agentRequest) agentResponse {
	cmd, args := req.Args[0], req.Args[1:]
	a.mu.Lock()
	defer a.mu.Unlock()
	select {
	case <-a.done:
		return agentResponse{Fallback: true}
	default:
	}
	if a.vaults == nil || !time.Now().Before(a.until) {
		return agentResponse{Fallback: true}
	}
	// The agent serves only its own uid, so this guards against mistakes
	// (a helper's LAYER_PRINCIPAL), as vaultCommand does on the client.
	if req.who() != owner {
		return agentResponse{Err: fmt.Sprintf("%v: helpers get no vault access through the unlock window (only the owner uses layer %s)", access.ErrDenied, cmd)}
	}
	if err := a.l.Sync(); err != nil {
		return agentResponse{Err: err.Error()}
	}
	var out, stderr bytes.Buffer
	var clip string
	asked, askAt := false, 0
	e := &passEnv{stdin: bytes.NewReader(req.Stdin), stdout: &out, stderr: &stderr, now: time.Now}
	e.clip = func(v string) error { clip = v; return nil }
	e.confirm = func() bool {
		switch req.Answer {
		case "y":
			return true
		case "n":
			return false
		}
		asked, askAt = true, out.Len()
		return false
	}
	var w *windowIdentity
	if cmd != "trash" {
		spec := pass.Spec
		if cmd == "codes" {
			spec = codes.Spec
		}
		w = &windowIdentity{spec: spec, file: a.s.guard, secret: a.vaults[spec.Name], until: a.until}
		e.ident = w
		e.unlocker = func() vault.Unlocker { return w }
	}
	var err error
	switch cmd {
	case "pass":
		err = cmdPass(a.l, args, e)
	case "codes":
		err = cmdCodes(a.l, args, e)
	case "trash":
		err = cmdTrash(a.l, args, &out)
	}
	if err != nil || asked {
		// Drop whatever the command changed in memory before it stopped,
		// so the next command doesn't write it.
		if l, oerr := a.s.open(); oerr == nil {
			a.l = l
		}
	}
	switch {
	case errors.Is(err, errFallback):
		return agentResponse{Fallback: true}
	case asked:
		return agentResponse{Out: out.String()[:askAt], Confirm: true}
	}
	err = finish(a.l, a.s.cfg, err)
	resp := agentResponse{Out: out.String(), Stderr: stderr.String(), Clip: clip, Usage: errors.Is(err, errUsage)}
	if w == nil || !w.opened {
		resp.Note = fmt.Sprintf("via unlock window (until %s); vault not opened", a.until.Format("15:04"))
	}
	if err != nil && !resp.Usage {
		resp.Err = err.Error()
	}
	return resp
}

// windowIdentity is this desktop's identity for one vault as an unlock
// window holds it: the public member record from device.keyguard and the
// secret the agent was handed. It can't seal a new identity (no data key
// here): Create answers errFallback, so `request` unlocks for itself.
type windowIdentity struct {
	spec   vault.Spec
	file   *keyguard.File
	secret []byte
	until  time.Time
	opened bool // the command opened the vault
}

func (w *windowIdentity) Protection() string {
	return fmt.Sprintf("%s; held by the unlock window until %s", keyguard.Protection, w.until.Format("15:04"))
}

// openedNote is the stderr line for a vault opened through the window.
func (w *windowIdentity) openedNote() string {
	return fmt.Sprintf("vault opened via unlock window (until %s)", w.until.Format("15:04"))
}

func (w *windowIdentity) Member() (vault.Member, error) {
	if w.file == nil || w.file.Identities[w.spec.Name] == nil || w.secret == nil {
		return vault.Member{}, errFallback
	}
	return w.file.Identities[w.spec.Name].MemberOf(), nil
}

func (w *windowIdentity) Create(string) (vault.Member, error) { return w.Member() }

func (w *windowIdentity) Unlock(wraps []vault.Wrap, vaultID string) ([]byte, error) {
	m, err := w.Member()
	if err != nil {
		return nil, err
	}
	w.opened = true
	return vault.IdentityUnlocker{Spec: w.spec, MemberID: m.ID, Identity: string(w.secret)}.Unlock(wraps, vaultID)
}
