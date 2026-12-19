package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"personal-layer/core/agentdoor"
)

const phoneUsage = `usage: layer phone <subcommand> [options]

  status [--json]                                  list connected phones and door state
  shell [--device NAME] [--argv] [--no-stdin] CMD  run shell command on phone (streaming)
  install [--device NAME] [-d] [-t] [-g] APK       stream APK into cmd package install -r -S
  push [--device NAME] LOCAL REMOTE                stream local file to phone
  pull [--device NAME] REMOTE LOCAL                stream remote file from phone ('-' for stdout)
  screencap [--device NAME] OUT.PNG                capture PNG screenshot ('-' for stdout)
  adb [--device NAME] [--listen 127.0.0.1:15555]   opt-in local ADB bridge over Remote Agent Door

Environment:
  LAYER_AGENT_DOOR_SOCK   path to layer serve's Unix socket (default /run/layer/agent-door.sock)
`

func agentDoorSockPath() string {
	if p := os.Getenv("LAYER_AGENT_DOOR_SOCK"); p != "" {
		return p
	}
	const systemSock = "/run/layer/agent-door.sock"
	if _, err := os.Stat(systemSock); err == nil {
		return systemSock
	}
	return homeFile("agent-door.sock")
}

func cmdPhone(args []string, out io.Writer) error {
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" || args[0] == "help" {
		fmt.Fprint(os.Stderr, phoneUsage)
		if len(args) == 0 {
			return exitCode(2)
		}
		return nil
	}
	client := &agentdoor.Client{SockPath: agentDoorSockPath()}
	sub, rest := args[0], args[1:]
	switch sub {
	case "status":
		return cmdPhoneStatus(client, rest, out)
	case "shell":
		return cmdPhoneShell(client, rest, out, os.Stderr, os.Stdin)
	case "install":
		return cmdPhoneInstall(client, rest, out, os.Stderr)
	case "push":
		return cmdPhonePush(client, rest, out)
	case "pull":
		return cmdPhonePull(client, rest, out)
	case "screencap":
		return cmdPhoneScreencap(client, rest, out)
	case "adb":
		return cmdPhoneADB(client, rest, out, os.Stderr)
	default:
		fmt.Fprintf(os.Stderr, "layer phone: unknown subcommand %q\n%s", sub, phoneUsage)
		return exitCode(2)
	}
}

func cmdPhoneStatus(client *agentdoor.Client, args []string, out io.Writer) error {
	fs := flag.NewFlagSet("phone status", flag.ContinueOnError)
	asJSON := fs.Bool("json", false, "output JSON")
	if fs.Parse(args) != nil {
		return exitCode(2)
	}
	devs, err := client.StatusProbed()
	if err != nil {
		return err
	}
	if *asJSON {
		if devs == nil {
			devs = []agentdoor.DeviceInfo{}
		}
		b, _ := json.MarshalIndent(devs, "", "  ")
		fmt.Fprintln(out, string(b))
		return nil
	}
	if len(devs) == 0 {
		fmt.Fprintln(out, "no phones connected (turn on Remote Agent Access in Layer)")
		return nil
	}
	now := time.Now()
	for _, d := range devs {
		helper := "helper-ready"
		if !d.HelperReady {
			helper = "helper-stopped"
		}
		expiry := "until stopped"
		if d.ExpiresAtMs > 0 {
			rem := time.Until(time.UnixMilli(d.ExpiresAtMs)).Round(time.Second)
			if rem < 0 {
				rem = 0
			}
			expiry = fmt.Sprintf("%s left", rem)
		}
		up := now.Sub(time.UnixMilli(d.ConnectedAtMs)).Round(time.Second)
		if up < 0 {
			up = 0
		}
		fmt.Fprintf(out, "%-18s  %s  %-14s  door: ON (%s)  up %s  %s\n",
			d.DeviceName, d.DeviceID, helper, expiry, up, d.RemoteAddr)
	}
	return nil
}

func signalContext() (context.Context, context.CancelFunc) {
	return signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
}

func isTTY(f *os.File) bool {
	if f == nil {
		return false
	}
	st, err := f.Stat()
	if err != nil {
		return false
	}
	return (st.Mode() & os.ModeCharDevice) != 0
}

func cmdPhoneShell(client *agentdoor.Client, args []string, stdout, stderr io.Writer, stdin *os.File) error {
	fs := flag.NewFlagSet("phone shell", flag.ContinueOnError)
	device := fs.String("device", "", "device name or ID")
	argvMode := fs.Bool("argv", false, "pass args directly to execve instead of sh -c")
	noStdin := fs.Bool("no-stdin", false, "do not forward stdin")
	forceStdin := fs.Bool("stdin", false, "forward stdin even when attached to a terminal")
	if fs.Parse(args) != nil {
		return exitCode(2)
	}
	cmdArgs := fs.Args()
	if len(cmdArgs) == 0 {
		fmt.Fprintln(stderr, "layer phone shell: missing command")
		return exitCode(2)
	}

	req := agentdoor.ReqOpenPayload{Op: "exec"}
	if *argvMode {
		req.Argv = cmdArgs
	} else {
		req.Command = strings.Join(cmdArgs, " ")
	}

	ctx, stop := signalContext()
	defer stop()

	st, err := client.Open(ctx, *device, req)
	if err != nil {
		return err
	}
	defer st.Close()

	forwardStdin := !*noStdin && stdin != nil && (*forceStdin || !isTTY(stdin))
	if forwardStdin {
		go func() {
			buf := make([]byte, agentdoor.StreamChunkSize)
			for {
				n, rerr := stdin.Read(buf)
				if n > 0 {
					if werr := st.WriteStdin(buf[:n]); werr != nil {
						return
					}
				}
				if rerr != nil {
					_ = st.CloseStdin()
					return
				}
			}
		}()
	} else {
		_ = st.CloseStdin()
	}

	cp, err := st.PumpOutput(stdout, stderr)
	if err != nil {
		if ctx.Err() != nil {
			return exitCode(130)
		}
		return err
	}
	if cp.Error != "" {
		fmt.Fprintln(stderr, "layer phone:", cp.Error)
	}
	if cp.Exit != 0 {
		return exitCode(cp.Exit)
	}
	return nil
}

func cmdPhoneInstall(client *agentdoor.Client, args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("phone install", flag.ContinueOnError)
	device := fs.String("device", "", "device name or ID")
	downgrade := fs.Bool("d", false, "allow version code downgrade (-d)")
	testOnly := fs.Bool("t", false, "allow test packages (-t)")
	grant := fs.Bool("g", false, "grant all runtime permissions (-g)")
	replace := fs.Bool("r", true, "replace existing application (-r)")
	if fs.Parse(args) != nil || fs.NArg() != 1 {
		fmt.Fprintln(stderr, "usage: layer phone install [--device NAME] [-r] [-d] [-t] [-g] APK")
		return exitCode(2)
	}
	apkPath := fs.Arg(0)
	f, err := os.Open(apkPath)
	if err != nil {
		return err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return err
	}
	if fi.IsDir() || fi.Size() <= 0 {
		return fmt.Errorf("invalid apk file: %s", apkPath)
	}

	var pmArgs []string
	if *replace {
		pmArgs = append(pmArgs, "-r")
	}
	if *downgrade {
		pmArgs = append(pmArgs, "-d")
	}
	if *testOnly {
		pmArgs = append(pmArgs, "-t")
	}
	if *grant {
		pmArgs = append(pmArgs, "-g")
	}

	ctx, stop := signalContext()
	defer stop()

	st, err := client.Open(ctx, *device, agentdoor.ReqOpenPayload{
		Op:   "install",
		Size: fi.Size(),
		Args: pmArgs,
	})
	if err != nil {
		return err
	}
	defer st.Close()

	// Stream APK in background while concurrently reading installer output so
	// large packages never deadlock on full socket buffers.
	uploadErr := make(chan error, 1)
	go func() {
		var sent int64
		lastPct := -1
		buf := make([]byte, agentdoor.StreamChunkSize)
		for {
			n, rerr := f.Read(buf)
			if n > 0 {
				if werr := st.WriteStdin(buf[:n]); werr != nil {
					uploadErr <- werr
					return
				}
				sent += int64(n)
				pct := int(sent * 100 / fi.Size())
				if pct >= lastPct+10 || sent == fi.Size() {
					lastPct = pct
					fmt.Fprintf(stderr, "streaming %s (%.1f MB): %d%%\n", filepath.Base(apkPath), float64(fi.Size())/(1024*1024), pct)
				}
			}
			if rerr == io.EOF {
				uploadErr <- st.CloseStdin()
				return
			}
			if rerr != nil {
				uploadErr <- rerr
				return
			}
		}
	}()

	cp, err := st.PumpOutput(stdout, stderr)
	if uerr := <-uploadErr; uerr != nil && err == nil && cp.Exit == 0 {
		return uerr
	}
	if err != nil {
		return err
	}
	if cp.Error != "" {
		fmt.Fprintln(stderr, "layer phone:", cp.Error)
	}
	if cp.Exit != 0 {
		return exitCode(cp.Exit)
	}
	return nil
}

func cmdPhonePush(client *agentdoor.Client, args []string, out io.Writer) error {
	fs := flag.NewFlagSet("phone push", flag.ContinueOnError)
	device := fs.String("device", "", "device name or ID")
	if fs.Parse(args) != nil || fs.NArg() != 2 {
		fmt.Fprintln(os.Stderr, "usage: layer phone push [--device NAME] LOCAL REMOTE")
		return exitCode(2)
	}
	localPath, remotePath := fs.Arg(0), fs.Arg(1)
	f, err := os.Open(localPath)
	if err != nil {
		return err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return err
	}
	if fi.IsDir() {
		return fmt.Errorf("%s is a directory", localPath)
	}

	ctx, stop := signalContext()
	defer stop()

	st, err := client.Open(ctx, *device, agentdoor.ReqOpenPayload{
		Op:   "push",
		Path: remotePath,
		Mode: uint32(fi.Mode().Perm()),
	})
	if err != nil {
		return err
	}
	defer st.Close()

	var sent int64
	uploadErr := make(chan error, 1)
	go func() {
		buf := make([]byte, agentdoor.StreamChunkSize)
		for {
			n, rerr := f.Read(buf)
			if n > 0 {
				if werr := st.WriteStdin(buf[:n]); werr != nil {
					uploadErr <- werr
					return
				}
				sent += int64(n)
			}
			if rerr == io.EOF {
				uploadErr <- st.CloseStdin()
				return
			}
			if rerr != nil {
				uploadErr <- rerr
				return
			}
		}
	}()

	cp, err := st.PumpOutput(io.Discard, os.Stderr)
	if uerr := <-uploadErr; uerr != nil && err == nil && cp.Exit == 0 {
		return uerr
	}
	if err != nil {
		return err
	}
	if cp.Error != "" {
		return errors.New(cp.Error)
	}
	if cp.Exit != 0 {
		return exitCode(cp.Exit)
	}
	fmt.Fprintf(out, "pushed %s -> %s (%d bytes)\n", localPath, remotePath, sent)
	return nil
}

func cmdPhonePull(client *agentdoor.Client, args []string, out io.Writer) error {
	fs := flag.NewFlagSet("phone pull", flag.ContinueOnError)
	device := fs.String("device", "", "device name or ID")
	if fs.Parse(args) != nil || fs.NArg() != 2 {
		fmt.Fprintln(os.Stderr, "usage: layer phone pull [--device NAME] REMOTE LOCAL")
		return exitCode(2)
	}
	remotePath, localPath := fs.Arg(0), fs.Arg(1)

	ctx, stop := signalContext()
	defer stop()

	st, err := client.Open(ctx, *device, agentdoor.ReqOpenPayload{
		Op:   "pull",
		Path: remotePath,
	})
	if err != nil {
		return err
	}
	defer st.Close()
	_ = st.CloseStdin()

	if localPath == "-" {
		cp, err := st.PumpOutput(out, os.Stderr)
		if err != nil {
			return err
		}
		if cp.Error != "" {
			return errors.New(cp.Error)
		}
		if cp.Exit != 0 {
			return exitCode(cp.Exit)
		}
		return nil
	}

	if err := os.MkdirAll(filepath.Dir(localPath), 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(localPath), ".layer-pull-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		tmp.Close()
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()

	cw := &countWriter{w: tmp}
	cp, err := st.PumpOutput(cw, os.Stderr)
	if err != nil {
		return err
	}
	if cp.Error != "" {
		return errors.New(cp.Error)
	}
	if cp.Exit != 0 {
		return exitCode(cp.Exit)
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, localPath); err != nil {
		return err
	}
	cleanup = false
	fmt.Fprintf(out, "pulled %s -> %s (%d bytes)\n", remotePath, localPath, cw.n)
	return nil
}

var pngMagic = []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}

func cmdPhoneScreencap(client *agentdoor.Client, args []string, out io.Writer) error {
	fs := flag.NewFlagSet("phone screencap", flag.ContinueOnError)
	device := fs.String("device", "", "device name or ID")
	if fs.Parse(args) != nil || fs.NArg() != 1 {
		fmt.Fprintln(os.Stderr, "usage: layer phone screencap [--device NAME] OUT.PNG")
		return exitCode(2)
	}
	outPath := fs.Arg(0)

	ctx, stop := signalContext()
	defer stop()

	st, err := client.Open(ctx, *device, agentdoor.ReqOpenPayload{
		Op:   "exec",
		Argv: []string{"screencap", "-p"},
	})
	if err != nil {
		return err
	}
	defer st.Close()
	_ = st.CloseStdin()

	var buf bytes.Buffer
	cp, err := st.PumpOutput(&buf, os.Stderr)
	if err != nil {
		return err
	}
	if cp.Error != "" {
		return errors.New(cp.Error)
	}
	if cp.Exit != 0 {
		return exitCode(cp.Exit)
	}
	data := buf.Bytes()
	if !bytes.HasPrefix(data, pngMagic) {
		return fmt.Errorf("screencap did not return a PNG (%d bytes)", len(data))
	}
	if outPath == "-" {
		_, err := out.Write(data)
		return err
	}
	if err := os.MkdirAll(filepath.Dir(outPath), 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(outPath), ".layer-cap-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	if err := os.Rename(tmpName, outPath); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	fmt.Fprintf(out, "saved screenshot to %s (%d bytes)\n", outPath, len(data))
	return nil
}

type countWriter struct {
	w io.Writer
	n int64
}

func (c *countWriter) Write(p []byte) (int, error) {
	n, err := c.w.Write(p)
	c.n += int64(n)
	return n, err
}
