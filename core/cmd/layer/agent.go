package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"personal-layer/core"
	"personal-layer/core/keyguard"
)

// The unlock agent is optional and off by default: `layer unlock --for 10m`
// unwraps the key once and leaves a process (owned by the owner, made
// non-dumpable) holding it until the time runs out or `layer lock`. Commands
// in that window go to it over a Unix socket in $XDG_RUNTIME_DIR/layer/ (a
// 0700 directory) instead of asking for a touch; it serves only processes of
// the same user (SO_PEERCRED). `layer helpers` runs one for the helpers' run.
//
// It serves record reads and writes, sync and compaction only. Adding or
// removing devices and changing the vault always take their own unlock.

var agentCommands = map[string]bool{"get": true, "ls": true, "set": true, "del": true, "devices": true, "sync": true, "compact": true}

var errNoAgent = errors.New("no unlock agent running")

// agentPath is $LAYER_AGENT (explicit: no fallback to unlocking per command
// if it's gone) or the default socket in $XDG_RUNTIME_DIR.
func agentPath() (string, bool) {
	if p := os.Getenv("LAYER_AGENT"); p != "" {
		return p, true
	}
	if d := os.Getenv("XDG_RUNTIME_DIR"); d != "" {
		return filepath.Join(d, "layer", "agent.sock"), false
	}
	return "", false
}

type agentRequest struct {
	Args        []string `json:"args"`
	Interactive bool     `json:"interactive"` // the client can ask the owner for a touch
	// Principal is the caller's LAYER_PRINCIPAL (core/access): a helper gets
	// only its namespaces and grants. The agent serves its own uid only, so
	// this guards against mistakes, as LAYER_PRINCIPAL does without an agent.
	Principal string `json:"principal,omitempty"`
	Proof     *proof `json:"proof,omitempty"`
}

// who is the principal a request runs as (none: the owner, as without
// LAYER_PRINCIPAL).
func (r agentRequest) who() string {
	if r.Principal == "" {
		return owner
	}
	return r.Principal
}

type proof struct {
	Slot     string `json:"slot"`
	AuthData []byte `json:"auth_data"`
	Sig      []byte `json:"sig"`
}

type agentResponse struct {
	Out   string        `json:"out"`
	Note  string        `json:"note,omitempty"` // for stderr
	Err   string        `json:"err,omitempty"`
	Usage bool          `json:"usage,omitempty"`
	Touch *touchRequest `json:"touch,omitempty"`
}

// touchRequest asks the client for a touch proof over Challenge.
type touchRequest struct {
	RPID      string   `json:"rp_id"`
	Challenge []byte   `json:"challenge"`
	Slots     []string `json:"slots"`
	CredIDs   [][]byte `json:"cred_ids"`
}

func call(path string, req agentRequest) (*agentResponse, error) {
	conn, err := net.DialTimeout("unix", path, 2*time.Second)
	if err != nil {
		return nil, errNoAgent
	}
	defer conn.Close()
	if err := json.NewEncoder(conn).Encode(req); err != nil {
		return nil, err
	}
	var resp agentResponse
	if err := json.NewDecoder(conn).Decode(&resp); err != nil {
		return nil, fmt.Errorf("unlock agent: %w", err)
	}
	return &resp, nil
}

var interactive = stdinIsTerminal

func stdinIsTerminal() bool {
	fi, err := os.Stdin.Stat()
	return err == nil && fi.Mode()&os.ModeCharDevice != 0
}

// forward runs a command in the agent, doing a touch if it asks for one.
func forward(path, cmd string, args []string, out io.Writer) error {
	req := agentRequest{Args: append([]string{cmd}, args...), Interactive: interactive(), Principal: principal()}
	resp, err := call(path, req)
	if err != nil {
		return err
	}
	if t := resp.Touch; t != nil {
		creds := make([]keyguard.Cred, len(t.CredIDs))
		for i, id := range t.CredIDs {
			creds[i] = keyguard.Cred{ID: id}
		}
		cdh := sha256.Sum256(t.Challenge)
		i, ad, sig, err := authenticator.Presence(t.RPID, creds, cdh[:])
		if err != nil {
			return err
		}
		req.Proof = &proof{Slot: t.Slots[i], AuthData: ad, Sig: sig}
		if resp, err = call(path, req); err != nil {
			return err
		}
	}
	io.WriteString(out, resp.Out)
	if resp.Note != "" {
		fmt.Fprintln(os.Stderr, resp.Note)
	}
	if resp.Usage {
		return errUsage
	}
	if resp.Err != "" {
		return errors.New(resp.Err)
	}
	return nil
}

type agent struct {
	mu        sync.Mutex
	s         *session
	l         *core.Layer
	path      string
	uid       int // the only uid served
	until     time.Time
	ln        *net.UnixListener
	done      chan struct{}
	stopOnce  sync.Once
	touchedAt time.Time
	challenge []byte
	issued    time.Time
}

// startAgent serves s on a socket at path until d passes or stop.
func startAgent(s *session, path string, d time.Duration) (*agent, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, err
	}
	if err := os.Chmod(filepath.Dir(path), 0o700); err != nil {
		return nil, err
	}
	if c, err := net.Dial("unix", path); err == nil {
		c.Close()
		return nil, errors.New("an unlock agent is already running")
	}
	os.Remove(path)
	l, err := s.open()
	if err != nil {
		return nil, err
	}
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, err
	}
	os.Chmod(path, 0o600)
	a := &agent{s: s, l: l, path: path, uid: os.Getuid(), until: time.Now().Add(d), ln: ln, done: make(chan struct{})}
	time.AfterFunc(d, a.stop)
	go a.serve()
	return a, nil
}

func (a *agent) stop() {
	a.stopOnce.Do(func() {
		a.ln.Close()
		os.Remove(a.path)
		a.mu.Lock()
		a.s.close()
		a.mu.Unlock()
		close(a.done)
	})
}

func (a *agent) serve() {
	for {
		c, err := a.ln.AcceptUnix()
		if err != nil {
			return
		}
		go a.handle(c)
	}
}

func (a *agent) handle(c *net.UnixConn) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Minute))
	enc := json.NewEncoder(c)
	// Read the request before answering, even a refusal, so the client's
	// write doesn't race our close (it would see a broken pipe, not why).
	var req agentRequest
	derr := json.NewDecoder(io.LimitReader(c, 1<<20)).Decode(&req)
	if uid, err := peerUID(c); err != nil || uid != a.uid {
		enc.Encode(agentResponse{Err: fmt.Sprintf("unlock agent: uid %d not allowed", uid)})
		return
	}
	if derr != nil || len(req.Args) == 0 {
		enc.Encode(agentResponse{Err: "unlock agent: bad request"})
		return
	}
	enc.Encode(a.do(req))
}

func (a *agent) do(req agentRequest) agentResponse {
	cmd, args := req.Args[0], req.Args[1:]
	switch cmd {
	case "_lock":
		go a.stop()
		return agentResponse{Out: "locked\n"}
	case "_status":
		return agentResponse{Out: fmt.Sprintf("unlocked until %s (agent pid %d)\n", a.until.Format("15:04:05"), os.Getpid())}
	}
	if !agentCommands[cmd] {
		return agentResponse{Err: cmd + " is not available through the unlock agent; run it after 'layer lock'"}
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	select {
	case <-a.done:
		return agentResponse{Err: "unlock agent: locked"}
	default:
	}
	if err := a.l.Sync(); err != nil {
		return agentResponse{Err: err.Error()}
	}
	var out bytes.Buffer
	var note string
	var err error
	if hidden, guarded := a.guarded(cmd, args); guarded {
		var resp *agentResponse
		if resp, hidden = a.checkTouch(req, hidden); resp != nil {
			return *resp
		}
		if hidden != nil {
			err = getRedacted(a.l, req.who(), args, hidden, &out)
			note = fmt.Sprintf("layer: %s/%s: left out %s (needs a touch; run it in a terminal)", args[0], args[1], strings.Join(hidden, ", "))
		} else {
			err = dataCmd(a.l, a.s.dev, a.s.cfg, req.who(), cmd, args, &out)
		}
	} else {
		err = dataCmd(a.l, a.s.dev, a.s.cfg, req.who(), cmd, args, &out)
	}
	err = finish(a.l, a.s.cfg, err)
	resp := agentResponse{Out: out.String(), Note: note, Usage: errors.Is(err, errUsage)}
	if err != nil && !resp.Usage {
		resp.Err = err.Error()
	}
	return resp
}

// guarded says whether a command reads fields under the touch policy, and
// which fields of the record are guarded.
func (a *agent) guarded(cmd string, args []string) ([]string, bool) {
	if cmd != "get" || len(args) != 2 {
		return nil, false
	}
	fields, ok := a.s.cfg.TouchFor[args[0]]
	if !ok {
		return nil, false
	}
	rec := a.l.State().Get(args[0], args[1])
	var hit []string
	for f := range rec {
		if len(fields) == 0 || contains(fields, f) {
			hit = append(hit, f)
		}
	}
	return hit, len(hit) > 0
}

func contains(xs []string, x string) bool {
	for _, y := range xs {
		if y == x {
			return true
		}
	}
	return false
}

// checkTouch applies the touch policy. It returns a response to send
// instead (a touch request or an error), or the fields to leave out (nil
// when the read may go ahead in full).
func (a *agent) checkTouch(req agentRequest, hidden []string) (*agentResponse, []string) {
	cache := time.Duration(a.s.cfg.TouchCache) * time.Second
	if cache == 0 {
		cache = 30 * time.Second
	}
	if time.Since(a.touchedAt) < cache {
		return nil, nil
	}
	v := a.s.guard
	if v == nil {
		return &agentResponse{Err: "touch_for needs a wrapped key (layer key migrate)"}, nil
	}
	if p := req.Proof; p != nil && a.challenge != nil && time.Since(a.issued) < 2*time.Minute {
		cdh := sha256.Sum256(a.challenge)
		a.challenge = nil // single use
		s := v.Slot(p.Slot)
		if s == nil {
			return &agentResponse{Err: "touch proof: unknown slot"}, nil
		}
		if err := keyguard.VerifyPresence(*s, v.RPID, cdh[:], p.AuthData, p.Sig, false); err != nil {
			return &agentResponse{Err: "touch proof: " + err.Error()}, nil
		}
		a.touchedAt = time.Now()
		return nil, nil
	}
	if !req.Interactive {
		return nil, hidden
	}
	a.challenge = make([]byte, 32)
	rand.Read(a.challenge)
	a.issued = time.Now()
	t := &touchRequest{RPID: v.RPID, Challenge: a.challenge}
	for _, s := range v.SlotsOf(keyguard.KindFIDO2) {
		t.Slots = append(t.Slots, s.ID)
		t.CredIDs = append(t.CredIDs, s.CredID)
	}
	return &agentResponse{Touch: t}, nil
}

// getRedacted is `get` (under the access policy) without the hidden fields.
func getRedacted(l *core.Layer, who string, args, hidden []string, out io.Writer) error {
	p, err := loadPolicy()
	if err != nil {
		return err
	}
	full, err := guardedLayer{l: l, p: p, who: who}.get(args[0], args[1])
	if err != nil {
		return err
	}
	if full == nil {
		return fmt.Errorf("%s/%s: not found", args[0], args[1])
	}
	rec := map[string]json.RawMessage{}
	for f, v := range full {
		if !contains(hidden, f) {
			rec[f] = v
		}
	}
	b, _ := json.MarshalIndent(rec, "", "  ")
	fmt.Fprintln(out, string(b))
	return nil
}

func parseFor(fs *flag.FlagSet) *time.Duration {
	return fs.Duration("for", 10*time.Minute, "how long to stay unlocked (max 12h)")
}

// cmdUnlock unwraps the key (PIN + touch) and hands it to a detached agent.
func cmdUnlock(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("unlock", flag.ContinueOnError)
	d := parseFor(fs)
	if fs.Parse(args) != nil || fs.NArg() != 0 || *d <= 0 || *d > 12*time.Hour {
		return errUsage
	}
	path, _ := agentPath()
	if path == "" {
		return errors.New("XDG_RUNTIME_DIR is not set")
	}
	if resp, err := call(path, agentRequest{Args: []string{"_status"}}); err == nil {
		fmt.Fprint(out, "already ", resp.Out)
		return nil
	}
	c, err := loadConfig()
	if err != nil {
		return err
	}
	s, err := openSession(c)
	if err != nil {
		return err
	}
	defer s.close()
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	child := exec.Command(exe, "agent", "--for", d.String(), "--socket", path)
	child.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	stdin, err := child.StdinPipe()
	if err != nil {
		return err
	}
	stdout, err := child.StdoutPipe()
	if err != nil {
		return err
	}
	if err := child.Start(); err != nil {
		return err
	}
	stdin.Write(s.secret)
	stdin.Close()
	line, _ := bufio.NewReader(stdout).ReadString('\n')
	if strings.TrimSpace(line) != "ready" {
		child.Wait()
		return fmt.Errorf("unlock agent did not start: %s", strings.TrimSpace(line))
	}
	child.Process.Release()
	fmt.Fprintf(out, "unlocked for %s (until %s); 'layer lock' ends it sooner\n", *d, time.Now().Add(*d).Format("15:04"))
	return nil
}

// cmdAgent is the detached agent started by cmdUnlock: the key arrives on stdin.
func cmdAgent(args []string) error {
	fs := flag.NewFlagSet("agent", flag.ContinueOnError)
	d := parseFor(fs)
	path := fs.String("socket", "", "socket path")
	if fs.Parse(args) != nil || *path == "" {
		return errUsage
	}
	fail := func(err error) error { fmt.Println("error:", err); return err }
	if err := keyguard.Harden(); err != nil {
		return fail(err)
	}
	secret, err := io.ReadAll(io.LimitReader(os.Stdin, 1<<16))
	if err != nil {
		return fail(err)
	}
	c, err := loadConfig()
	if err != nil {
		return fail(err)
	}
	v, err := keyguard.Load(homeFile(guardFile))
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return fail(err)
	}
	s, err := sessionFrom(c, v, secret)
	if err != nil {
		return fail(err)
	}
	a, err := startAgent(s, *path, *d)
	if err != nil {
		s.close()
		return fail(err)
	}
	fmt.Println("ready")
	os.Stdout.Close()
	<-a.done
	return nil
}

func cmdLock(out io.Writer) error {
	path, _ := agentPath()
	resp, err := call(path, agentRequest{Args: []string{"_lock"}})
	if errors.Is(err, errNoAgent) {
		fmt.Fprintln(out, "not unlocked")
		return nil
	}
	if err != nil {
		return err
	}
	fmt.Fprint(out, resp.Out)
	return nil
}

func cmdStatus(out io.Writer) error {
	if path, _ := agentPath(); path != "" {
		if resp, err := call(path, agentRequest{Args: []string{"_status"}}); err == nil {
			fmt.Fprint(out, resp.Out)
			return nil
		}
	}
	switch {
	case exists(homeFile(guardFile)):
		fmt.Fprintln(out, "locked: each command unlocks with a security key (PIN + touch)")
	case exists(homeFile("device.key")):
		fmt.Fprintln(out, "plaintext device.key (not wrapped; see 'layer key migrate')")
	default:
		fmt.Fprintf(out, "no device key in %s\n", home())
	}
	return nil
}

func exists(p string) bool { _, err := os.Stat(p); return err == nil }
