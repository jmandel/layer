package main

import (
	"bytes"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core/codes"
	"personal-layer/core/pass"
)

// TestMain lets a test run the real `layer unlock`: it starts os.Executable()
// (this test binary) as `layer agent`, which then runs main.
func TestMain(m *testing.M) {
	if os.Getenv("LAYER_TEST_MAIN") == "1" {
		main()
		os.Exit(0)
	}
	os.Exit(m.Run())
}

// joinVaults gives woodear (rig) access to a Codes vault with one account
// (Example/me) and a Pass vault with one entry (example/bank), its
// identities sealed in device.keyguard, as TestVaultsWithKeyguard does.
func joinVaults(t *testing.T, r *rig) (*phoneSide, []byte) {
	t.Helper()
	phone := r.phoneSide(t)
	pr := layerRecords{phone.l}
	ckey, err := codes.Spec.CreateVault(pr, newPhoneIdentity(t))
	if err != nil {
		t.Fatal(err)
	}
	sealed, _ := codes.Spec.Seal(ckey, "a1", []byte("JBSWY3DPEHPK3PXP"))
	phone.l.Set(codes.Accounts, "a1", map[string]json.RawMessage{"issuer": json.RawMessage(`"Example"`), "label": json.RawMessage(`"me"`), "sealed": jsonString(sealed), "secret": json.RawMessage(`""`)})
	pkey, err := pass.Spec.CreateVault(pr, newPhoneIdentity(t))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pass.Put(pr, pkey, "example/bank", "", "pw-bank\n"); err != nil {
		t.Fatal(err)
	}
	phone.sync()
	r.fake.Plug("yk1")
	runOK(t, "codes", "request", "--name", "woodear")
	runOK(t, "pass", "request", "--name", "woodear")
	phone.approve(codes.Spec, ckey)
	phone.approve(pass.Spec, pkey)
	return phone, ckey
}

// windowRig runs the real `layer unlock` (this binary as the agent) on a
// short socket path, with the client's stderr, stdin and clipboard captured.
type windowRig struct {
	*rig
	sock   string
	stderr *bytes.Buffer
	clip   string
}

func newWindowRig(t *testing.T) (*windowRig, *phoneSide, []byte) {
	r := setup(t)
	phone, ckey := joinVaults(t, r)
	dir, err := os.MkdirTemp("", "lw") // socket paths must be short
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("XDG_RUNTIME_DIR", dir)
	t.Setenv("LAYER_TEST_MAIN", "1")
	w := &windowRig{rig: r, sock: filepath.Join(dir, "layer", "agent.sock"), stderr: &bytes.Buffer{}}
	errOut = w.stderr
	clipboard = func(v string) error { w.clip = v; return nil }
	t.Cleanup(func() {
		run("lock", nil, io.Discard)
		w.waitLocked(t)
		errOut, clipboard, cliStdin = os.Stderr, copyToClipboard, os.Stdin
		os.RemoveAll(dir)
	})
	return w, phone, ckey
}

// waitLocked waits for the agent process to remove its socket.
func (w *windowRig) waitLocked(t *testing.T) {
	t.Helper()
	for end := time.Now().Add(5 * time.Second); exists(w.sock); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("unlock agent still running")
		}
	}
}

// touches runs f and returns how many assertions it took.
func (w *windowRig) touches(f func()) int {
	before := w.fake.Calls
	f()
	return w.fake.Calls - before
}

func windowLines(s string) int { return strings.Count(s, "unlock window") }

// Without --vaults the window leaves pass, codes and trash asking for their
// own PIN + touch, as before.
func TestUnlockWithoutVaults(t *testing.T) {
	w, _, _ := newWindowRig(t)
	w.fake.Plug("yk2")
	var out string
	if n := w.touches(func() { out = runOK(t, "unlock", "--for", "1m") }); n != 1 || strings.Contains(out, "vaults") {
		t.Fatalf("unlock: %q (%d touches)", out, n)
	}
	if out := runOK(t, "status"); !strings.Contains(out, "unlocked until") || !strings.Contains(out, "vaults closed") {
		t.Fatalf("status: %q", out)
	}
	if n := w.touches(func() { out = runOK(t, "codes", "otp", "Example") }); n != 1 || !codeLine.MatchString(out) {
		t.Fatalf("codes otp in a plain window: %q (%d touches)", out, n)
	}
	if n := w.touches(func() { out = runOK(t, "pass", "show", "example/bank") }); n != 1 || out != "pw-bank\n" {
		t.Fatalf("pass show in a plain window: %q (%d touches)", out, n)
	}
	if windowLines(w.stderr.String()) != 0 {
		t.Fatalf("plain window claimed a vault command: %q", w.stderr.String())
	}
	if err := run("unlock", []string{"--vaults"}, io.Discard); err == nil || !strings.Contains(err.Error(), "layer lock") {
		t.Fatalf("--vaults over a plain window: %v", err)
	}
	// Record commands still go through it.
	if n := w.touches(func() { runOK(t, "set", "test.ping", "woodear", "n=1") }); n != 0 {
		t.Fatalf("set in the window took %d touches", n)
	}
	if out := runOK(t, "lock"); out != "locked\n" {
		t.Fatalf("lock: %q", out)
	}
}

// With --vaults one PIN + touch opens the device key and both vault
// identities; vault commands then need none, each says it went through the
// window, helpers are refused, and lock ends it.
func TestVaultWindow(t *testing.T) {
	w, phone, _ := newWindowRig(t)
	w.fake.Plug("yk2")
	var out string
	if n := w.touches(func() { out = runOK(t, "unlock", "--for", "1m", "--vaults") }); n != 1 {
		t.Fatalf("unlock --vaults took %d touches", n)
	}
	if !strings.Contains(out, "unlocked for 1m0s") || !strings.Contains(out, "vaults open until") || !strings.Contains(out, "(codes, pass)") {
		t.Fatalf("unlock --vaults: %q", out)
	}
	if out := runOK(t, "status"); !strings.Contains(out, "vaults open until") || !strings.Contains(out, "(codes, pass)") {
		t.Fatalf("status: %q", out)
	}

	// No key attached from here: any further assertion would fail.
	w.fake.Plug("none")
	calls := w.fake.Calls
	step := func(want string, cmd string, args ...string) string {
		t.Helper()
		w.stderr.Reset()
		out := runOK(t, cmd, args...)
		if n := windowLines(w.stderr.String()); n != 1 || !strings.Contains(w.stderr.String(), want) {
			t.Fatalf("layer %s %v: stderr %q (want one line with %q)", cmd, args, w.stderr.String(), want)
		}
		return out
	}
	opened := "vault opened via unlock window (until "
	if out := step(opened, "codes", "otp", "Example"); !codeLine.MatchString(out) {
		t.Fatalf("codes otp: %q", out)
	}
	if out := step(opened, "pass", "show", "example/bank"); out != "pw-bank\n" {
		t.Fatalf("pass show: %q", out)
	}
	if out := step("vault not opened", "pass", "ls", "--flat"); out != "example/bank\n" {
		t.Fatalf("pass ls: %q", out)
	}
	step(opened, "pass", "show", "-c", "example/bank")
	if w.clip != "pw-bank" {
		t.Fatalf("clipboard: %q", w.clip)
	}
	cliStdin = strings.NewReader("pw-new\nlogin: me\n")
	step(opened, "pass", "insert", "-m", "example/new")
	if out := step(opened, "pass", "show", "example/new"); out != "pw-new\nlogin: me\n" {
		t.Fatalf("inserted entry: %q", out)
	}
	cliStdin = strings.NewReader("pw-two\n")
	step(opened, "pass", "insert", "example/two")
	if out := step(opened, "pass", "show", "example/two"); out != "pw-two\n" {
		t.Fatalf("inserted line: %q", out)
	}
	if out := step("vault not opened", "trash", "pass.entry"); !strings.HasPrefix(out, "[") {
		t.Fatalf("trash: %q", out)
	}
	if out := step("vault not opened", "codes", "request"); !strings.Contains(out, "already has access") {
		t.Fatalf("codes request: %q", out)
	}

	// approve asks y/N here, then runs with the answer.
	fold := newPhoneIdentity(t)
	fold.ID, fold.Name = "fold1", "Fold"
	codes.Spec.Join(layerRecords{phone.l}, fold)
	phone.sync()
	cliStdin = strings.NewReader("n\n")
	if out := step("vault not opened", "codes", "approve", "Fold"); strings.Count(out, "Allow Fold") != 1 || !strings.Contains(out, "[y/N] not allowed") {
		t.Fatalf("declined approve: %q", out)
	}
	cliStdin = strings.NewReader("y\n")
	if out := step(opened, "codes", "approve", "Fold"); strings.Count(out, "Allow Fold") != 1 || !strings.Contains(out, "allowed Fold") {
		t.Fatalf("approve: %q", out)
	}
	phone.sync()
	if !hasWrap(codes.Spec.LoadWraps(layerRecords{phone.l}), "fold1") {
		t.Fatal("approval through the window didn't reach the phone")
	}
	if w.fake.Calls != calls {
		t.Fatalf("vault commands in the window took %d touches", w.fake.Calls-calls)
	}

	// Helpers never get vault access through the window: the client refuses...
	t.Setenv("LAYER_PRINCIPAL", "helper:fetch-logos")
	for _, args := range [][]string{{"pass", "show", "example/bank"}, {"codes", "otp", "Example"}, {"trash", "pass.entry"}, {"pass", "ls"}} {
		var buf bytes.Buffer
		err := run(args[0], args[1:], &buf)
		if err == nil || !strings.Contains(err.Error(), "denied") || buf.Len() != 0 {
			t.Fatalf("helper ran %v: %v %q", args, err, buf.String())
		}
	}
	t.Setenv("LAYER_PRINCIPAL", "")
	// ...and so does the agent, asked directly.
	for _, args := range [][]string{{"pass", "show", "example/bank"}, {"codes", "otp", "Example"}, {"trash", "pass.entry"}} {
		resp, err := call(w.sock, agentRequest{Args: args, Principal: "helper:fetch-logos"})
		if err != nil || resp.Fallback || resp.Out != "" || !strings.Contains(resp.Err, "denied") {
			t.Fatalf("agent served helper %v: %+v %v", args, resp, err)
		}
	}
	if w.fake.Calls != calls {
		t.Fatal("a refused helper caused an assertion")
	}

	// lock ends it: vault commands ask again.
	if out := runOK(t, "lock"); out != "locked; vaults closed\n" {
		t.Fatalf("lock: %q", out)
	}
	w.waitLocked(t)
	if out := runOK(t, "status"); !strings.HasPrefix(out, "locked:") {
		t.Fatalf("status after lock: %q", out)
	}
	w.fake.Plug("yk3")
	w.stderr.Reset()
	if n := w.touches(func() { out = runOK(t, "codes", "otp", "Example") }); n != 1 || !codeLine.MatchString(out) {
		t.Fatalf("codes otp after lock: %q (%d touches)", out, n)
	}
	if windowLines(w.stderr.String()) != 0 {
		t.Fatalf("locked command claimed the window: %q", w.stderr.String())
	}
}

// The window ends at its time: vault commands ask again.
func TestVaultWindowExpires(t *testing.T) {
	w, _, _ := newWindowRig(t)
	w.fake.Plug("yk2")
	runOK(t, "unlock", "--for", "2s", "--vaults")
	w.fake.Plug("none")
	if n := w.touches(func() { runOK(t, "codes", "otp", "Example") }); n != 0 {
		t.Fatalf("codes otp in the window took %d touches", n)
	}
	w.waitLocked(t)
	w.fake.Plug("yk2")
	if n := w.touches(func() { runOK(t, "codes", "otp", "Example") }); n != 1 {
		t.Fatalf("codes otp after expiry took %d touches", n)
	}
}

// The agent wipes the identities it holds at expiry and on lock.
func TestVaultWindowWipes(t *testing.T) {
	r := setup(t)
	joinVaults(t, r)
	for _, end := range []string{"expiry", "lock"} {
		c, _ := loadConfig()
		r.fake.Plug("yk1")
		s, err := openSession(c)
		if err != nil {
			t.Fatal(err)
		}
		ids, err := s.vaultIdentities()
		if err != nil || len(ids) != 2 {
			t.Fatalf("vault identities: %d, %v", len(ids), err)
		}
		held := [][]byte{ids["codes"], ids["pass"]}
		dir, _ := os.MkdirTemp("", "lw")
		sock := filepath.Join(dir, "agent.sock")
		d := time.Minute
		if end == "expiry" {
			d = time.Second
		}
		a, err := startAgent(s, sock, d, ids)
		if err != nil {
			t.Fatal(err)
		}
		t.Setenv("LAYER_AGENT", sock)
		r.fake.Plug("none")
		if out := runOK(t, "pass", "show", "example/bank"); out != "pw-bank\n" {
			t.Fatalf("pass show: %q", out)
		}
		if end == "lock" {
			runOK(t, "lock")
		}
		select {
		case <-a.done:
		case <-time.After(5 * time.Second):
			t.Fatalf("agent didn't stop at %s", end)
		}
		for _, b := range held {
			if len(b) == 0 || !bytes.Equal(b, make([]byte, len(b))) {
				t.Fatalf("identity not wiped at %s", end)
			}
		}
		if a.vaults != nil || exists(sock) {
			t.Fatalf("agent kept its vaults or socket after %s", end)
		}
		if resp := a.doVault(agentRequest{Args: []string{"pass", "show", "example/bank"}}); !resp.Fallback {
			t.Fatalf("stopped agent served a vault command: %+v", resp)
		}
		os.RemoveAll(dir)
	}
}

// Keys reach the agent framed on its stdin.
func TestFrameKeys(t *testing.T) {
	in := map[string][]byte{"device": {0, 1, '\n', 2}, "pass": []byte("AGE-SECRET-KEY-1X\n"), "codes": {}}
	got, err := unframeKeys(frameKeys(in))
	if err != nil || len(got) != 3 {
		t.Fatalf("%v %v", got, err)
	}
	for k, v := range in {
		if !bytes.Equal(got[k], v) {
			t.Fatalf("%s: %q, want %q", k, got[k], v)
		}
	}
	if _, err := unframeKeys([]byte("device 99\nab")); err == nil {
		t.Fatal("short frame accepted")
	}
}
