package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"time"

	"personal-layer/core/agentdoor"
	"personal-layer/core/agentdoor/adbbridge"
)

const defaultADBListenAddr = "127.0.0.1:15555"

func cmdPhoneADB(client *agentdoor.Client, args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("phone adb", flag.ContinueOnError)
	fs.SetOutput(stderr)
	device := fs.String("device", "", "device name or ID")
	listenAddr := fs.String("listen", defaultADBListenAddr, "loopback listen address (default 127.0.0.1:15555)")
	unsafeBind := fs.Bool("unsafe-bind", false, "allow binding non-loopback address (UNSAFE: ADB bridge has no transport auth)")
	verbose := fs.Bool("v", false, "verbose bridge logs")
	if fs.Parse(args) != nil || fs.NArg() != 0 {
		fmt.Fprintln(stderr, "usage: layer phone adb [--device NAME] [--listen 127.0.0.1:15555] [--unsafe-bind]")
		return exitCode(2)
	}

	ctx, stop := signalContext()
	defer stop()

	return runPhoneADB(ctx, client, phoneADBOptions{
		Device:       *device,
		ListenAddr:   *listenAddr,
		UnsafeBind:   *unsafeBind,
		Verbose:      *verbose,
		PollInterval: 2 * time.Second,
	}, stdout, stderr)
}

type phoneADBOptions struct {
	Device       string
	ListenAddr   string
	UnsafeBind   bool
	Verbose      bool
	PollInterval time.Duration
	OnListening  func(addr string) // optional hook for tests
}

func runPhoneADB(ctx context.Context, client *agentdoor.Client, opts phoneADBOptions, stdout, stderr io.Writer) error {
	if opts.ListenAddr == "" {
		opts.ListenAddr = defaultADBListenAddr
	}
	if err := adbbridge.ValidateListenAddr(opts.ListenAddr, opts.UnsafeBind); err != nil {
		return err
	}
	if opts.UnsafeBind {
		fmt.Fprintf(stderr, "warning: --unsafe-bind enabled; anyone able to reach %s can run adb commands on your phone\n", opts.ListenAddr)
	}

	// Verify target phone is connected and resolve its exact ID/name via ping.
	pingCtx, pingCancel := context.WithTimeout(ctx, 5*time.Second)
	pingStream, err := client.Open(pingCtx, opts.Device, agentdoor.ReqOpenPayload{Op: "ping"})
	if err != nil {
		pingCancel()
		return err
	}
	deviceID := pingStream.DeviceID
	deviceName := pingStream.DeviceName
	helperVer := 0
	for {
		f, rerr := pingStream.ReadFrame()
		if rerr != nil {
			break
		}
		if f.Type == agentdoor.FrameStdout {
			var info struct {
				Version int `json:"version"`
			}
			if json.Unmarshal(f.Payload, &info) == nil {
				helperVer = info.Version
			}
		} else if f.Type == agentdoor.FrameClose {
			var cp agentdoor.ClosePayload
			if json.Unmarshal(f.Payload, &cp) == nil && cp.Error != "" {
				pingStream.Close()
				pingCancel()
				return errors.New(cp.Error)
			}
			break
		}
	}
	_ = pingStream.Close()
	pingCancel()

	if helperVer > 0 && helperVer < 2 {
		fmt.Fprintf(stderr, "note: phone helper is v%d (restart helper in Layer to upgrade to v2 for adb forward / localabstract)\n", helperVer)
	}

	// Pin all subsequent door streams to the exact resolved deviceID.
	opener := &adbbridge.ClientOpener{Client: client, Device: deviceID}

	probeCtx, probeCancel := context.WithTimeout(ctx, 5*time.Second)
	props := adbbridge.ProbeDeviceProps(probeCtx, opener, deviceName)
	probeCancel()

	ln, err := net.Listen("tcp", opts.ListenAddr)
	if err != nil {
		return err
	}
	defer ln.Close()

	actualAddr := ln.Addr().String()
	if opts.OnListening != nil {
		opts.OnListening(actualAddr)
	}
	fmt.Fprintf(stdout, "Listening for adb on %s -> %s; run: adb connect %s\n", actualAddr, deviceName, actualAddr)

	bridgeCtx, bridgeCancel := context.WithCancel(ctx)
	defer bridgeCancel()

	checkNow := make(chan struct{}, 1)
	doorClosed := make(chan struct{}, 1)
	pollInterval := opts.PollInterval
	if pollInterval <= 0 {
		pollInterval = 2 * time.Second
	}

	// Watch the phone's Layer door connection; shut down cleanly if the door closes.
	go func() {
		ticker := time.NewTicker(pollInterval)
		defer ticker.Stop()
		for {
			select {
			case <-bridgeCtx.Done():
				return
			case <-ticker.C:
			case <-checkNow:
			}
			if !isDeviceConnected(client, deviceID) {
				select {
				case doorClosed <- struct{}{}:
				default:
				}
				bridgeCancel()
				return
			}
		}
	}()

	srv := &adbbridge.Server{
		Opener: opener,
		Props:  props,
		OnDoorError: func(err error) {
			select {
			case checkNow <- struct{}{}:
			default:
			}
		},
	}
	if opts.Verbose {
		srv.Logf = func(format string, args ...any) {
			fmt.Fprintf(stderr, "[adb] "+format+"\n", args...)
		}
	}

	serveErr := srv.Serve(bridgeCtx, ln)
	select {
	case <-doorClosed:
		fmt.Fprintf(stderr, "layer phone adb: %s door closed; shutting down\n", deviceName)
		return nil
	default:
	}
	if ctx.Err() != nil {
		return nil
	}
	return serveErr
}

func isDeviceConnected(client *agentdoor.Client, deviceID string) bool {
	devs, err := client.Status()
	if err != nil {
		return false
	}
	for _, d := range devs {
		if d.DeviceID == deviceID {
			return true
		}
	}
	return false
}
