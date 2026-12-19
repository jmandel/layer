package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/agentdoor"
)

func TestPhoneCLIEndToEnd(t *testing.T) {
	woodear, err := core.NewDevice("woodear")
	if err != nil {
		t.Fatal(err)
	}
	phone, err := core.NewDevice("fold")
	if err != nil {
		t.Fatal(err)
	}
	store := core.DirStore{Root: t.TempDir()}
	w, err := core.Create(woodear, store)
	if err != nil {
		t.Fatal(err)
	}
	if err := w.AddDevice(phone.Card()); err != nil {
		t.Fatal(err)
	}
	relay, err := core.OpenRelay(store, woodear.ID())
	if err != nil {
		t.Fatal(err)
	}
	srv := core.NewServer(relay)
	hub := agentdoor.NewHub()
	srv.AgentTunnel = hub

	// Wrap with the exact serve.go middleware chain (logRequests + markReceived)
	// to prove statusWriter.Hijack/Unwrap works end-to-end!
	var reqLog bytes.Buffer
	stamp := filepath.Join(t.TempDir(), "received")
	hs := httptest.NewServer(logRequests(markReceived(srv, stamp, woodear.ID()), &reqLog))
	defer hs.Close()

	sockPath := filepath.Join(t.TempDir(), "agent-door.sock")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go hub.ServeUnix(ctx, sockPath, nil)
	for i := 0; i < 50; i++ {
		if _, err := os.Stat(sockPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Setenv("LAYER_AGENT_DOOR_SOCK", sockPath)

	// Connect fake phone through logRequests + markReceived -> core.Server -> Hub!
	u, _ := url.Parse(hs.URL)
	conn, err := net.Dial("tcp", u.Host)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	when := strconv.FormatInt(time.Now().UnixMilli(), 10)
	target := "/v1/agent-tunnel?nonce=cli-e2e"
	sig, err := phone.SignHTTP(http.MethodPost, target, when, nil)
	if err != nil {
		t.Fatal(err)
	}
	fmt.Fprintf(conn, "POST %s HTTP/1.1\r\nHost: %s\r\nConnection: Upgrade\r\nUpgrade: %s\r\nX-Layer-Device: %s\r\nX-Layer-Time: %s\r\nX-Layer-Sig: %s\r\nContent-Length: 0\r\n\r\n",
		target, u.Host, agentdoor.UpgradeProtocol, phone.ID(), when, base64.StdEncoding.EncodeToString(sig))
	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodPost})
	if err != nil || resp.StatusCode != http.StatusSwitchingProtocols {
		t.Fatalf("upgrade through middleware failed: err=%v resp=%v", err, resp)
	}
	hello, _ := json.Marshal(agentdoor.HelloPayload{
		Version:     1,
		HelperReady: true,
		ExpiresAtMs: time.Now().Add(30 * time.Minute).UnixMilli(),
	})
	if err := agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameHello, Payload: hello}); err != nil {
		t.Fatal(err)
	}

	fakePNG := append(append([]byte(nil), pngMagic...), []byte("fake-png-body")...)
	files := map[string][]byte{}
	go func() {
		stdins := map[uint32]*bytes.Buffer{}
		reqs := map[uint32]agentdoor.ReqOpenPayload{}
		for {
			f, err := agentdoor.ReadFrame(br)
			if err != nil {
				return
			}
			switch f.Type {
			case agentdoor.FramePing:
				agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FramePong, StreamID: 0, Payload: f.Payload})
			case agentdoor.FrameReqOpen:
				var r agentdoor.ReqOpenPayload
				json.Unmarshal(f.Payload, &r)
				reqs[f.StreamID] = r
				stdins[f.StreamID] = &bytes.Buffer{}
			case agentdoor.FrameStdin:
				if b := stdins[f.StreamID]; b != nil {
					b.Write(f.Payload)
				}
			case agentdoor.FrameStdinEOF:
				r := reqs[f.StreamID]
				in := stdins[f.StreamID].Bytes()
				closeOK := func() {
					b, _ := json.Marshal(agentdoor.ClosePayload{Exit: 0})
					agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameClose, StreamID: f.StreamID, Payload: b})
				}
				switch r.Op {
				case "exec":
					if len(r.Argv) == 2 && r.Argv[0] == "screencap" {
						agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: f.StreamID, Payload: fakePNG})
					} else {
						agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: f.StreamID, Payload: []byte("ran:" + r.Command + "\n")})
					}
					closeOK()
				case "install":
					agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: f.StreamID, Payload: []byte("Success\n")})
					closeOK()
				case "push":
					files[r.Path] = append([]byte(nil), in...)
					closeOK()
				case "pull":
					agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: f.StreamID, Payload: files[r.Path]})
					closeOK()
				}
			}
		}
	}()

	// Wait for session to register.
	var out bytes.Buffer
	for i := 0; i < 40; i++ {
		out.Reset()
		if err := run("phone", []string{"status"}, &out); err == nil && strings.Contains(out.String(), "fold") {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if !strings.Contains(out.String(), "fold") || !strings.Contains(out.String(), "helper-ready") {
		t.Fatalf("unexpected status output: %q", out.String())
	}

	// `layer phone shell`
	out.Reset()
	if err := run("phone", []string{"shell", "--no-stdin", "getprop", "ro.product.model"}, &out); err != nil {
		t.Fatal(err)
	}
	if out.String() != "ran:getprop ro.product.model\n" {
		t.Fatalf("unexpected shell out: %q", out.String())
	}

	// `layer phone install`
	apk := filepath.Join(t.TempDir(), "test.apk")
	os.WriteFile(apk, []byte("PK\x03\x04dummy-apk-bytes"), 0o644)
	out.Reset()
	if err := run("phone", []string{"install", apk}, &out); err != nil {
		t.Fatal(err)
	}
	if out.String() != "Success\n" {
		t.Fatalf("unexpected install out: %q", out.String())
	}

	// `layer phone push` & `pull`
	src := filepath.Join(t.TempDir(), "in.txt")
	dst := filepath.Join(t.TempDir(), "out.txt")
	os.WriteFile(src, []byte("hello-fold"), 0o644)
	out.Reset()
	if err := run("phone", []string{"push", src, "/data/local/tmp/in.txt"}, &out); err != nil {
		t.Fatal(err)
	}
	out.Reset()
	if err := run("phone", []string{"pull", "/data/local/tmp/in.txt", dst}, &out); err != nil {
		t.Fatal(err)
	}
	got, _ := os.ReadFile(dst)
	if string(got) != "hello-fold" {
		t.Fatalf("pull mismatch: %q", string(got))
	}

	// `layer phone screencap`
	pngOut := filepath.Join(t.TempDir(), "screen.png")
	out.Reset()
	if err := run("phone", []string{"screencap", pngOut}, &out); err != nil {
		t.Fatal(err)
	}
	gotPNG, _ := os.ReadFile(pngOut)
	if !bytes.Equal(gotPNG, fakePNG) {
		t.Fatalf("screencap mismatch: len=%d", len(gotPNG))
	}

	// Verify `layer phone status --json`
	out.Reset()
	if err := run("phone", []string{"status", "--json"}, &out); err != nil {
		t.Fatal(err)
	}
	var devs []agentdoor.DeviceInfo
	if err := json.Unmarshal(out.Bytes(), &devs); err != nil || len(devs) != 1 || devs[0].DeviceName != "fold" {
		t.Fatalf("status --json mismatch: err=%v out=%q", err, out.String())
	}
	_ = io.Discard
}
