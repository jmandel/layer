package adbbridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"personal-layer/core/agentdoor"
)

func TestPacketRoundTripAndValidation(t *testing.T) {
	payload := []byte("device::ro.product.name=fold;features=shell_v2,cmd")
	orig := Packet{Command: CmdCNXN, Arg0: Version1, Arg1: DefaultMaxData, Data: payload}

	var buf bytes.Buffer
	if err := WritePacket(&buf, orig, true); err != nil {
		t.Fatal(err)
	}
	got, err := ReadPacket(&buf, true)
	if err != nil {
		t.Fatal(err)
	}
	if got.Command != orig.Command || got.Arg0 != orig.Arg0 || got.Arg1 != orig.Arg1 || !bytes.Equal(got.Data, orig.Data) {
		t.Fatalf("packet mismatch: got %+v want %+v", got, orig)
	}

	// Corrupt checksum must fail when verifyChecksum=true, pass when false.
	var badCsum bytes.Buffer
	if err := WritePacket(&badCsum, orig, false); err != nil {
		t.Fatal(err)
	}
	raw := badCsum.Bytes()
	if _, err := ReadPacket(bytes.NewReader(raw), true); err == nil {
		t.Fatal("expected checksum error with verifyChecksum=true")
	}
	if _, err := ReadPacket(bytes.NewReader(raw), false); err != nil {
		t.Fatalf("unexpected error with verifyChecksum=false: %v", err)
	}

	// Corrupt magic must always fail.
	badMagic := append([]byte(nil), raw...)
	badMagic[20] ^= 0xff
	if _, err := ReadPacket(bytes.NewReader(badMagic), false); err == nil {
		t.Fatal("expected magic mismatch error")
	}
}

func TestValidateListenAddr(t *testing.T) {
	allowed := []string{
		"127.0.0.1:15555",
		"127.0.0.1:0",
		"127.1.2.3:5555",
		"[::1]:15555",
		"localhost:15555",
	}
	for _, addr := range allowed {
		if err := ValidateListenAddr(addr, false); err != nil {
			t.Errorf("ValidateListenAddr(%q, false) unexpected error: %v", addr, err)
		}
	}

	rejected := []string{
		":15555",
		"0.0.0.0:15555",
		"[::]:15555",
		"192.168.1.50:15555",
		"100.92.187.79:15555",
		"example.com:15555",
	}
	for _, addr := range rejected {
		if err := ValidateListenAddr(addr, false); err == nil {
			t.Errorf("ValidateListenAddr(%q, false) expected rejection", addr)
		}
		if err := ValidateListenAddr(addr, true); err != nil {
			t.Errorf("ValidateListenAddr(%q, true) unexpected error: %v", addr, err)
		}
	}

	if err := ValidateListenAddr("127.0.0.1:99999", true); err == nil {
		t.Error("expected port range error even with unsafeBind=true")
	}
	if err := ValidateListenAddr("not-a-host-port", true); err == nil {
		t.Error("expected syntax error for invalid address")
	}
}

// fakeStream simulates one AgentDoor stream in memory for pure unit tests.
type fakeStream struct {
	req       agentdoor.ReqOpenPayload
	stdinMu   sync.Mutex
	stdinBuf  bytes.Buffer
	stdinEOF  bool
	cancelled bool
	onStdin   func([]byte)
	onEOF     func()
	onCancel  func()
	frames    chan agentdoor.Frame
	closed    bool
	closeMu   sync.Mutex
}

func newFakeStream(req agentdoor.ReqOpenPayload) *fakeStream {
	return &fakeStream{
		req:    req,
		frames: make(chan agentdoor.Frame, 32),
	}
}

func (f *fakeStream) WriteStdin(p []byte) error {
	f.stdinMu.Lock()
	f.stdinBuf.Write(p)
	cb := f.onStdin
	f.stdinMu.Unlock()
	if cb != nil {
		cb(append([]byte(nil), p...))
	}
	return nil
}

func (f *fakeStream) CloseStdin() error {
	f.stdinMu.Lock()
	f.stdinEOF = true
	cb := f.onEOF
	f.stdinMu.Unlock()
	if cb != nil {
		cb()
	}
	return nil
}

func (f *fakeStream) ReadFrame() (agentdoor.Frame, error) {
	fr, ok := <-f.frames
	if !ok {
		return agentdoor.Frame{}, io.EOF
	}
	return fr, nil
}

func (f *fakeStream) Cancel() error {
	f.stdinMu.Lock()
	f.cancelled = true
	cb := f.onCancel
	f.stdinMu.Unlock()
	if cb != nil {
		cb()
	}
	f.Close()
	return nil
}

func (f *fakeStream) Close() error {
	f.closeMu.Lock()
	if !f.closed {
		f.closed = true
		close(f.frames)
	}
	f.closeMu.Unlock()
	return nil
}

func (f *fakeStream) send(typ byte, payload []byte) {
	f.closeMu.Lock()
	defer f.closeMu.Unlock()
	if f.closed {
		return
	}
	f.frames <- agentdoor.Frame{Type: typ, StreamID: 1, Payload: payload}
}

func (f *fakeStream) sendClose(exit int, errMsg string) {
	b, _ := json.Marshal(agentdoor.ClosePayload{Exit: exit, Error: errMsg})
	f.send(agentdoor.FrameClose, b)
}

type fakeOpener func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error)

func (fn fakeOpener) Open(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
	return fn(ctx, req)
}

func startTestBridge(t *testing.T, opener Opener, maxData uint32) (net.Conn, func()) {
	t.Helper()
	srvConn, cliConn := net.Pipe()
	ctx, cancel := context.WithCancel(context.Background())
	srv := &Server{
		Opener: opener,
		Props: DeviceProps{
			ProductName:   "mustang",
			ProductModel:  "Pixel 11 Pro Fold",
			ProductDevice: "mustang",
		},
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = srv.ServeConn(ctx, srvConn)
	}()

	// Perform CNXN handshake.
	if err := WritePacket(cliConn, Packet{
		Command: CmdCNXN,
		Arg0:    VersionSkipChecksum,
		Arg1:    maxData,
		Data:    []byte("host::features=shell_v2,cmd"),
	}, false); err != nil {
		t.Fatal(err)
	}
	resp, err := ReadPacket(cliConn, false)
	if err != nil {
		t.Fatal(err)
	}
	if resp.Command != CmdCNXN {
		t.Fatalf("expected CNXN, got %s", CommandName(resp.Command))
	}
	banner := string(resp.Data)
	if !strings.Contains(banner, "ro.product.model=Pixel 11 Pro Fold") || !strings.Contains(banner, "features=shell_v2,cmd") {
		t.Fatalf("unexpected banner: %q", banner)
	}

	cleanup := func() {
		cancel()
		cliConn.Close()
		srvConn.Close()
		<-done
	}
	return cliConn, cleanup
}

func TestUnsupportedServicesRefusedCleanly(t *testing.T) {
	conn, cleanup := startTestBridge(t, fakeOpener(func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
		t.Fatalf("opener should not be called for unsupported service: %+v", req)
		return nil, errors.New("unexpected")
	}), DefaultMaxData)
	defer cleanup()

	for i, svc := range []string{"reboot:", "root:", "remount:", "framebuffer:", "tcp:0", "tcp:1.2.3.4:80"} {
		rid := uint32(10 + i)
		if err := WritePacket(conn, Packet{Command: CmdOPEN, Arg0: rid, Data: append([]byte(svc), 0)}, false); err != nil {
			t.Fatal(err)
		}
		pkt, err := ReadPacket(conn, false)
		if err != nil {
			t.Fatal(err)
		}
		if pkt.Command != CmdCLSE || pkt.Arg0 != 0 || pkt.Arg1 != rid {
			t.Fatalf("service %q: expected CLSE(0, %d), got %s(%d, %d)", svc, rid, CommandName(pkt.Command), pkt.Arg0, pkt.Arg1)
		}
	}
}

func TestShellV2FlowControlAndExitCode(t *testing.T) {
	bigOut := bytes.Repeat([]byte("A"), 14*1024) // > 3x MinMaxData (4096) to force multi-WRTE OKAY flow control
	opener := fakeOpener(func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
		if req.Op != "exec" || req.Command != "test-cmd" {
			return nil, errors.New("unexpected req")
		}
		fs := newFakeStream(req)
		fs.onEOF = func() {
			go func() {
				fs.send(agentdoor.FrameStdout, append([]byte("in:"), fs.stdinBuf.Bytes()...))
				fs.send(agentdoor.FrameStdout, bigOut)
				fs.send(agentdoor.FrameStderr, []byte("warn-err"))
				fs.sendClose(42, "")
			}()
		}
		return fs, nil
	})

	conn, cleanup := startTestBridge(t, opener, MinMaxData)
	defer cleanup()

	const rid uint32 = 1
	if err := WritePacket(conn, Packet{
		Command: CmdOPEN,
		Arg0:    rid,
		Data:    []byte("shell,v2,TERM=xterm,raw:test-cmd\x00"),
	}, false); err != nil {
		t.Fatal(err)
	}
	okay, err := ReadPacket(conn, false)
	if err != nil || okay.Command != CmdOKAY || okay.Arg1 != rid {
		t.Fatalf("expected OKAY for OPEN, got err=%v pkt=%+v", err, okay)
	}
	lid := okay.Arg0

	// Send shell_v2 stdin + window_size_change + close_stdin in one WRTE.
	var inBuf bytes.Buffer
	_ = writeShellV2Packet(&inBuf, shellV2Stdin, []byte("hello"))
	_ = writeShellV2Packet(&inBuf, shellV2WindowSizeChange, []byte("24x80,0x0"))
	_ = writeShellV2Packet(&inBuf, shellV2CloseStdin, nil)
	if err := WritePacket(conn, Packet{Command: CmdWRTE, Arg0: rid, Arg1: lid, Data: inBuf.Bytes()}, false); err != nil {
		t.Fatal(err)
	}

	var streamBytes bytes.Buffer
	wrteCount := 0
	for {
		pkt, err := ReadPacket(conn, false)
		if err != nil {
			t.Fatal(err)
		}
		switch pkt.Command {
		case CmdOKAY:
			// Ack for our WRTE.
		case CmdWRTE:
			wrteCount++
			if len(pkt.Data) > int(MinMaxData) {
				t.Fatalf("WRTE exceeded negotiated maxdata: %d > %d", len(pkt.Data), MinMaxData)
			}
			streamBytes.Write(pkt.Data)
			if err := WritePacket(conn, Packet{Command: CmdOKAY, Arg0: rid, Arg1: lid}, false); err != nil {
				t.Fatal(err)
			}
		case CmdCLSE:
			goto done
		}
	}
done:
	if wrteCount < 4 {
		t.Fatalf("expected multi-packet flow-controlled WRTEs (>=4), got %d", wrteCount)
	}

	// Parse shell_v2 packets back out of streamBytes.
	var stdout, stderr bytes.Buffer
	exitCode := -1
	r := bytes.NewReader(streamBytes.Bytes())
	for r.Len() > 0 {
		var hdr [5]byte
		if _, err := io.ReadFull(r, hdr[:]); err != nil {
			t.Fatal(err)
		}
		n := binary.LittleEndian.Uint32(hdr[1:5])
		body := make([]byte, n)
		if _, err := io.ReadFull(r, body); err != nil {
			t.Fatal(err)
		}
		switch hdr[0] {
		case shellV2Stdout:
			stdout.Write(body)
		case shellV2Stderr:
			stderr.Write(body)
		case shellV2Exit:
			exitCode = int(body[0])
		}
	}

	wantOut := append([]byte("in:hello"), bigOut...)
	if !bytes.Equal(stdout.Bytes(), wantOut) {
		t.Fatalf("stdout mismatch: got len=%d want len=%d", stdout.Len(), len(wantOut))
	}
	if stderr.String() != "warn-err" {
		t.Fatalf("stderr mismatch: %q", stderr.String())
	}
	if exitCode != 42 {
		t.Fatalf("exit code = %d, want 42", exitCode)
	}
}

func TestExecBinaryDiscardsStderr(t *testing.T) {
	rawBin := []byte{0x00, 0x01, 0x02, 0x7f, 0x80, 0xff, '\r', '\n'}
	opener := fakeOpener(func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
		fs := newFakeStream(req)
		go func() {
			fs.send(agentdoor.FrameStderr, []byte("noise on stderr that must not leak"))
			fs.send(agentdoor.FrameStdout, rawBin)
			fs.sendClose(0, "")
		}()
		return fs, nil
	})

	conn, cleanup := startTestBridge(t, opener, DefaultMaxData)
	defer cleanup()

	const rid uint32 = 2
	_ = WritePacket(conn, Packet{Command: CmdOPEN, Arg0: rid, Data: []byte("exec:screencap -p\x00")}, false)
	okay, err := ReadPacket(conn, false)
	if err != nil || okay.Command != CmdOKAY {
		t.Fatalf("expected OKAY, got %v %+v", err, okay)
	}
	lid := okay.Arg0

	var got bytes.Buffer
	for {
		pkt, err := ReadPacket(conn, false)
		if err != nil {
			t.Fatal(err)
		}
		if pkt.Command == CmdWRTE {
			got.Write(pkt.Data)
			_ = WritePacket(conn, Packet{Command: CmdOKAY, Arg0: rid, Arg1: lid}, false)
		} else if pkt.Command == CmdCLSE {
			break
		}
	}
	if !bytes.Equal(got.Bytes(), rawBin) {
		t.Fatalf("exec binary mismatch: got %x want %x", got.Bytes(), rawBin)
	}
}

func TestSyncStatSendRecvListQuit(t *testing.T) {
	files := map[string][]byte{}
	var mu sync.Mutex

	opener := fakeOpener(func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
		fs := newFakeStream(req)
		switch req.Op {
		case "push":
			fs.onEOF = func() {
				mu.Lock()
				files[req.Path] = append([]byte(nil), fs.stdinBuf.Bytes()...)
				mu.Unlock()
				go fs.sendClose(0, "")
			}
		case "pull":
			go func() {
				mu.Lock()
				data, ok := files[req.Path]
				mu.Unlock()
				if !ok {
					fs.sendClose(1, "file not found")
					return
				}
				fs.send(agentdoor.FrameStdout, data)
				fs.sendClose(0, "")
			}()
		case "exec":
			go func() {
				if strings.HasPrefix(req.Command, "stat -c") {
					if strings.Contains(req.Command, "/tmp/demo.bin") {
						mu.Lock()
						sz := len(files["/tmp/demo.bin"])
						mu.Unlock()
						fs.send(agentdoor.FrameStdout, []byte("81a4 "+string(rune('0'+sz))+" 1700000000\n"))
						fs.sendClose(0, "")
						return
					}
					fs.sendClose(1, "")
					return
				}
				// LIST script
				fs.send(agentdoor.FrameStdout, []byte("81a4 5 1700000000\tdemo.bin\x00"))
				fs.sendClose(0, "")
			}()
		}
		return fs, nil
	})

	conn, cleanup := startTestBridge(t, opener, DefaultMaxData)
	defer cleanup()

	const rid uint32 = 3
	_ = WritePacket(conn, Packet{Command: CmdOPEN, Arg0: rid, Data: []byte("sync:\x00")}, false)
	okay, err := ReadPacket(conn, false)
	if err != nil || okay.Command != CmdOKAY {
		t.Fatalf("sync OPEN failed: %v %+v", err, okay)
	}
	lid := okay.Arg0

	sendSync := func(data []byte) {
		if err := WritePacket(conn, Packet{Command: CmdWRTE, Arg0: rid, Arg1: lid, Data: data}, false); err != nil {
			t.Fatal(err)
		}
	}
	readSyncN := func(n int) []byte {
		var buf bytes.Buffer
		for buf.Len() < n {
			pkt, err := ReadPacket(conn, false)
			if err != nil {
				t.Fatal(err)
			}
			switch pkt.Command {
			case CmdOKAY:
			case CmdWRTE:
				buf.Write(pkt.Data)
				_ = WritePacket(conn, Packet{Command: CmdOKAY, Arg0: rid, Arg1: lid}, false)
			default:
				t.Fatalf("unexpected pkt %s while reading sync reply", CommandName(pkt.Command))
			}
		}
		return buf.Bytes()
	}

	// 1. SEND /tmp/demo.bin
	var sendMsg bytes.Buffer
	spec := "/tmp/demo.bin,33188"
	sendMsg.WriteString("SEND")
	_ = binary.Write(&sendMsg, binary.LittleEndian, uint32(len(spec)))
	sendMsg.WriteString(spec)
	sendMsg.WriteString("DATA")
	_ = binary.Write(&sendMsg, binary.LittleEndian, uint32(5))
	sendMsg.WriteString("hello")
	sendMsg.WriteString("DONE")
	_ = binary.Write(&sendMsg, binary.LittleEndian, uint32(1700000000))
	sendSync(sendMsg.Bytes())
	reply := readSyncN(8)
	if string(reply[:4]) != "OKAY" {
		t.Fatalf("SEND expected OKAY, got %q", string(reply))
	}

	// 2. STAT existing & missing
	var statMsg bytes.Buffer
	statMsg.WriteString("STAT")
	_ = binary.Write(&statMsg, binary.LittleEndian, uint32(len("/tmp/demo.bin")))
	statMsg.WriteString("/tmp/demo.bin")
	sendSync(statMsg.Bytes())
	stReply := readSyncN(16)
	if string(stReply[:4]) != "STAT" || binary.LittleEndian.Uint32(stReply[4:8]) != 0x81a4 || binary.LittleEndian.Uint32(stReply[8:12]) != 5 {
		t.Fatalf("unexpected STAT reply: %x", stReply)
	}

	statMsg.Reset()
	statMsg.WriteString("STAT")
	_ = binary.Write(&statMsg, binary.LittleEndian, uint32(len("/tmp/missing")))
	statMsg.WriteString("/tmp/missing")
	sendSync(statMsg.Bytes())
	stMissing := readSyncN(16)
	if string(stMissing[:4]) != "STAT" || binary.LittleEndian.Uint32(stMissing[4:8]) != 0 {
		t.Fatalf("missing STAT expected zero mode, got %x", stMissing)
	}

	// 3. RECV /tmp/demo.bin
	var recvMsg bytes.Buffer
	recvMsg.WriteString("RECV")
	_ = binary.Write(&recvMsg, binary.LittleEndian, uint32(len("/tmp/demo.bin")))
	recvMsg.WriteString("/tmp/demo.bin")
	sendSync(recvMsg.Bytes())
	recvReply := readSyncN(8 + 5 + 8)
	if string(recvReply[:4]) != "DATA" || string(recvReply[8:13]) != "hello" || string(recvReply[13:17]) != "DONE" {
		t.Fatalf("unexpected RECV reply: %x", recvReply)
	}

	// 4. LIST /tmp
	var listMsg bytes.Buffer
	listMsg.WriteString("LIST")
	_ = binary.Write(&listMsg, binary.LittleEndian, uint32(len("/tmp")))
	listMsg.WriteString("/tmp")
	sendSync(listMsg.Bytes())
	listReply := readSyncN(20 + len("demo.bin") + 20)
	if string(listReply[:4]) != "DENT" || string(listReply[20:28]) != "demo.bin" || string(listReply[28:32]) != "DONE" {
		t.Fatalf("unexpected LIST reply: %q", string(listReply))
	}

	// 5. QUIT
	sendSync([]byte("QUIT\x00\x00\x00\x00"))
	deadline := time.Now().Add(2 * time.Second)
	_ = conn.SetReadDeadline(deadline)
	for {
		pkt, err := ReadPacket(conn, false)
		if err != nil {
			t.Fatal(err)
		}
		if pkt.Command == CmdCLSE {
			break
		}
	}
}

func TestForwardConnectSuccessAndRefusal(t *testing.T) {
	opener := fakeOpener(func(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
		if req.Op != "forward" {
			return nil, errors.New("expected forward op")
		}
		fs := newFakeStream(req)
		if req.Target == "tcp:9999" {
			go fs.sendClose(1, "connect refused")
			return fs, nil
		}
		// Connect succeeded -> empty STDOUT first.
		fs.send(agentdoor.FrameStdout, nil)
		fs.onStdin = func(b []byte) {
			fs.send(agentdoor.FrameStdout, append([]byte("fwd:"), b...))
		}
		return fs, nil
	})

	conn, cleanup := startTestBridge(t, opener, DefaultMaxData)
	defer cleanup()

	// Refused port -> CLSE(0, rid)
	_ = WritePacket(conn, Packet{Command: CmdOPEN, Arg0: 10, Data: []byte("tcp:9999\x00")}, false)
	pkt, err := ReadPacket(conn, false)
	if err != nil || pkt.Command != CmdCLSE || pkt.Arg0 != 0 || pkt.Arg1 != 10 {
		t.Fatalf("expected CLSE(0,10) for refused forward, got %v %+v", err, pkt)
	}

	// Accepted localabstract -> OKAY + bidirectional echo
	_ = WritePacket(conn, Packet{Command: CmdOPEN, Arg0: 11, Data: []byte("localabstract:scrcpy\x00")}, false)
	okay, err := ReadPacket(conn, false)
	if err != nil || okay.Command != CmdOKAY || okay.Arg1 != 11 {
		t.Fatalf("expected OKAY for localabstract, got %v %+v", err, okay)
	}
	lid := okay.Arg0

	_ = WritePacket(conn, Packet{Command: CmdWRTE, Arg0: 11, Arg1: lid, Data: []byte("ping")}, false)
	for {
		p, err := ReadPacket(conn, false)
		if err != nil {
			t.Fatal(err)
		}
		if p.Command == CmdOKAY {
			continue
		}
		if p.Command != CmdWRTE || string(p.Data) != "fwd:ping" {
			t.Fatalf("unexpected forward reply: %s %q", CommandName(p.Command), string(p.Data))
		}
		break
	}
	_ = WritePacket(conn, Packet{Command: CmdCLSE, Arg0: 11, Arg1: lid}, false)
}
