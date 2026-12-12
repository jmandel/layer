// Command layer is the desktop end of personal-layer: a member device with a
// local copy, a CLI to read and write records, and `serve` for other devices.
//
// State lives in $LAYER_HOME (default ~/.local/share/layer):
//
//	device.key    this device's private keys (mode 0600; not yet wrapped)
//	config.json   pinned first device + peer URLs
//	store/        local copy: roster/ and logs/
//	received      rewritten by `serve` whenever a peer uploads a file
package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"personal-layer/core"
	"personal-layer/core/access"
)

type config struct {
	Pinned string   `json:"pinned"`
	Peers  []string `json:"peers,omitempty"`
}

func home() string {
	if h := os.Getenv("LAYER_HOME"); h != "" {
		return h
	}
	h, _ := os.UserHomeDir()
	return filepath.Join(h, ".local", "share", "layer")
}

func usage() {
	fmt.Fprint(os.Stderr, `usage: layer <command> [args]

  init --name NAME                 new device + new store (this device is pinned)
  join --name NAME --pinned ID --peer URL...
                                   new device for an existing store; prints its card
  card                             print this device's card (for 'add' elsewhere)
  invite                           print a layer://join link for the phone app
  add CARD | remove ID | devices   manage member devices
  peers URL...                     set peer URLs (tried in order)
  set COLL ID FIELD=VALUE...       VALUE is JSON if it parses, else a string
  get COLL ID | ls COLL | del COLL ID
  sync [URL...]                    exchange files with the first reachable peer
  compact                          write a checkpoint now (serve does it at 200 segments)
  serve [--listen ADDR]            serve the local copy (default :7321)
  pass ...                         password manager, TEST VAULT prototype (layer pass for help)
  codes ...                        Codes (TOTP) vault: devices, ls, otp (layer codes for help)
  trash COLL                       deleted records of COLL with their last values (owner only)
  access [allow|deny|revoke|forget|declare ...]
                                   show or edit who may read what (core/access)
`)
	os.Exit(2)
}

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	cmd, args := os.Args[1], os.Args[2:]
	var err error
	switch cmd {
	case "init":
		err = cmdInit(args)
	case "join":
		err = cmdJoin(args)
	case "card":
		err = withDevice(func(d *core.Device, _ *config) error { return printCard(d) })
	case "invite":
		err = withDevice(func(_ *core.Device, c *config) error { return printInvite(c) })
	case "peers":
		err = withDevice(func(_ *core.Device, c *config) error { c.Peers = args; return saveConfig(c) })
	case "serve":
		err = cmdServe(args)
	case "sync":
		err = withLayer(func(l *core.Layer, d *core.Device, c *config) error { return syncCmd(l, d, c, args) })
	case "pass":
		err = withLayer(func(l *core.Layer, _ *core.Device, _ *config) error { return cmdPass(l, args, defaultPassEnv()) })
	case "trash":
		err = withLayer(func(l *core.Layer, _ *core.Device, _ *config) error { return cmdTrash(l, args) })
	case "codes":
		err = withLayer(func(l *core.Layer, _ *core.Device, _ *config) error { return cmdCodes(l, args, defaultCodesEnv()) })
	case "access":
		err = cmdAccess(args)
	case "compact":
		err = withLayer(func(l *core.Layer, d *core.Device, c *config) error {
			n := l.Uncovered()
			if err := l.Checkpoint(); err != nil {
				return err
			}
			fmt.Printf("checkpoint written; folded %d segments\n", n)
			return nil
		})
	default:
		err = withLayer(func(l *core.Layer, _ *core.Device, _ *config) error { return dataCmd(l, cmd, args) })
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "layer:", err)
		os.Exit(1)
	}
}

func storeDir() core.DirStore { return core.DirStore{Root: filepath.Join(home(), "store")} }

func newDevice(name string) (*core.Device, error) {
	if _, err := os.Stat(filepath.Join(home(), "device.key")); err == nil {
		return nil, fmt.Errorf("%s already has a device", home())
	}
	if err := os.MkdirAll(home(), 0o700); err != nil {
		return nil, err
	}
	d, err := core.NewDevice(name)
	if err != nil {
		return nil, err
	}
	return d, os.WriteFile(filepath.Join(home(), "device.key"), d.Secret(), 0o600)
}

func cmdInit(args []string) error {
	fs := flag.NewFlagSet("init", flag.ExitOnError)
	name := fs.String("name", "", "device name")
	fs.Parse(args)
	if *name == "" {
		usage()
	}
	d, err := newDevice(*name)
	if err != nil {
		return err
	}
	if _, err := core.Create(d, storeDir()); err != nil {
		return err
	}
	if err := saveConfig(&config{Pinned: d.ID()}); err != nil {
		return err
	}
	fmt.Printf("created store; this device %s (%s) is pinned\n", d.ID(), d.Name)
	return nil
}

func cmdJoin(args []string) error {
	fs := flag.NewFlagSet("join", flag.ExitOnError)
	name := fs.String("name", "", "device name")
	pinned := fs.String("pinned", "", "ID of the store's first device")
	var peers multi
	fs.Var(&peers, "peer", "peer URL (repeatable)")
	fs.Parse(args)
	if *name == "" || *pinned == "" || len(peers) == 0 {
		usage()
	}
	d, err := newDevice(*name)
	if err != nil {
		return err
	}
	if err := saveConfig(&config{Pinned: *pinned, Peers: peers}); err != nil {
		return err
	}
	fmt.Fprintln(os.Stderr, "On a member device run: layer add <card below>; then here: layer sync")
	return printCard(d)
}

type multi []string

func (m *multi) String() string     { return strings.Join(*m, ",") }
func (m *multi) Set(v string) error { *m = append(*m, v); return nil }

func printCard(d *core.Device) error {
	b, err := json.Marshal(d.Card())
	if err != nil {
		return err
	}
	fmt.Println(base64.RawURLEncoding.EncodeToString(b))
	return nil
}

// printInvite prints the link a new phone opens to learn the pinned device
// and peer URLs. It carries no secrets; the phone still has to be added.
func printInvite(c *config) error {
	if len(c.Peers) == 0 {
		return errors.New("set this machine's own URLs first: layer peers URL...")
	}
	fmt.Printf("layer://join?pinned=%s&peers=%s\n", c.Pinned, strings.Join(c.Peers, ","))
	return nil
}

func loadConfig() (*config, error) {
	b, err := os.ReadFile(filepath.Join(home(), "config.json"))
	if err != nil {
		return nil, fmt.Errorf("no layer here (%s): run 'layer init' or 'layer join'", home())
	}
	var c config
	return &c, json.Unmarshal(b, &c)
}

func saveConfig(c *config) error {
	b, _ := json.MarshalIndent(c, "", "  ")
	return os.WriteFile(filepath.Join(home(), "config.json"), append(b, '\n'), 0o600)
}

func withDevice(f func(*core.Device, *config) error) error {
	c, err := loadConfig()
	if err != nil {
		return err
	}
	secret, err := os.ReadFile(filepath.Join(home(), "device.key"))
	if err != nil {
		return err
	}
	d, err := core.LoadDevice(secret)
	if err != nil {
		return err
	}
	return f(d, c)
}

// withLayer opens the local copy; a freshly joined device first fetches the
// roster and logs from a peer.
func withLayer(f func(*core.Layer, *core.Device, *config) error) error {
	return withDevice(func(d *core.Device, c *config) error {
		local := storeDir()
		if names, _ := local.List("roster"); len(names) == 0 {
			if len(c.Peers) == 0 {
				return errors.New("empty local copy and no peers configured")
			}
			peer, err := core.DialPeer(d, c.Peers...)
			if err != nil {
				return err
			}
			if _, err := core.Replicate(local, peer); err != nil {
				return fmt.Errorf("first sync (has a member run 'layer add' for this device?): %w", err)
			}
		}
		l, err := core.Open(d, local, c.Pinned)
		if err != nil {
			return err
		}
		if err := f(l, d, c); err != nil {
			return err
		}
		for _, r := range l.Rejected {
			fmt.Fprintln(os.Stderr, "warning: rejected", r)
		}
		return l.Flush()
	})
}

func syncCmd(l *core.Layer, d *core.Device, c *config, urls []string) error {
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
	fmt.Printf("synced with %s: sent %d, received %d files in %s\n", peer.Base, rep.Sent, rep.Received, time.Since(start).Round(time.Millisecond))
	return nil
}

func dataCmd(l *core.Layer, cmd string, args []string) error {
	p, err := loadPolicy()
	if err != nil {
		return err
	}
	g := guardedLayer{l: l, p: p, who: principal()}
	switch cmd {
	case "devices", "add", "remove":
		if g.who != owner {
			return fmt.Errorf("%w: only the owner manages devices", access.ErrDenied)
		}
	}
	switch cmd {
	case "set":
		if len(args) < 3 {
			usage()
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
			usage()
		}
		rec, err := g.get(args[0], args[1])
		if err != nil {
			return err
		}
		if rec == nil {
			return fmt.Errorf("%s/%s: not found", args[0], args[1])
		}
		out, _ := json.MarshalIndent(rec, "", "  ")
		fmt.Println(string(out))
	case "ls":
		if len(args) != 1 {
			usage()
		}
		for _, id := range g.ids(args[0]) {
			fmt.Println(id)
		}
	case "del":
		if len(args) != 2 {
			usage()
		}
		return g.del(args[0], args[1])
	case "devices":
		r := l.Roster()
		fmt.Printf("roster v%d\n", r.Version)
		for _, c := range r.Devices {
			fmt.Printf("  %s  %s\n", c.ID, c.Name)
		}
		var removed []string
		for id := range r.Removed {
			removed = append(removed, id)
		}
		sort.Strings(removed)
		for _, id := range removed {
			fmt.Printf("  %s  (removed)\n", id)
		}
	case "add":
		if len(args) != 1 {
			usage()
		}
		b, err := base64.RawURLEncoding.DecodeString(args[0])
		if err != nil {
			return fmt.Errorf("card: %w", err)
		}
		var c core.Card
		if err := json.Unmarshal(b, &c); err != nil {
			return fmt.Errorf("card: %w", err)
		}
		if err := l.AddDevice(c); err != nil {
			return err
		}
		fmt.Printf("added %s (%s)\n", c.ID, c.Name)
	case "remove":
		if len(args) != 1 {
			usage()
		}
		return l.RemoveDevice(args[0])
	default:
		usage()
	}
	return nil
}

// compactLoop checks every 10 minutes whether enough segments have piled up
// to write a checkpoint (see core/checkpoint.go), under the server's lock.
func compactLoop(l *core.Layer, mu *sync.Mutex, at int) {
	if at <= 0 {
		return
	}
	for {
		mu.Lock()
		if err := l.Sync(); err == nil && l.Uncovered() >= at {
			n := l.Uncovered()
			if err := l.Checkpoint(); err != nil {
				fmt.Fprintln(os.Stderr, "checkpoint:", err)
			} else {
				fmt.Printf("checkpoint written; folded %d segments\n", n)
			}
		}
		mu.Unlock()
		time.Sleep(10 * time.Minute)
	}
}

func cmdServe(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	listen := fs.String("listen", ":7321", "listen address")
	compactAt := fs.Int("compact-at", 200, "write a checkpoint once this many segments aren't covered by one (0 = never)")
	fs.Parse(args)
	return withDevice(func(d *core.Device, c *config) error {
		l, err := core.Open(d, storeDir(), c.Pinned)
		if err != nil {
			return err
		}
		var mu sync.Mutex
		go compactLoop(l, &mu, *compactAt)
		srv := &http.Server{
			Addr:              *listen,
			Handler:           logRequests(markReceived(core.NewServerWithLock(l, &mu))),
			ReadHeaderTimeout: 10 * time.Second,
		}
		fmt.Printf("serving %s on %s (LAN + Tailscale clients only)\n", storeDir().Root, *listen)
		return srv.ListenAndServe()
	})
}

// markReceived rewrites $LAYER_HOME/received after a peer uploads a file, so
// local helpers can react to new data (deploy/layer-helpers.path watches it).
func markReceived(h http.Handler) http.Handler {
	stamp := filepath.Join(home(), "received")
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		h.ServeHTTP(sw, r)
		if r.Method == http.MethodPut && sw.code == http.StatusCreated {
			os.WriteFile(stamp, []byte(time.Now().UTC().Format(time.RFC3339Nano)+"\n"), 0o600)
		}
	})
}

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int) { w.code = c; w.ResponseWriter.WriteHeader(c) }

func logRequests(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		h.ServeHTTP(sw, r)
		if r.URL.Path != "/v1/ping" && (sw.code >= 400 || r.Method != http.MethodGet) {
			fmt.Printf("%s %s %s %d\n", r.RemoteAddr, r.Method, r.URL.RequestURI(), sw.code)
		}
	})
}
