package main

import (
	"bytes"
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// cmdHelpers runs every executable in the helpers directory once (DESIGN.md
// "Helpers on woodear"). They need the key, so this unlocks once (or uses a
// running unlock agent) and serves them through a private agent socket for
// the length of the run; their stdin is not a terminal, so reads under the
// touch policy come back without the guarded fields. Each helper runs as
// principal helper:<name> (core/access).
//
// With --if-unlocked (the layer-helpers user units, after phone uploads and
// hourly) it runs only through a running `layer unlock` agent and otherwise
// does nothing: a unit can't type a PIN or touch a key.
func cmdHelpers(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("helpers", flag.ContinueOnError)
	dir := fs.String("dir", "", "helpers directory (default: config helpers_dir)")
	ifUnlocked := fs.Bool("if-unlocked", false, "run only if an unlock agent is running; never ask for the key")
	if fs.Parse(args) != nil || fs.NArg() != 0 {
		return errUsage
	}
	c, err := loadConfig()
	if err != nil {
		return err
	}
	if *dir == "" {
		*dir = c.HelpersDir
	}
	if *dir == "" {
		return errors.New("no helpers directory: pass --dir or set helpers_dir in config.json")
	}
	if path, _ := agentPath(); path != "" {
		if _, err := call(path, agentRequest{Args: []string{"_status"}}); err == nil {
			return runHelpers(*dir, path, out)
		}
	}
	if *ifUnlocked {
		fmt.Fprintln(out, "locked: helpers skipped (they run after 'layer unlock', or with 'layer helpers')")
		return nil
	}
	s, err := openSession(c)
	if err != nil {
		return err
	}
	base := os.Getenv("XDG_RUNTIME_DIR")
	if len(base) > 60 { // a Unix socket path must fit in 108 bytes
		base = ""
	}
	tmp, err := os.MkdirTemp(base, "layer-helpers-")
	if err != nil {
		s.close()
		return err
	}
	defer os.RemoveAll(tmp)
	a, err := startAgent(s, filepath.Join(tmp, "agent.sock"), time.Hour, nil)
	if err != nil {
		s.close()
		return err
	}
	defer a.stop()
	return runHelpers(*dir, a.path, out)
}

func runHelpers(dir, agent string, out io.Writer) error {
	ents, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	failed := 0
	for _, e := range ents {
		h := filepath.Join(dir, e.Name())
		fi, err := os.Stat(h)
		if err != nil || !fi.Mode().IsRegular() || fi.Mode()&0o111 == 0 {
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
		cmd := exec.CommandContext(ctx, h)
		// Each helper is its own principal (core/access): only its namespaces
		// and the grants in $LAYER_HOME/access.json.
		cmd.Env = append(os.Environ(), "LAYER_AGENT="+agent, "LAYER_PRINCIPAL=helper:"+e.Name())
		var buf bytes.Buffer
		cmd.Stdout, cmd.Stderr = &buf, &buf
		err = cmd.Run()
		cancel()
		for _, line := range strings.Split(strings.TrimRight(buf.String(), "\n"), "\n") {
			if line != "" {
				fmt.Fprintf(out, "%s: %s\n", e.Name(), line)
			}
		}
		if err != nil {
			fmt.Fprintf(out, "%s: failed (%v)\n", e.Name(), err)
			failed++
		}
	}
	if failed > 0 {
		return fmt.Errorf("%d helper(s) failed", failed)
	}
	return nil
}
