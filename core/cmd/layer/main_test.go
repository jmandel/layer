package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/keyguard/keyguardtest"
)

func runOK(t *testing.T, cmd string, args ...string) string {
	t.Helper()
	var out bytes.Buffer
	if err := run(cmd, args, &out); err != nil {
		t.Fatalf("layer %s %v: %v\n%s", cmd, args, err, out.String())
	}
	return out.String()
}

// woodear as deployed: `layer init` (plaintext), a phone added, the store
// moved to a keyless relay (here a separate directory served over HTTP), the
// key wrapped with a fake security key, and config.server pointing at the relay.
type rig struct {
	fake  *keyguardtest.Fake
	relay string // URL
	phone *core.Device
	pin   string
}

func setup(t *testing.T) *rig {
	h := t.TempDir()
	t.Setenv("LAYER_HOME", h)
	t.Setenv("XDG_RUNTIME_DIR", t.TempDir())
	t.Setenv("LAYER_AGENT", "")
	t.Setenv("LAYER_PRINCIPAL", "")
	fake := keyguardtest.New()
	authenticator = fake
	t.Cleanup(func() { interactive = stdinIsTerminal })

	runOK(t, "init", "--name", "woodear")
	phone, err := core.NewDevice("phone")
	if err != nil {
		t.Fatal(err)
	}
	card, _ := json.Marshal(phone.Card())
	runOK(t, "add", b64url(card))

	relayDir := t.TempDir()
	if err := os.Rename(filepath.Join(h, "store"), filepath.Join(relayDir, "store")); err != nil {
		t.Fatal(err)
	}
	c, _ := loadConfig()
	relay, err := core.OpenRelay(core.DirStore{Root: filepath.Join(relayDir, "store")}, c.Pinned)
	if err != nil {
		t.Fatal(err)
	}
	srv := core.NewServer(relay)
	srv.Owner = c.Self
	hs := httptest.NewServer(srv)
	t.Cleanup(hs.Close)
	c.Server = hs.URL
	if err := saveConfig(c); err != nil {
		t.Fatal(err)
	}

	out := runOK(t, "key", "migrate", "--label", "yk1", "--recovery-code")
	if !strings.Contains(out, "Recovery code") {
		t.Fatalf("no recovery code printed:\n%s", out)
	}
	if exists(filepath.Join(h, "device.key")) || !exists(filepath.Join(h, "device.keyguard")) {
		t.Fatal("migrate left device.key or wrote no vault")
	}
	fake.Plug("yk1")
	runOK(t, "key", "enroll", "--label", "yk2")
	fake.Plug("yk1")
	runOK(t, "key", "enroll", "--label", "yk3")
	if n := strings.Count(runOK(t, "key", "list"), "fido2"); n != 3 {
		t.Fatalf("%d security keys enrolled", n)
	}
	return &rig{fake: fake, relay: hs.URL, phone: phone, pin: c.Pinned}
}

func b64url(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// Every command unlocks for itself (one touch each), works through the
// relay, and the phone sees the result through the relay.
func TestCLIThroughRelay(t *testing.T) {
	r := setup(t)
	for _, k := range []string{"yk1", "yk2", "yk3"} {
		r.fake.Plug(k)
		before := r.fake.Calls
		runOK(t, "set", "test.ping", "woodear", "by="+k)
		if r.fake.Calls != before+1 {
			t.Fatalf("set took %d touches", r.fake.Calls-before)
		}
	}
	if out := runOK(t, "get", "test.ping", "woodear"); !strings.Contains(out, `"yk3"`) {
		t.Fatalf("get: %s", out)
	}
	local := core.DirStore{Root: t.TempDir()}
	peer, err := core.DialPeer(r.phone, r.relay)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := core.Replicate(local, peer); err != nil {
		t.Fatal(err)
	}
	pl, err := core.Open(r.phone, local, r.pin)
	if err != nil {
		t.Fatal(err)
	}
	if got := string(pl.State().Get("test.ping", "woodear")["by"]); got != `"yk3"` {
		t.Fatalf("phone sees %s", got)
	}
	// No enrolled key attached: nothing works.
	r.fake.Plug("someone else's key")
	if err := run("get", []string{"test.ping", "woodear"}, &bytes.Buffer{}); err == nil {
		t.Fatal("read without an enrolled key")
	}
	if out := runOK(t, "card"); len(out) < 100 {
		t.Fatalf("card without unlock: %q", out)
	}
}

func TestAgent(t *testing.T) {
	r := setup(t)
	c, _ := loadConfig()
	c.TouchFor = map[string][]string{"totp.account": {"secret"}}
	saveConfig(c)
	r.fake.Plug("yk2")
	runOK(t, "set", "totp.account", "a1", "issuer=Example", "secret=JBSWY3DP")

	c, _ = loadConfig()
	s, err := openSession(c)
	if err != nil {
		t.Fatal(err)
	}
	dir, _ := os.MkdirTemp("", "la") // socket paths must be short
	t.Cleanup(func() { os.RemoveAll(dir) })
	sock := filepath.Join(dir, "agent.sock")
	a, err := startAgent(s, sock, time.Minute, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("LAYER_AGENT", sock)

	// Through the agent: no touches, even with no key attached.
	r.fake.Plug("none")
	calls := r.fake.Calls
	runOK(t, "set", "test.ping", "woodear", "n=5")
	if out := runOK(t, "get", "test.ping", "woodear"); !strings.Contains(out, "5") || r.fake.Calls != calls {
		t.Fatalf("agent get: %q, %d touches", out, r.fake.Calls-calls)
	}
	// Roster changes never go through the agent.
	card, _ := json.Marshal(r.phone.Card())
	if err := run("add", []string{b64url(card)}, &bytes.Buffer{}); err == nil {
		t.Fatal("add went through without its own unlock")
	}

	// Touch policy: a non-interactive read leaves out the guarded field...
	interactive = func() bool { return false }
	out := runOK(t, "get", "totp.account", "a1")
	if strings.Contains(out, "JBSWY3DP") || !strings.Contains(out, "Example") {
		t.Fatalf("non-interactive guarded read: %s", out)
	}
	// ...an interactive one asks for a touch, then a short cache applies.
	interactive = func() bool { return true }
	r.fake.Plug("yk3")
	calls = r.fake.Calls
	if out := runOK(t, "get", "totp.account", "a1"); !strings.Contains(out, "JBSWY3DP") || r.fake.Calls != calls+1 {
		t.Fatalf("touched read: %s (%d touches)", out, r.fake.Calls-calls)
	}
	runOK(t, "get", "totp.account", "a1")
	if r.fake.Calls != calls+1 {
		t.Fatal("touch not cached")
	}

	// A helper's LAYER_PRINCIPAL reaches the agent: only its grants apply.
	runOK(t, "set", "pass.entry", "e1", "path=example/bank")
	t.Setenv("LAYER_PRINCIPAL", "helper:fetch-logos")
	interactive = func() bool { return false }
	if out := runOK(t, "get", "totp.account", "a1"); strings.Contains(out, "JBSWY3DP") || !strings.Contains(out, "Example") {
		t.Fatalf("helper read through the agent: %s", out)
	}
	if out := runOK(t, "ls", "pass.entry"); out != "" {
		t.Fatalf("helper listed pass.entry through the agent: %q", out)
	}
	runOK(t, "set", "totp.logo", "example", "image=x")
	for _, args := range [][]string{{"set", "totp.account", "a1", "issuer=x"}, {"devices"}, {"get", "pass.entry", "e1"}} {
		if err := run(args[0], args[1:], &bytes.Buffer{}); err == nil || !strings.Contains(err.Error(), "denied") {
			t.Fatalf("helper ran %v through the agent: %v", args, err)
		}
	}
	t.Setenv("LAYER_PRINCIPAL", "")
	interactive = func() bool { return true }

	// Another uid is refused (SO_PEERCRED).
	a.uid = os.Getuid() + 1
	err = run("get", []string{"test.ping", "woodear"}, &bytes.Buffer{})
	if err == nil || !strings.Contains(err.Error(), "not allowed") {
		t.Fatalf("other uid served: %v", err)
	}
	a.uid = os.Getuid()

	runOK(t, "lock")
	<-a.done
	if exists(sock) {
		t.Fatal("socket left after lock")
	}
	if err := run("get", []string{"test.ping", "woodear"}, &bytes.Buffer{}); err == nil {
		t.Fatal("explicit LAYER_AGENT gone, but the command ran anyway")
	}
}

func TestHelpersRunUnlockedOnce(t *testing.T) {
	r := setup(t)
	dir := t.TempDir()
	// The test binary isn't the layer CLI; the helper only checks it was
	// handed a live agent socket (TestAgent covers commands through one).
	script := "#!/bin/sh\ntest -S \"$LAYER_AGENT\" && echo agent-ok\n"
	os.WriteFile(filepath.Join(dir, "probe"), []byte(script), 0o755)
	r.fake.Plug("yk1")
	calls := r.fake.Calls
	out := runOK(t, "helpers", "--dir", dir)
	if !strings.Contains(out, "probe: agent-ok") || r.fake.Calls != calls+1 {
		t.Fatalf("helpers: %q (%d touches)", out, r.fake.Calls-calls)
	}
}
