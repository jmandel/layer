// Command layer is the desktop end of personal-layer: a member device, a CLI
// to read and write records, and `serve`, a keyless relay for other devices.
//
// $LAYER_HOME (default ~/.local/share/layer) holds this device's side:
//
//	device.keyguard  the device key, wrapped by enrolled FIDO2 security keys
//	                 (core/keyguard, docs/key-protection.md); or, before
//	                 `layer key migrate`,
//	device.key       the device key in plaintext (mode 0600)
//	config.json      pinned first device, own ID, peer URLs, relay URL, helpers
//	access.json      who may read what (core/access: helpers' grants)
//	store/           local copy (roster/, logs/, checkpoints/) unless
//	                 config.server names a keyless relay that holds it
//	                 (woodear: /var/lib/layer)
//
// Commands that need the key load it in their own short-lived process, which
// wipes it on exit; with device.keyguard that takes a PIN and a touch, unless
// a `layer unlock --for` agent is running (for pass, codes and trash only if
// it was started with --vaults).
package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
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

type config struct {
	Pinned string   `json:"pinned"`
	Self   string   `json:"self,omitempty"` // this device's ID (the relay lets it prune)
	Peers  []string `json:"peers,omitempty"`
	// Server is the local keyless relay holding this device's copy (woodear:
	// http://127.0.0.1:7321). Empty: the copy is $LAYER_HOME/store.
	Server     string `json:"server,omitempty"`
	HelpersDir string `json:"helpers_dir,omitempty"`
	CompactAt  int    `json:"compact_at,omitempty"` // checkpoint once this many segments are uncovered (default 200, -1 never)
	// TouchFor: reads through an unlock agent of these collections' fields
	// (empty list: every field) need a fresh touch of an enrolled key; off
	// unless set. TouchCache: seconds one touch lasts (default 30).
	TouchFor      map[string][]string `json:"touch_for,omitempty"`
	TouchCache    int                 `json:"touch_cache_seconds,omitempty"`
	AgentDoorUIDs []int               `json:"agent_door_uids,omitempty"` // local UIDs permitted on layer serve's agent-door Unix socket
}

// authenticator is the FIDO2 key; tests swap in a fake.
var authenticator keyguard.Authenticator = keyguard.Tool{}

func home() string {
	if h := os.Getenv("LAYER_HOME"); h != "" {
		return h
	}
	h, _ := os.UserHomeDir()
	return filepath.Join(h, ".local", "share", "layer")
}

func homeFile(name string) string { return filepath.Join(home(), name) }

// guardFile is the wrapped device key in $LAYER_HOME (core/keyguard).
const guardFile = "device.keyguard"

const usageText = `usage: layer <command> [args]

  init --name NAME                 new device + new store (this device is pinned)
  join --name NAME --pinned ID --peer URL...
                                   new device for an existing store; prints its card
  card                             print this device's card (for 'add' elsewhere)
  invite                           print a layer://join link for the phone app
  peers URL...                     set peer URLs (tried in order)
  set COLL ID FIELD=VALUE...       VALUE is JSON if it parses, else a string
  get COLL ID | ls COLL | del COLL ID
  devices | add CARD | remove ID   member devices
  sync [URL...]                    exchange files with the first reachable peer
  compact                          write a checkpoint now (also automatic at 200 segments)
  serve [--listen ADDR]            keyless relay of the local copy (default :7321)
  phone ...                        remote agent door on connected phones (layer phone for help)
  feedback ...                     encrypted feedback mailbox CLI (layer feedback for help)
  pass ...                         password manager, TEST VAULT prototype (layer pass for help)
  codes ...                        Codes (TOTP) vault: devices, ls, otp (layer codes for help)
  trash COLL                       deleted records of COLL with their last values (owner only)
  access [allow|deny|revoke|forget|declare ...]
                                   show or edit who may read what (core/access)

  key migrate [--label L] [--recovery-code]   wrap device.key with a security key
  key enroll [--label L] [--recovery]         add another security key
  key list | key remove SLOT [--recovery]
  key recovery-code                            add or replace the recovery code
  key unwrap                                   write device.key back (rollback)
  unlock [--for 10m] [--vaults] | lock | status
                                               optional key-holding agent; --vaults also
                                               serves pass, codes and trash in the window
  helpers [--dir DIR]                          run the helpers once, unlocked
`

var errUsage = errors.New("usage")

func main() {
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usageText)
		os.Exit(2)
	}
	err := run(os.Args[1], os.Args[2:], os.Stdout)
	if errors.Is(err, errUsage) {
		fmt.Fprint(os.Stderr, usageText)
		os.Exit(2)
	}
	var ex exitCode
	if errors.As(err, &ex) {
		os.Exit(int(ex))
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "layer:", err)
		os.Exit(1)
	}
}

type exitCode int

func (e exitCode) Error() string { return fmt.Sprintf("exit %d", int(e)) }

func run(cmd string, args []string, out io.Writer) error {
	switch cmd {
	case "init":
		return cmdInit(args, out)
	case "join":
		return cmdJoin(args, out)
	case "card":
		return cmdCard(out)
	case "invite":
		c, err := loadConfig()
		if err != nil {
			return err
		}
		return printInvite(c, out)
	case "peers":
		c, err := loadConfig()
		if err != nil {
			return err
		}
		c.Peers = args
		return saveConfig(c)
	case "serve":
		return cmdServe(args, out)
	case "phone":
		return cmdPhone(args, out)
	case "feedback":
		return cmdFeedback(args, out)
	case "key":
		return cmdKey(args, out)
	case "unlock":
		return cmdUnlock(args, out)
	case "lock":
		return cmdLock(out)
	case "status":
		return cmdStatus(out)
	case "agent":
		return cmdAgent(args)
	case "helpers":
		return cmdHelpers(args, out)
	case "access":
		return cmdAccess(args)
	case "pass", "codes", "trash":
		return vaultCommand(cmd, args, out)
	case "set", "get", "ls", "del", "devices", "add", "remove", "sync", "compact":
		return keyed(cmd, args, out)
	}
	return errUsage
}

func newDevice(name string) (*core.Device, error) {
	for _, f := range []string{"device.key", guardFile} {
		if _, err := os.Stat(homeFile(f)); err == nil {
			return nil, fmt.Errorf("%s already has a device", home())
		}
	}
	if err := os.MkdirAll(home(), 0o700); err != nil {
		return nil, err
	}
	d, err := core.NewDevice(name)
	if err != nil {
		return nil, err
	}
	return d, os.WriteFile(homeFile("device.key"), d.Secret(), 0o600)
}

func cmdInit(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("init", flag.ContinueOnError)
	name := fs.String("name", "", "device name")
	if fs.Parse(args) != nil || *name == "" {
		return errUsage
	}
	d, err := newDevice(*name)
	if err != nil {
		return err
	}
	if _, err := core.Create(d, core.DirStore{Root: homeFile("store")}); err != nil {
		return err
	}
	if err := saveConfig(&config{Pinned: d.ID(), Self: d.ID()}); err != nil {
		return err
	}
	fmt.Fprintf(out, "created store; this device %s (%s) is pinned\n", d.ID(), d.Name)
	return nil
}

func cmdJoin(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("join", flag.ContinueOnError)
	name := fs.String("name", "", "device name")
	pinned := fs.String("pinned", "", "ID of the store's first device")
	var peers multi
	fs.Var(&peers, "peer", "peer URL (repeatable)")
	if fs.Parse(args) != nil || *name == "" || *pinned == "" || len(peers) == 0 {
		return errUsage
	}
	d, err := newDevice(*name)
	if err != nil {
		return err
	}
	if err := saveConfig(&config{Pinned: *pinned, Self: d.ID(), Peers: peers}); err != nil {
		return err
	}
	fmt.Fprintln(os.Stderr, "On a member device run: layer add <card below>; then here: layer sync")
	return printCard(d.Card(), out)
}

type multi []string

func (m *multi) String() string     { return strings.Join(*m, ",") }
func (m *multi) Set(v string) error { *m = append(*m, v); return nil }

func printCard(c core.Card, out io.Writer) error {
	b, err := json.Marshal(c)
	if err != nil {
		return err
	}
	fmt.Fprintln(out, base64.RawURLEncoding.EncodeToString(b))
	return nil
}

// cmdCard needs no unlock with a vault: the card is stored in it, public.
func cmdCard(out io.Writer) error {
	if v, err := keyguard.Load(homeFile(guardFile)); err == nil {
		var c core.Card
		if err := json.Unmarshal(v.Card, &c); err != nil {
			return err
		}
		return printCard(c, out)
	}
	d, secret, err := loadPlainDevice()
	if err != nil {
		return err
	}
	defer keyguard.Wipe(secret)
	return printCard(d.Card(), out)
}

// printInvite prints the link a new phone opens to learn the pinned device
// and peer URLs. It carries no secrets; the phone still has to be added.
func printInvite(c *config, out io.Writer) error {
	if len(c.Peers) == 0 {
		return errors.New("set this machine's own URLs first: layer peers URL...")
	}
	fmt.Fprintf(out, "layer://join?pinned=%s&peers=%s\n", c.Pinned, strings.Join(c.Peers, ","))
	return nil
}

func loadConfig() (*config, error) {
	b, err := os.ReadFile(homeFile("config.json"))
	if err != nil {
		return nil, fmt.Errorf("no layer here (%s): run 'layer init' or 'layer join'", home())
	}
	var c config
	return &c, json.Unmarshal(b, &c)
}

func saveConfig(c *config) error {
	b, _ := json.MarshalIndent(c, "", "  ")
	return os.WriteFile(homeFile("config.json"), append(b, '\n'), 0o600)
}

func loadPlainDevice() (*core.Device, []byte, error) {
	secret, err := os.ReadFile(homeFile("device.key"))
	if err != nil {
		return nil, nil, err
	}
	keyguard.Lock(secret)
	d, err := core.LoadDevice(secret)
	if err != nil {
		keyguard.Wipe(secret)
		return nil, nil, err
	}
	return d, secret, nil
}

// session is this process holding the device key, from unlock to close.
type session struct {
	cfg    *config
	dev    *core.Device
	secret []byte
	guard  *keyguard.File // nil for a plaintext device.key
	// dek is the keyguard data key, kept for the command so this desktop's
	// vault identities (sealed under it) open without another touch. Nil
	// for a plaintext device.key and in an unlock agent.
	dek []byte
}

// openSession loads the device key into this process: from the vault (the
// owner enters the PIN and touches an enrolled key) or a plaintext device.key.
// The process is first made non-dumpable, so nothing else running as this
// user can read its memory.
func openSession(c *config) (*session, error) {
	if err := keyguard.Harden(); err != nil {
		return nil, fmt.Errorf("hardening the key-holding process: %w", err)
	}
	if v, err := keyguard.Load(homeFile(guardFile)); err == nil {
		secret, dek, _, err := keyguard.UnlockFIDO2(v, authenticator)
		if err != nil {
			return nil, err
		}
		s, err := sessionFrom(c, v, secret)
		if err != nil {
			keyguard.Wipe(dek)
			return nil, err
		}
		keyguard.Lock(dek)
		s.dek = dek
		return s, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	d, secret, err := loadPlainDevice()
	if err != nil {
		return nil, fmt.Errorf("no device key in %s: %w", home(), err)
	}
	return &session{cfg: c, dev: d, secret: secret}, nil
}

func sessionFrom(c *config, v *keyguard.File, secret []byte) (*session, error) {
	keyguard.Lock(secret)
	d, err := core.LoadDevice(secret)
	if err != nil {
		keyguard.Wipe(secret)
		return nil, err
	}
	return &session{cfg: c, dev: d, secret: secret, guard: v}, nil
}

func (s *session) close() {
	keyguard.Wipe(s.secret, s.dek)
	if s.dev != nil {
		s.dev.Wipe()
	}
}

// open opens this device's copy: the keyless relay over its signed HTTP API
// when config.server is set, else $LAYER_HOME/store (a freshly joined device
// first fetches it from a peer).
func (s *session) open() (*core.Layer, error) {
	c := s.cfg
	if c.Server != "" {
		relay, err := core.DialPeer(s.dev, c.Server)
		if err != nil {
			return nil, fmt.Errorf("local relay (is layer-serve running?): %w", err)
		}
		return core.Open(s.dev, relay, c.Pinned)
	}
	local := core.DirStore{Root: homeFile("store")}
	if names, _ := local.List("roster"); len(names) == 0 {
		if len(c.Peers) == 0 {
			return nil, errors.New("empty local copy and no peers configured")
		}
		peer, err := core.DialPeer(s.dev, c.Peers...)
		if err != nil {
			return nil, err
		}
		if _, err := core.Replicate(local, peer); err != nil {
			return nil, fmt.Errorf("first sync (has a member run 'layer add' for this device?): %w", err)
		}
	}
	return core.Open(s.dev, local, c.Pinned)
}

// keyed runs a command that needs the device key: through a running unlock
// agent if there is one, else by unlocking in this process for this command.
func keyed(cmd string, args []string, out io.Writer) error {
	if path, explicit := agentPath(); path != "" && agentCommands[cmd] {
		err := forward(path, cmd, args, out)
		if !errors.Is(err, errNoAgent) || explicit {
			return err
		}
	}
	return withSession(func(s *session, l *core.Layer) error {
		return dataCmd(l, s.dev, s.cfg, principal(), cmd, args, out)
	})
}

// withSession unlocks the key in this process for one command, opens this
// device's copy, runs f, and finishes (flush, compaction when due).
func withSession(f func(*session, *core.Layer) error) error {
	c, err := loadConfig()
	if err != nil {
		return err
	}
	s, err := openSession(c)
	if err != nil {
		return err
	}
	defer s.close()
	l, err := s.open()
	if err != nil {
		return err
	}
	return finish(l, c, f(s, l))
}

// finish reports rejected files, compacts when due (the key is here anyway,
// and the relay can't), and writes pending changes.
func finish(l *core.Layer, c *config, err error) error {
	if err != nil {
		return err
	}
	for _, r := range l.Rejected {
		fmt.Fprintln(os.Stderr, "warning: rejected", r)
	}
	l.Rejected = nil
	if err := l.Flush(); err != nil {
		return err
	}
	at := c.CompactAt
	if at == 0 {
		at = 200
	}
	if at > 0 && l.Uncovered() >= at {
		n := l.Uncovered()
		if err := l.Checkpoint(); err != nil {
			return fmt.Errorf("checkpoint: %w", err)
		}
		fmt.Fprintf(os.Stderr, "checkpoint written; folded %d segments\n", n)
	}
	return nil
}

func syncCmd(l *core.Layer, d *core.Device, c *config, urls []string, out io.Writer) error {
	if len(urls) == 0 {
		urls = c.Peers
	}
	if len(urls) == 0 {
		return errors.New("no peers: pass URLs or run 'layer peers URL...'")
	}
	start := time.Now()
	peer, err := core.DialPeer(d, urls...)
	if err != nil {
		return err
	}
	rep, err := l.SyncWith(peer)
	if err != nil {
		return err
	}
	fmt.Fprintf(out, "synced with %s: sent %d, received %d files in %s\n", peer.Base, rep.Sent, rep.Received, time.Since(start).Round(time.Millisecond))
	return nil
}

// dataCmd runs a record or device command as principal who (core/access:
// the owner, or a helper's LAYER_PRINCIPAL).
func dataCmd(l *core.Layer, d *core.Device, c *config, who, cmd string, args []string, out io.Writer) error {
	p, err := loadPolicy()
	if err != nil {
		return err
	}
	g := guardedLayer{l: l, p: p, who: who}
	switch cmd {
	case "devices", "add", "remove", "compact":
		if who != owner {
			return fmt.Errorf("%w: only the owner manages devices and compaction", access.ErrDenied)
		}
	}
	switch cmd {
	case "set":
		if len(args) < 3 {
			return errUsage
		}
		fields := map[string]json.RawMessage{}
		for _, kv := range args[2:] {
			k, v, ok := strings.Cut(kv, "=")
			if !ok {
				return fmt.Errorf("expected FIELD=VALUE, got %q", kv)
			}
			if json.Valid([]byte(v)) {
				fields[k] = json.RawMessage(v)
			} else {
				fields[k], _ = json.Marshal(v)
			}
		}
		return g.set(args[0], args[1], fields)
	case "get":
		if len(args) != 2 {
			return errUsage
		}
		rec, err := g.get(args[0], args[1])
		if err != nil {
			return err
		}
		if rec == nil {
			return fmt.Errorf("%s/%s: not found", args[0], args[1])
		}
		b, _ := json.MarshalIndent(rec, "", "  ")
		fmt.Fprintln(out, string(b))
	case "ls":
		if len(args) != 1 {
			return errUsage
		}
		for _, id := range g.ids(args[0]) {
			fmt.Fprintln(out, id)
		}
	case "del":
		if len(args) != 2 {
			return errUsage
		}
		return g.del(args[0], args[1])
	case "sync":
		return syncCmd(l, d, c, args, out)
	case "compact":
		if len(args) != 0 {
			return errUsage
		}
		n := l.Uncovered()
		if err := l.Checkpoint(); err != nil {
			return err
		}
		fmt.Fprintf(out, "checkpoint written; folded %d segments\n", n)
	case "devices":
		r := l.Roster()
		fmt.Fprintf(out, "roster v%d\n", r.Version)
		for _, c := range r.Devices {
			fmt.Fprintf(out, "  %s  %s\n", c.ID, c.Name)
		}
		var removed []string
		for id := range r.Removed {
			removed = append(removed, id)
		}
		sort.Strings(removed)
		for _, id := range removed {
			fmt.Fprintf(out, "  %s  (removed)\n", id)
		}
	case "add":
		if len(args) != 1 {
			return errUsage
		}
		b, err := base64.RawURLEncoding.DecodeString(args[0])
		if err != nil {
			return fmt.Errorf("card: %w", err)
		}
		var card core.Card
		if err := json.Unmarshal(b, &card); err != nil {
			return fmt.Errorf("card: %w", err)
		}
		if err := l.AddDevice(card); err != nil {
			return err
		}
		fmt.Fprintf(out, "added %s (%s)\n", card.ID, card.Name)
	case "remove":
		if len(args) != 1 {
			return errUsage
		}
		return l.RemoveDevice(args[0])
	default:
		return errUsage
	}
	return nil
}

// passEnv and codesEnv are what `layer pass` and `layer codes` use in this
// session. With device.keyguard, this desktop's identity for the vault is
// the one sealed in it, opened with the data key this command's unlock
// already produced (no second touch); without, the test-grade file. (The
// env's unlocker opens with e.ident, except for LAYER_PASS_UNLOCK=fido2.)
func (s *session) passEnv(out io.Writer) *passEnv {
	return s.withIdentity(defaultPassEnv(), pass.Spec, out)
}

func (s *session) codesEnv(out io.Writer) *passEnv {
	return s.withIdentity(defaultCodesEnv(), codes.Spec, out)
}

func (s *session) withIdentity(e *passEnv, spec vault.Spec, out io.Writer) *passEnv {
	e.stdout = out
	if s.guard != nil && s.dek != nil {
		e.ident = keyguard.VaultIdentity{Spec: spec, File: s.guard, DEK: s.dek, Save: func() error { return s.guard.Save(homeFile(guardFile)) }}
	}
	return e
}
