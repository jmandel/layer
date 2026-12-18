package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/agentdoor"
)

func TestPhoneADBLoopbackOnlyEnforcement(t *testing.T) {
	var out bytes.Buffer
	err := run("phone", []string{"adb", "--listen", "0.0.0.0:15555"}, &out)
	if err == nil {
		t.Fatal("expected non-loopback --listen 0.0.0.0:15555 to be rejected")
	}
	if !strings.Contains(err.Error(), "non-loopback") {
		t.Fatalf("unexpected error: %v", err)
	}

	err = run("phone", []string{"adb", "--listen", ":15555"}, &out)
	if err == nil {
		t.Fatal("expected empty-host --listen :15555 to be rejected")
	}
}

func findADBPath() string {
	const sdkADB = "/home/jmandel/Android/Sdk/platform-tools/adb"
	if _, err := os.Stat(sdkADB); err == nil {
		return sdkADB
	}
	if p, err := exec.LookPath("adb"); err == nil {
		return p
	}
	return ""
}

func TestPhoneADBRealEndToEnd(t *testing.T) {
	adbPath := findADBPath()
	if adbPath == "" {
		t.Skip("adb not found")
	}
	javacPath, err := exec.LookPath("javac")
	if err != nil {
		t.Skip("javac not found")
	}
	javaPath, err := exec.LookPath("java")
	if err != nil {
		t.Skip("java not found")
	}

	helperSrc, err := filepath.Abs(filepath.Join("..", "..", "..", "android", "app", "src", "helper", "java", "dev", "mandel", "layer", "helper", "AgentHelperMain.java"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(helperSrc); err != nil {
		t.Fatalf("AgentHelperMain.java not found at %s: %v", helperSrc, err)
	}

	// 1. Compile and start real AgentHelperMain on JVM.
	classesDir := t.TempDir()
	compileCmd := exec.Command(javacPath, "--release", "11", "-d", classesDir, helperSrc)
	if out, err := compileCmd.CombinedOutput(); err != nil {
		t.Fatalf("javac AgentHelperMain.java failed: %v\n%s", err, out)
	}

	tokBytes := make([]byte, 24)
	if _, err := rand.Read(tokBytes); err != nil {
		t.Fatal(err)
	}
	helperToken := hex.EncodeToString(tokBytes)
	readyFile := filepath.Join(t.TempDir(), "helper.ready")

	helperCtx, helperCancel := context.WithCancel(context.Background())
	defer helperCancel()
	helperProc := exec.CommandContext(helperCtx, javaPath, "-cp", classesDir,
		"dev.mandel.layer.helper.AgentHelperMain", "--port", "0", "--ready-file", readyFile)
	helperProc.Stdin = strings.NewReader(helperToken + "\n")
	var helperStderr bytes.Buffer
	helperProc.Stderr = &helperStderr
	if err := helperProc.Start(); err != nil {
		t.Fatalf("start AgentHelperMain failed: %v", err)
	}
	defer func() {
		helperCancel()
		_ = helperProc.Wait()
	}()

	var helperPort int
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		if b, err := os.ReadFile(readyFile); err == nil && len(b) > 0 {
			for _, field := range strings.Fields(string(b)) {
				if strings.HasPrefix(field, "PORT=") {
					helperPort, _ = strconv.Atoi(strings.TrimPrefix(field, "PORT="))
				}
			}
			if helperPort > 0 {
				break
			}
		}
		time.Sleep(25 * time.Millisecond)
	}
	if helperPort <= 0 {
		t.Fatalf("AgentHelperMain did not become ready; stderr:\n%s", helperStderr.String())
	}

	// 2. Start real Layer relay (core.Server + agentdoor.Hub + Unix control socket).
	woodear, err := core.NewDevice("woodear")
	if err != nil {
		t.Fatal(err)
	}
	phone, err := core.NewDevice("Pixel 11 Pro Fold")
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

	var reqLog bytes.Buffer
	stamp := filepath.Join(t.TempDir(), "received")
	hs := httptest.NewServer(logRequests(markReceived(srv, stamp, woodear.ID()), &reqLog))
	defer hs.Close()

	sockPath := filepath.Join(t.TempDir(), "agent-door.sock")
	unixCtx, unixCancel := context.WithCancel(context.Background())
	defer unixCancel()
	go hub.ServeUnix(unixCtx, sockPath, nil)
	for i := 0; i < 50; i++ {
		if _, err := os.Stat(sockPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	// 3. Connect signed reverse tunnel bridging Hub <-> real AgentHelperMain.
	tunnelConn := startHelperTunnelBridge(t, hs.URL, phone, helperPort, helperToken)
	defer tunnelConn.Close()

	client := &agentdoor.Client{SockPath: sockPath}
	for i := 0; i < 40; i++ {
		if devs, err := client.Status(); err == nil && len(devs) == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	// 4. Start `layer phone adb` on an ephemeral loopback port.
	bridgeCtx, bridgeCancel := context.WithCancel(context.Background())
	defer bridgeCancel()
	listenReady := make(chan string, 1)
	bridgeDone := make(chan error, 1)
	var bridgeOut, bridgeErr bytes.Buffer
	go func() {
		bridgeDone <- runPhoneADB(bridgeCtx, client, phoneADBOptions{
			Device:       "Pixel 11 Pro Fold",
			ListenAddr:   "127.0.0.1:0",
			Verbose:      true,
			PollInterval: 100 * time.Millisecond,
			OnListening: func(addr string) {
				listenReady <- addr
			},
		}, &bridgeOut, &bridgeErr)
	}()

	var adbAddr string
	select {
	case adbAddr = <-listenReady:
	case err := <-bridgeDone:
		t.Fatalf("runPhoneADB exited early: err=%v stderr=%s", err, bridgeErr.String())
	case <-time.After(10 * time.Second):
		t.Fatal("timed out waiting for adb bridge to listen")
	}

	runADB := func(timeout time.Duration, args ...string) ([]byte, []byte, error) {
		ctx, cancel := context.WithTimeout(context.Background(), timeout)
		defer cancel()
		cmd := exec.CommandContext(ctx, adbPath, args...)
		var outBuf, errBuf bytes.Buffer
		cmd.Stdout = &outBuf
		cmd.Stderr = &errBuf
		err := cmd.Run()
		return outBuf.Bytes(), errBuf.Bytes(), err
	}

	// 5. Connect real `adb` to our bridge (always disconnect in defer!).
	defer func() {
		_, _, _ = runADB(5*time.Second, "disconnect", adbAddr)
	}()
	stdout, stderr, err := runADB(10*time.Second, "connect", adbAddr)
	if err != nil || !strings.Contains(string(stdout), "connected to "+adbAddr) {
		t.Fatalf("adb connect %s failed: err=%v stdout=%q stderr=%q", adbAddr, err, stdout, stderr)
	}

	// 6. `adb shell echo hello-via-adb`
	stdout, stderr, err = runADB(10*time.Second, "-s", adbAddr, "shell", "echo", "hello-via-adb")
	if err != nil {
		t.Fatalf("adb shell failed: err=%v stdout=%q stderr=%q", err, stdout, stderr)
	}
	if string(stdout) != "hello-via-adb\n" {
		t.Fatalf("adb shell stdout = %q, want %q", string(stdout), "hello-via-adb\n")
	}

	// 7. `adb shell` stderr separation + exact non-zero exit code (shell_v2!)
	stdout, stderr, err = runADB(10*time.Second, "-s", adbAddr, "shell", "echo stderr-line >&2; exit 7")
	var exitErr *exec.ExitError
	if !errors.As(err, &exitErr) || exitErr.ExitCode() != 7 {
		t.Fatalf("adb shell exit code: err=%v stdout=%q stderr=%q (want exit 7)", err, stdout, stderr)
	}
	if string(stderr) != "stderr-line\n" {
		t.Fatalf("adb shell stderr = %q, want %q", string(stderr), "stderr-line\n")
	}

	// 8. `adb exec-out printf '\x00\x01\x02\xff'` (exact binary bytes!)
	stdout, stderr, err = runADB(10*time.Second, "-s", adbAddr, "exec-out", `printf '\000\001\002\377'`)
	if err != nil {
		t.Fatalf("adb exec-out failed: err=%v stderr=%q", err, stderr)
	}
	wantBin := []byte{0x00, 0x01, 0x02, 0xff}
	if !bytes.Equal(stdout, wantBin) {
		t.Fatalf("adb exec-out binary = %x, want %x", stdout, wantBin)
	}

	// 9. `adb push` + `adb pull` (200 KiB random binary round-trip SHA-256 match!)
	workDir := t.TempDir()
	localSrc := filepath.Join(workDir, "src.bin")
	remoteDst := filepath.Join(workDir, "remote", "pushed.bin")
	localPulled := filepath.Join(workDir, "pulled.bin")
	blob := make([]byte, 200*1024+137)
	if _, err := rand.Read(blob); err != nil {
		t.Fatal(err)
	}
	wantHash := sha256.Sum256(blob)
	if err := os.WriteFile(localSrc, blob, 0o644); err != nil {
		t.Fatal(err)
	}

	stdout, stderr, err = runADB(15*time.Second, "-s", adbAddr, "push", localSrc, remoteDst)
	if err != nil {
		t.Fatalf("adb push failed: err=%v stdout=%q stderr=%q", err, stdout, stderr)
	}
	stdout, stderr, err = runADB(15*time.Second, "-s", adbAddr, "pull", remoteDst, localPulled)
	if err != nil {
		t.Fatalf("adb pull failed: err=%v stdout=%q stderr=%q\nbridgeLog:\n%s", err, stdout, stderr, bridgeErr.String())
	}
	pulledBytes, err := os.ReadFile(localPulled)
	if err != nil {
		t.Fatal(err)
	}
	gotHash := sha256.Sum256(pulledBytes)
	if gotHash != wantHash {
		t.Fatalf("push/pull SHA-256 mismatch: got %x want %x (len %d vs %d)", gotHash, wantHash, len(pulledBytes), len(blob))
	}

	// 10. `adb forward tcp:<local> tcp:<remote>` through real AgentHelperMain!
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	remotePort := echoLn.Addr().(*net.TCPAddr).Port
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				buf := make([]byte, 4096)
				for {
					n, err := conn.Read(buf)
					if n > 0 {
						_, _ = conn.Write(append([]byte("echo:"), buf[:n]...))
					}
					if err != nil {
						return
					}
				}
			}(c)
		}
	}()

	// Pick a free local port for `adb forward`.
	tmpLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	localFwdPort := tmpLn.Addr().(*net.TCPAddr).Port
	tmpLn.Close()

	stdout, stderr, err = runADB(10*time.Second, "-s", adbAddr, "forward",
		fmt.Sprintf("tcp:%d", localFwdPort), fmt.Sprintf("tcp:%d", remotePort))
	if err != nil {
		t.Fatalf("adb forward failed: err=%v stdout=%q stderr=%q", err, stdout, stderr)
	}
	defer func() {
		_, _, _ = runADB(5*time.Second, "-s", adbAddr, "forward", "--remove", fmt.Sprintf("tcp:%d", localFwdPort))
	}()

	fwdConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", localFwdPort), 5*time.Second)
	if err != nil {
		t.Fatalf("dial forwarded port failed: %v", err)
	}
	_ = fwdConn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := fwdConn.Write([]byte("hello-tcp-forward")); err != nil {
		fwdConn.Close()
		t.Fatalf("write forwarded port failed: %v", err)
	}
	gotFwd := make([]byte, len("echo:hello-tcp-forward"))
	if _, err := io.ReadFull(fwdConn, gotFwd); err != nil {
		fwdConn.Close()
		t.Fatalf("read forwarded port failed: %v", err)
	}
	fwdConn.Close()
	if string(gotFwd) != "echo:hello-tcp-forward" {
		t.Fatalf("forward echo = %q, want %q", string(gotFwd), "echo:hello-tcp-forward")
	}

	// 11. Unsupported service fails gracefully without breaking subsequent commands.
	_, _, err = runADB(5*time.Second, "-s", adbAddr, "reboot")
	if err == nil {
		t.Fatal("expected unsupported `adb reboot` to fail")
	}
	stdout, stderr, err = runADB(10*time.Second, "-s", adbAddr, "shell", "echo", "still-alive")
	if err != nil || string(stdout) != "still-alive\n" {
		t.Fatalf("bridge unhealthy after unsupported service: err=%v stdout=%q stderr=%q", err, stdout, stderr)
	}

	// 12. Clean `adb disconnect`.
	stdout, stderr, err = runADB(5*time.Second, "disconnect", adbAddr)
	if err != nil {
		t.Fatalf("adb disconnect failed: err=%v stdout=%q stderr=%q", err, stdout, stderr)
	}

	// 13. Closing phone's Layer door tunnel causes `layer phone adb` to shut down cleanly!
	tunnelConn.Close()
	select {
	case err := <-bridgeDone:
		if err != nil {
			t.Fatalf("expected clean shutdown on door close, got: %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("runPhoneADB did not shut down after phone door closed")
	}
	if !strings.Contains(bridgeOut.String(), "Listening for adb on "+adbAddr+" -> Pixel 11 Pro Fold; run: adb connect "+adbAddr) {
		t.Fatalf("unexpected startup banner: %q", bridgeOut.String())
	}
}

// startHelperTunnelBridge mirrors Android's RemoteDoorTunnel.kt in Go for E2E testing:
// authenticates via Ed25519+ML-DSA-65 to /v1/agent-tunnel and multiplexes streams to AgentHelperMain.
func startHelperTunnelBridge(t *testing.T, serverURL string, phone *core.Device, helperPort int, helperToken string) net.Conn {
	t.Helper()
	u, err := url.Parse(serverURL)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.Dial("tcp", u.Host)
	if err != nil {
		t.Fatal(err)
	}
	when := strconv.FormatInt(time.Now().UnixMilli(), 10)
	target := "/v1/agent-tunnel?nonce=adb-e2e"
	sig, err := phone.SignHTTP(http.MethodPost, target, when, nil)
	if err != nil {
		conn.Close()
		t.Fatal(err)
	}
	fmt.Fprintf(conn, "POST %s HTTP/1.1\r\nHost: %s\r\nConnection: Upgrade\r\nUpgrade: %s\r\nX-Layer-Device: %s\r\nX-Layer-Time: %s\r\nX-Layer-Sig: %s\r\nContent-Length: 0\r\n\r\n",
		target, u.Host, agentdoor.UpgradeProtocol, phone.ID(), when, base64.StdEncoding.EncodeToString(sig))
	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodPost})
	if err != nil || resp.StatusCode != http.StatusSwitchingProtocols {
		conn.Close()
		t.Fatalf("tunnel upgrade failed: err=%v resp=%v", err, resp)
	}
	hello, _ := json.Marshal(agentdoor.HelloPayload{
		Version:     agentdoor.ProtocolVersion,
		HelperReady: true,
	})
	if err := agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameHello, Payload: hello}); err != nil {
		conn.Close()
		t.Fatal(err)
	}

	var writeMu sync.Mutex
	sendTunnel := func(f agentdoor.Frame) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return agentdoor.WriteFrame(conn, f)
	}

	type localBridge struct {
		sock net.Conn
		mu   sync.Mutex
	}
	var streamsMu sync.Mutex
	streams := map[uint32]*localBridge{}

	go func() {
		defer func() {
			streamsMu.Lock()
			for _, lb := range streams {
				lb.sock.Close()
			}
			streams = map[uint32]*localBridge{}
			streamsMu.Unlock()
		}()
		for {
			f, err := agentdoor.ReadFrame(br)
			if err != nil {
				return
			}
			switch f.Type {
			case agentdoor.FramePing:
				_ = sendTunnel(agentdoor.Frame{Type: agentdoor.FramePong, Payload: f.Payload})
			case agentdoor.FrameReqOpen:
				sid := f.StreamID
				hsock, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", helperPort), 2*time.Second)
				if err != nil {
					b, _ := json.Marshal(agentdoor.ClosePayload{Exit: 1, Error: err.Error()})
					_ = sendTunnel(agentdoor.Frame{Type: agentdoor.FrameClose, StreamID: sid, Payload: b})
					continue
				}
				// Authenticate to AgentHelperMain (type 0x01 = FRAME_AUTH, stream 0, token).
				if err := agentdoor.WriteFrame(hsock, agentdoor.Frame{Type: 0x01, StreamID: 0, Payload: []byte(helperToken)}); err != nil {
					hsock.Close()
					continue
				}
				if err := agentdoor.WriteFrame(hsock, f); err != nil {
					hsock.Close()
					continue
				}
				lb := &localBridge{sock: hsock}
				streamsMu.Lock()
				streams[sid] = lb
				streamsMu.Unlock()
				go func(streamID uint32, b *localBridge) {
					defer func() {
						streamsMu.Lock()
						delete(streams, streamID)
						streamsMu.Unlock()
						b.sock.Close()
					}()
					hbr := bufio.NewReader(b.sock)
					for {
						rf, err := agentdoor.ReadFrame(hbr)
						if err != nil {
							cb, _ := json.Marshal(agentdoor.ClosePayload{Exit: 1, Error: "helper stream error: " + err.Error()})
							_ = sendTunnel(agentdoor.Frame{Type: agentdoor.FrameClose, StreamID: streamID, Payload: cb})
							return
						}
						rf.StreamID = streamID
						if err := sendTunnel(rf); err != nil {
							return
						}
						if rf.Type == agentdoor.FrameClose {
							return
						}
					}
				}(sid, lb)

			case agentdoor.FrameStdin, agentdoor.FrameStdinEOF:
				streamsMu.Lock()
				lb := streams[f.StreamID]
				streamsMu.Unlock()
				if lb != nil {
					lb.mu.Lock()
					_ = agentdoor.WriteFrame(lb.sock, f)
					lb.mu.Unlock()
				}
			case agentdoor.FrameCancel:
				streamsMu.Lock()
				lb := streams[f.StreamID]
				delete(streams, f.StreamID)
				streamsMu.Unlock()
				if lb != nil {
					lb.mu.Lock()
					_ = agentdoor.WriteFrame(lb.sock, f)
					lb.mu.Unlock()
					lb.sock.Close()
				}
			}
		}
	}()
	return conn
}
