package agentdoor_test

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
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
	"sync"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/agentdoor"
)

type testRelay struct {
	store    core.DirStore
	woodear  *core.Device
	phone    *core.Device
	fold     *core.Device
	stranger *core.Device
	srv      *core.Server
	hub      *agentdoor.Hub
	hs       *httptest.Server
	sockPath string
	cancel   context.CancelFunc
}

func newTestRelay(t *testing.T) *testRelay {
	t.Helper()
	woodear, err := core.NewDevice("woodear")
	if err != nil {
		t.Fatal(err)
	}
	phone, err := core.NewDevice("pixel-fold")
	if err != nil {
		t.Fatal(err)
	}
	fold, err := core.NewDevice("pixel-9")
	if err != nil {
		t.Fatal(err)
	}
	stranger, err := core.NewDevice("stranger")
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
	if err := w.AddDevice(fold.Card()); err != nil {
		t.Fatal(err)
	}

	// Keyless relay: holds NO private key at all.
	relay, err := core.OpenRelay(store, woodear.ID())
	if err != nil {
		t.Fatal(err)
	}
	srv := core.NewServer(relay)
	srv.Owner = woodear.ID()
	hub := agentdoor.NewHub()
	hub.PingInterval = 5 * time.Second
	hub.PongTimeout = 2 * time.Second
	srv.AgentTunnel = hub

	hs := httptest.NewServer(srv)
	ctx, cancel := context.WithCancel(context.Background())
	sockPath := filepath.Join(t.TempDir(), "agent-door.sock")
	unixErr := make(chan error, 1)
	go func() {
		unixErr <- hub.ServeUnix(ctx, sockPath, nil)
	}()
	// Wait briefly for unix socket to appear.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := os.Stat(sockPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	t.Cleanup(func() {
		cancel()
		hub.CloseAll()
		hs.Close()
		<-unixErr
	})

	return &testRelay{
		store:    store,
		woodear:  woodear,
		phone:    phone,
		fold:     fold,
		stranger: stranger,
		srv:      srv,
		hub:      hub,
		hs:       hs,
		sockPath: sockPath,
		cancel:   cancel,
	}
}

func dialTunnelRaw(t *testing.T, baseURL string, dev *core.Device, whenMs int64, nonce string, tamperSig bool) (net.Conn, *bufio.Reader, int, string) {
	t.Helper()
	u, err := url.Parse(baseURL)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialTimeout("tcp", u.Host, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	target := "/v1/agent-tunnel?nonce=" + nonce
	when := strconv.FormatInt(whenMs, 10)
	sig, err := dev.SignHTTP(http.MethodPost, target, when, nil)
	if err != nil {
		conn.Close()
		t.Fatal(err)
	}
	if tamperSig {
		sig[0] ^= 0xff
	}
	req := fmt.Sprintf("POST %s HTTP/1.1\r\nHost: %s\r\nConnection: Upgrade\r\nUpgrade: %s\r\nX-Layer-Device: %s\r\nX-Layer-Time: %s\r\nX-Layer-Sig: %s\r\nContent-Length: 0\r\n\r\n",
		target, u.Host, agentdoor.UpgradeProtocol, dev.ID(), when, base64.StdEncoding.EncodeToString(sig))
	if _, err := conn.Write([]byte(req)); err != nil {
		conn.Close()
		t.Fatal(err)
	}
	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodPost})
	if err != nil {
		conn.Close()
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	return conn, br, resp.StatusCode, string(body)
}

func randNonce() string {
	var b [8]byte
	rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

type fakePhone struct {
	conn    net.Conn
	br      *bufio.Reader
	writeMu sync.Mutex
	handler func(req agentdoor.ReqOpenPayload, streamID uint32, stdin <-chan []byte, cancelled <-chan struct{}, send func(agentdoor.Frame))
}

func connectFakePhone(t *testing.T, baseURL string, dev *core.Device, helperReady bool, expiresAtMs int64,
	handler func(req agentdoor.ReqOpenPayload, streamID uint32, stdin <-chan []byte, cancelled <-chan struct{}, send func(agentdoor.Frame)),
) *fakePhone {
	t.Helper()
	conn, br, code, body := dialTunnelRaw(t, baseURL, dev, time.Now().UnixMilli(), randNonce(), false)
	if code != http.StatusSwitchingProtocols {
		conn.Close()
		t.Fatalf("expected 101 Switching Protocols, got %d: %s", code, body)
	}
	hello, _ := json.Marshal(agentdoor.HelloPayload{
		Version:     agentdoor.ProtocolVersion,
		HelperReady: helperReady,
		ExpiresAtMs: expiresAtMs,
	})
	if err := agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameHello, StreamID: 0, Payload: hello}); err != nil {
		conn.Close()
		t.Fatal(err)
	}
	fp := &fakePhone{conn: conn, br: br, handler: handler}
	go fp.loop()
	t.Cleanup(func() { conn.Close() })
	return fp
}

func (fp *fakePhone) send(f agentdoor.Frame) {
	fp.writeMu.Lock()
	defer fp.writeMu.Unlock()
	_ = agentdoor.WriteFrame(fp.conn, f)
}

func (fp *fakePhone) loop() {
	var mu sync.Mutex
	stdins := map[uint32]chan []byte{}
	cancels := map[uint32]chan struct{}{}

	for {
		f, err := agentdoor.ReadFrame(fp.br)
		if err != nil {
			mu.Lock()
			for _, ch := range cancels {
				select {
				case <-ch:
				default:
					close(ch)
				}
			}
			mu.Unlock()
			return
		}
		switch f.Type {
		case agentdoor.FramePing:
			fp.send(agentdoor.Frame{Type: agentdoor.FramePong, StreamID: 0, Payload: f.Payload})
		case agentdoor.FrameReqOpen:
			var req agentdoor.ReqOpenPayload
			if err := json.Unmarshal(f.Payload, &req); err != nil {
				continue
			}
			inCh := make(chan []byte, 32)
			cancelCh := make(chan struct{})
			mu.Lock()
			stdins[f.StreamID] = inCh
			cancels[f.StreamID] = cancelCh
			mu.Unlock()
			go func(sid uint32, r agentdoor.ReqOpenPayload) {
				defer func() {
					mu.Lock()
					delete(stdins, sid)
					delete(cancels, sid)
					mu.Unlock()
				}()
				fp.handler(r, sid, inCh, cancelCh, fp.send)
			}(f.StreamID, req)
		case agentdoor.FrameStdin:
			mu.Lock()
			ch := stdins[f.StreamID]
			mu.Unlock()
			if ch != nil {
				cp := append([]byte(nil), f.Payload...)
				ch <- cp
			}
		case agentdoor.FrameStdinEOF:
			mu.Lock()
			ch := stdins[f.StreamID]
			delete(stdins, f.StreamID)
			mu.Unlock()
			if ch != nil {
				close(ch)
			}
		case agentdoor.FrameCancel:
			mu.Lock()
			ch := cancels[f.StreamID]
			mu.Unlock()
			if ch != nil {
				select {
				case <-ch:
				default:
					close(ch)
				}
			}
		}
	}
}

func waitConnected(t *testing.T, client *agentdoor.Client, want int) []agentdoor.DeviceInfo {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		devs, err := client.Status()
		if err == nil && len(devs) == want {
			return devs
		}
		time.Sleep(15 * time.Millisecond)
	}
	devs, err := client.Status()
	t.Fatalf("timed out waiting for %d devices (got %d, err=%v)", want, len(devs), err)
	return nil
}

func TestUnauthorizedPeersAndReplayRejected(t *testing.T) {
	tr := newTestRelay(t)

	// 1. Non-member stranger device rejected.
	c1, _, code, _ := dialTunnelRaw(t, tr.hs.URL, tr.stranger, time.Now().UnixMilli(), randNonce(), false)
	c1.Close()
	if code != http.StatusUnauthorized {
		t.Fatalf("stranger expected 401, got %d", code)
	}

	// 2. Tampered Ed25519+ML-DSA-65 signature rejected.
	c2, _, code, _ := dialTunnelRaw(t, tr.hs.URL, tr.phone, time.Now().UnixMilli(), randNonce(), true)
	c2.Close()
	if code != http.StatusUnauthorized {
		t.Fatalf("tampered sig expected 401, got %d", code)
	}

	// 3. Stale timestamp (> clockSkew) rejected.
	stale := time.Now().Add(-10 * time.Minute).UnixMilli()
	c3, _, code, _ := dialTunnelRaw(t, tr.hs.URL, tr.phone, stale, randNonce(), false)
	c3.Close()
	if code != http.StatusUnauthorized {
		t.Fatalf("stale timestamp expected 401, got %d", code)
	}

	// 4. Replayed Upgrade request (same device + timestamp + nonce) rejected.
	now := time.Now().UnixMilli()
	nonce := randNonce()
	c4, _, code4, _ := dialTunnelRaw(t, tr.hs.URL, tr.phone, now, nonce, false)
	c4.Close()
	if code4 != http.StatusSwitchingProtocols {
		t.Fatalf("first upgrade expected 101, got %d", code4)
	}
	c5, _, code5, _ := dialTunnelRaw(t, tr.hs.URL, tr.phone, now, nonce, false)
	c5.Close()
	if code5 != http.StatusUnauthorized {
		t.Fatalf("replayed upgrade expected 401, got %d", code5)
	}

	// 5. Removed device rejected immediately after roster update (keyless relay picks up roster!).
	peer, err := core.DialPeer(tr.woodear, tr.hs.URL)
	if err != nil {
		t.Fatal(err)
	}
	w, err := core.Open(tr.woodear, peer, tr.woodear.ID())
	if err != nil {
		t.Fatal(err)
	}
	if err := w.RemoveDevice(tr.fold.ID()); err != nil {
		t.Fatal(err)
	}
	c6, _, code6, _ := dialTunnelRaw(t, tr.hs.URL, tr.fold, time.Now().UnixMilli(), randNonce(), false)
	c6.Close()
	if code6 != http.StatusUnauthorized {
		t.Fatalf("removed device expected 401, got %d", code6)
	}
}

func TestStreamingExecInstallPushPullAndCancel(t *testing.T) {
	tr := newTestRelay(t)
	client := &agentdoor.Client{SockPath: tr.sockPath}

	cancelledCh := make(chan struct{}, 1)
	var pushedPath string
	var pushedData []byte
	var installedArgs []string
	var installedSize int64
	var installedBytes []byte

	exp := time.Now().Add(45 * time.Minute).UnixMilli()
	connectFakePhone(t, tr.hs.URL, tr.phone, true, exp,
		func(req agentdoor.ReqOpenPayload, sid uint32, stdin <-chan []byte, cancelled <-chan struct{}, send func(agentdoor.Frame)) {
			closeWith := func(exit int, errMsg string) {
				b, _ := json.Marshal(agentdoor.ClosePayload{Exit: exit, Error: errMsg})
				send(agentdoor.Frame{Type: agentdoor.FrameClose, StreamID: sid, Payload: b})
			}
			switch req.Op {
			case "exec":
				if req.Command == "hang" {
					<-cancelled
					cancelledCh <- struct{}{}
					closeWith(130, "cancelled")
					return
				}
				var inBuf bytes.Buffer
				for chunk := range stdin {
					inBuf.Write(chunk)
				}
				send(agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: sid, Payload: []byte("out:" + req.Command + ":" + inBuf.String())})
				send(agentdoor.Frame{Type: agentdoor.FrameStderr, StreamID: sid, Payload: []byte("warn:stderr")})
				exit := 0
				if strings.Contains(req.Command, "fail") {
					exit = 42
				}
				closeWith(exit, "")
			case "install":
				installedArgs = req.Args
				installedSize = req.Size
				var apk bytes.Buffer
				for chunk := range stdin {
					apk.Write(chunk)
				}
				installedBytes = apk.Bytes()
				send(agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: sid, Payload: []byte("Success\n")})
				closeWith(0, "")
			case "push":
				pushedPath = req.Path
				var data bytes.Buffer
				for chunk := range stdin {
					data.Write(chunk)
				}
				pushedData = data.Bytes()
				closeWith(0, "")
			case "pull":
				payload := bytes.Repeat([]byte("AB"), 50_000) // 100 KB across chunks
				for off := 0; off < len(payload); off += 32_768 {
					end := off + 32_768
					if end > len(payload) {
						end = len(payload)
					}
					send(agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: sid, Payload: payload[off:end]})
				}
				closeWith(0, "")
			}
		},
	)

	devs := waitConnected(t, client, 1)
	if devs[0].DeviceID != tr.phone.ID() || devs[0].DeviceName != "pixel-fold" || !devs[0].HelperReady {
		t.Fatalf("unexpected device info: %+v", devs[0])
	}

	// 1. Streaming exec with stdin, stdout, stderr, and non-zero exit code.
	st, err := client.Open(context.Background(), "", agentdoor.ReqOpenPayload{Op: "exec", Command: "fail-cmd"})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.WriteStdin([]byte("hello-stdin")); err != nil {
		t.Fatal(err)
	}
	if err := st.CloseStdin(); err != nil {
		t.Fatal(err)
	}
	var outBuf, errBuf bytes.Buffer
	cp, err := st.PumpOutput(&outBuf, &errBuf)
	st.Close()
	if err != nil {
		t.Fatal(err)
	}
	if cp.Exit != 42 || outBuf.String() != "out:fail-cmd:hello-stdin" || errBuf.String() != "warn:stderr" {
		t.Fatalf("exec mismatch: exit=%d out=%q err=%q", cp.Exit, outBuf.String(), errBuf.String())
	}

	// 2. Streaming install (> 128 KB multi-chunk APK).
	apkPayload := bytes.Repeat([]byte{0x50, 0x4b, 0x03, 0x04}, 50_000) // 200 KB
	st, err = client.Open(context.Background(), "pixel-fold", agentdoor.ReqOpenPayload{
		Op: "install", Size: int64(len(apkPayload)), Args: []string{"-r"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.WriteStdin(apkPayload); err != nil {
		t.Fatal(err)
	}
	if err := st.CloseStdin(); err != nil {
		t.Fatal(err)
	}
	outBuf.Reset()
	cp, err = st.PumpOutput(&outBuf, &errBuf)
	st.Close()
	if err != nil || cp.Exit != 0 || outBuf.String() != "Success\n" {
		t.Fatalf("install failed: err=%v cp=%+v out=%q", err, cp, outBuf.String())
	}
	if installedSize != int64(len(apkPayload)) || !bytes.Equal(installedBytes, apkPayload) || len(installedArgs) != 1 || installedArgs[0] != "-r" {
		t.Fatalf("install payload mismatch: size=%d len=%d args=%v", installedSize, len(installedBytes), installedArgs)
	}

	// 3. Push & pull round-trip.
	pushBlob := bytes.Repeat([]byte{0xde, 0xad, 0xbe, 0xef}, 25_000)
	st, err = client.Open(context.Background(), "", agentdoor.ReqOpenPayload{Op: "push", Path: "/data/local/tmp/blob.bin", Mode: 0o644})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.WriteStdin(pushBlob); err != nil {
		t.Fatal(err)
	}
	if err := st.CloseStdin(); err != nil {
		t.Fatal(err)
	}
	cp, err = st.PumpOutput(io.Discard, io.Discard)
	st.Close()
	if err != nil || cp.Exit != 0 || pushedPath != "/data/local/tmp/blob.bin" || !bytes.Equal(pushedData, pushBlob) {
		t.Fatalf("push mismatch: err=%v cp=%+v path=%q len=%d", err, cp, pushedPath, len(pushedData))
	}

	st, err = client.Open(context.Background(), "", agentdoor.ReqOpenPayload{Op: "pull", Path: "/sdcard/x"})
	if err != nil {
		t.Fatal(err)
	}
	_ = st.CloseStdin()
	outBuf.Reset()
	cp, err = st.PumpOutput(&outBuf, io.Discard)
	st.Close()
	if err != nil || cp.Exit != 0 || outBuf.Len() != 100_000 {
		t.Fatalf("pull mismatch: err=%v cp=%+v len=%d", err, cp, outBuf.Len())
	}

	// 4. Context cancellation sends FrameCancel to phone.
	ctx, cancel := context.WithCancel(context.Background())
	st, err = client.Open(ctx, "", agentdoor.ReqOpenPayload{Op: "exec", Command: "hang"})
	if err != nil {
		t.Fatal(err)
	}
	cancel()
	select {
	case <-cancelledCh:
	case <-time.After(2 * time.Second):
		t.Fatal("phone never received FrameCancel")
	}
	st.Close()
}

func TestDisconnectAndKeepaliveCleanup(t *testing.T) {
	tr := newTestRelay(t)
	tr.hub.PingInterval = 80 * time.Millisecond
	tr.hub.PongTimeout = 80 * time.Millisecond
	client := &agentdoor.Client{SockPath: tr.sockPath}

	// Connect a phone that sends Hello but never answers keepalive Pings -> cleaned up automatically.
	conn, _, code, _ := dialTunnelRaw(t, tr.hs.URL, tr.phone, time.Now().UnixMilli(), randNonce(), false)
	if code != http.StatusSwitchingProtocols {
		t.Fatalf("expected 101, got %d", code)
	}
	defer conn.Close()
	hello, _ := json.Marshal(agentdoor.HelloPayload{Version: 1, HelperReady: true})
	if err := agentdoor.WriteFrame(conn, agentdoor.Frame{Type: agentdoor.FrameHello, Payload: hello}); err != nil {
		t.Fatal(err)
	}
	waitConnected(t, client, 1)
	// Should drop after PingInterval + PongTimeout (~160ms).
	waitConnected(t, client, 0)
}

func TestDefaultKeepaliveIntervals(t *testing.T) {
	if agentdoor.DefaultPingInterval != 0 {
		t.Fatalf("DefaultPingInterval = %v, want 0 (disabled idle pings)", agentdoor.DefaultPingInterval)
	}
	if agentdoor.DefaultStatusProbeTimeout != 1500*time.Millisecond {
		t.Fatalf("DefaultStatusProbeTimeout = %v, want 1.5s", agentdoor.DefaultStatusProbeTimeout)
	}
}

func TestStatusProbeDetectsLiveAndSilentDeadPeers(t *testing.T) {
	tr := newTestRelay(t)
	tr.hub.PingInterval = 10 * time.Minute
	tr.hub.PongTimeout = 2 * time.Minute
	tr.hub.StatusProbeTimeout = 150 * time.Millisecond
	client := &agentdoor.Client{SockPath: tr.sockPath}

	// 1. Live phone answers PING -> StatusProbed reports it immediately.
	connectFakePhone(t, tr.hs.URL, tr.phone, true, 0, func(agentdoor.ReqOpenPayload, uint32, <-chan []byte, <-chan struct{}, func(agentdoor.Frame)) {})
	waitConnected(t, client, 1)

	// 2. Silent dead phone sends Hello but never answers PING -> StatusProbed drops it within 150ms.
	deadConn, _, code, _ := dialTunnelRaw(t, tr.hs.URL, tr.fold, time.Now().UnixMilli(), randNonce(), false)
	if code != http.StatusSwitchingProtocols {
		t.Fatalf("expected 101, got %d", code)
	}
	defer deadConn.Close()
	hello, _ := json.Marshal(agentdoor.HelloPayload{Version: 1, HelperReady: true})
	if err := agentdoor.WriteFrame(deadConn, agentdoor.Frame{Type: agentdoor.FrameHello, Payload: hello}); err != nil {
		t.Fatal(err)
	}
	waitConnected(t, client, 2)

	devs, err := client.StatusProbed()
	if err != nil {
		t.Fatal(err)
	}
	if len(devs) != 1 || devs[0].DeviceID != tr.phone.ID() {
		t.Fatalf("StatusProbed = %+v, want only live phone %s", devs, tr.phone.ID())
	}
}

func TestSlowReaderDoesNotStallOtherStreamsOrProbe(t *testing.T) {
	tr := newTestRelay(t)
	tr.hub.StatusProbeTimeout = 500 * time.Millisecond
	client := &agentdoor.Client{SockPath: tr.sockPath}

	cancelledSlow := make(chan struct{}, 1)
	connectFakePhone(t, tr.hs.URL, tr.phone, true, 0,
		func(req agentdoor.ReqOpenPayload, sid uint32, stdin <-chan []byte, cancelled <-chan struct{}, send func(agentdoor.Frame)) {
			closeWith := func(exit int, errMsg string) {
				b, _ := json.Marshal(agentdoor.ClosePayload{Exit: exit, Error: errMsg})
				send(agentdoor.Frame{Type: agentdoor.FrameClose, StreamID: sid, Payload: b})
			}
			if req.Command == "flood" {
				for i := 0; i < 500; i++ {
					select {
					case <-cancelled:
						select {
						case cancelledSlow <- struct{}{}:
						default:
						}
						closeWith(130, "cancelled")
						return
					default:
					}
					send(agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: sid, Payload: bytes.Repeat([]byte("A"), 16*1024)})
				}
				closeWith(0, "")
				return
			}
			send(agentdoor.Frame{Type: agentdoor.FrameStdout, StreamID: sid, Payload: []byte("ok")})
			closeWith(0, "")
		},
	)
	waitConnected(t, client, 1)

	// Open a stream and never read from it (simulates `logcat | less`).
	slow, err := client.Open(context.Background(), "", agentdoor.ReqOpenPayload{Op: "exec", Command: "flood"})
	if err != nil {
		t.Fatal(err)
	}
	defer slow.Close()

	// Wait briefly for the phone to flood past the stream buffer.
	time.Sleep(150 * time.Millisecond)

	// StatusProbed and a healthy concurrent stream must both succeed promptly.
	devs, err := client.StatusProbed()
	if err != nil {
		t.Fatalf("StatusProbed failed while slow reader present: %v", err)
	}
	if len(devs) != 1 || devs[0].DeviceID != tr.phone.ID() {
		t.Fatalf("StatusProbed = %+v, want phone alive", devs)
	}

	fast, err := client.Open(context.Background(), "", agentdoor.ReqOpenPayload{Op: "exec", Command: "ping"})
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	cp, err := fast.PumpOutput(&out, io.Discard)
	fast.Close()
	if err != nil || cp.Exit != 0 || out.String() != "ok" {
		t.Fatalf("healthy stream failed: err=%v cp=%+v out=%q", err, cp, out.String())
	}

	select {
	case <-cancelledSlow:
	case <-time.After(2 * time.Second):
		t.Fatal("expected slow stream to be cancelled on phone")
	}
}
