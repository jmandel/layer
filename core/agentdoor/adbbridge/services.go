package adbbridge

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"strconv"
	"strings"
	"sync/atomic"

	"personal-layer/core/agentdoor"
)

// ADB shell_v2 packet IDs (AOSP shell_protocol.h).
const (
	shellV2Stdin            byte = 0
	shellV2Stdout           byte = 1
	shellV2Stderr           byte = 2
	shellV2Exit             byte = 3
	shellV2CloseStdin       byte = 4
	shellV2WindowSizeChange byte = 5

	shellV2MaxChunk = 64*1024 - 5
)

func (t *transport) handleOpen(remoteID uint32, service string) {
	t.srv.logf("adb open: %s", service)

	switch {
	case strings.HasPrefix(service, "shell,") || strings.HasPrefix(service, "shell:"):
		isV2, cmd, ok := parseShellService(service)
		if !ok {
			t.refuseOpen(remoteID)
			return
		}
		if isV2 {
			t.handleShellV2(remoteID, cmd)
		} else {
			t.handleShellV1(remoteID, cmd)
		}

	case strings.HasPrefix(service, "exec:"):
		t.handleExec(remoteID, strings.TrimPrefix(service, "exec:"))

	case service == "sync:":
		t.handleSync(remoteID)

	case strings.HasPrefix(service, "tcp:"), strings.HasPrefix(service, "localabstract:"):
		t.handleForward(remoteID, service)

	default:
		t.srv.logf("adb unsupported service: %s", service)
		t.refuseOpen(remoteID)
	}
}

func (t *transport) refuseOpen(remoteID uint32) {
	_ = t.sendPacket(Packet{Command: CmdCLSE, Arg0: 0, Arg1: remoteID})
}

func (t *transport) acceptOpen(remoteID uint32) (*adbStream, error) {
	st := t.registerStream(remoteID)
	if err := t.sendPacket(Packet{Command: CmdOKAY, Arg0: st.localID, Arg1: remoteID}); err != nil {
		st.abortLocal()
		t.removeStream(st.localID)
		return nil, err
	}
	return st, nil
}

// parseShellService parses "shell:<cmd>" and "shell,<arg1>,<arg2>:<cmd>".
func parseShellService(service string) (isV2 bool, cmd string, ok bool) {
	colon := strings.IndexByte(service, ':')
	if colon < 0 {
		return false, "", false
	}
	header := service[:colon]
	cmd = service[colon+1:]
	if header == "shell" {
		return false, cmd, true
	}
	if !strings.HasPrefix(header, "shell,") {
		return false, "", false
	}
	for _, arg := range strings.Split(header[len("shell,"):], ",") {
		if arg == "v2" {
			isV2 = true
		}
	}
	return isV2, cmd, true
}

func execPayloadForShell(cmd string) agentdoor.ReqOpenPayload {
	if cmd == "" {
		// Interactive shell with no command string.
		return agentdoor.ReqOpenPayload{Op: "exec", Command: "exec sh"}
	}
	return agentdoor.ReqOpenPayload{Op: "exec", Command: cmd}
}

func (t *transport) handleShellV2(remoteID uint32, cmd string) {
	door, err := t.srv.Opener.Open(t.ctx, execPayloadForShell(cmd))
	if err != nil {
		t.srv.reportDoorError(err)
		t.refuseOpen(remoteID)
		return
	}
	defer door.Close()

	adbSt, err := t.acceptOpen(remoteID)
	if err != nil {
		_ = door.Cancel()
		return
	}
	defer adbSt.Close()

	var doorDone atomic.Bool
	go func() {
		var hdr [5]byte
		for {
			if _, err := io.ReadFull(adbSt, hdr[:]); err != nil {
				if !doorDone.Load() {
					_ = door.Cancel()
				}
				return
			}
			id := hdr[0]
			n := binary.LittleEndian.Uint32(hdr[1:5])
			if n > MaxPacketPayload {
				if !doorDone.Load() {
					_ = door.Cancel()
				}
				return
			}
			var payload []byte
			if n > 0 {
				payload = make([]byte, n)
				if _, err := io.ReadFull(adbSt, payload); err != nil {
					if !doorDone.Load() {
						_ = door.Cancel()
					}
					return
				}
			}
			switch id {
			case shellV2Stdin:
				if len(payload) > 0 {
					if err := door.WriteStdin(payload); err != nil {
						return
					}
				}
			case shellV2CloseStdin:
				_ = door.CloseStdin()
			case shellV2WindowSizeChange:
				// Helper executes without a PTY; ignore resize notifications.
			}
		}
	}()

	for {
		f, err := door.ReadFrame()
		if err != nil {
			doorDone.Store(true)
			t.srv.reportDoorError(err)
			_ = writeShellV2Packet(adbSt, shellV2Exit, []byte{255})
			return
		}
		switch f.Type {
		case agentdoor.FrameStdout:
			if len(f.Payload) > 0 {
				if err := writeShellV2Packet(adbSt, shellV2Stdout, f.Payload); err != nil {
					doorDone.Store(true)
					_ = door.Cancel()
					return
				}
			}
		case agentdoor.FrameStderr:
			if len(f.Payload) > 0 {
				if err := writeShellV2Packet(adbSt, shellV2Stderr, f.Payload); err != nil {
					doorDone.Store(true)
					_ = door.Cancel()
					return
				}
			}
		case agentdoor.FrameClose:
			doorDone.Store(true)
			var cp agentdoor.ClosePayload
			if err := json.Unmarshal(f.Payload, &cp); err != nil {
				cp = agentdoor.ClosePayload{Exit: 255}
			}
			if cp.Error != "" && cp.Exit != 0 {
				_ = writeShellV2Packet(adbSt, shellV2Stderr, []byte(cp.Error+"\n"))
			}
			_ = writeShellV2Packet(adbSt, shellV2Exit, []byte{byte(cp.Exit & 0xff)})
			return
		}
	}
}

func writeShellV2Packet(w io.Writer, id byte, payload []byte) error {
	if len(payload) == 0 {
		var hdr [5]byte
		hdr[0] = id
		_, err := w.Write(hdr[:])
		return err
	}
	for len(payload) > 0 {
		n := len(payload)
		if n > shellV2MaxChunk {
			n = shellV2MaxChunk
		}
		buf := make([]byte, 5+n)
		buf[0] = id
		binary.LittleEndian.PutUint32(buf[1:5], uint32(n))
		copy(buf[5:], payload[:n])
		if _, err := w.Write(buf); err != nil {
			return err
		}
		payload = payload[n:]
	}
	return nil
}

func (t *transport) handleShellV1(remoteID uint32, cmd string) {
	t.runRawExec(remoteID, execPayloadForShell(cmd), true)
}

func (t *transport) handleExec(remoteID uint32, cmd string) {
	// ADB exec: carries raw binary stdout only (stderr discarded so binary streams stay clean).
	t.runRawExec(remoteID, execPayloadForShell(cmd), false)
}

func (t *transport) runRawExec(remoteID uint32, req agentdoor.ReqOpenPayload, mergeStderr bool) {
	door, err := t.srv.Opener.Open(t.ctx, req)
	if err != nil {
		t.srv.reportDoorError(err)
		t.refuseOpen(remoteID)
		return
	}
	defer door.Close()

	adbSt, err := t.acceptOpen(remoteID)
	if err != nil {
		_ = door.Cancel()
		return
	}
	defer adbSt.Close()

	var doorDone atomic.Bool
	go func() {
		buf := make([]byte, agentdoor.StreamChunkSize)
		for {
			n, rerr := adbSt.Read(buf)
			if n > 0 {
				if werr := door.WriteStdin(buf[:n]); werr != nil {
					return
				}
			}
			if rerr != nil {
				if !doorDone.Load() {
					_ = door.Cancel()
				}
				return
			}
		}
	}()

	for {
		f, err := door.ReadFrame()
		if err != nil {
			doorDone.Store(true)
			t.srv.reportDoorError(err)
			return
		}
		switch f.Type {
		case agentdoor.FrameStdout:
			if len(f.Payload) > 0 {
				if _, err := adbSt.Write(f.Payload); err != nil {
					doorDone.Store(true)
					_ = door.Cancel()
					return
				}
			}
		case agentdoor.FrameStderr:
			if mergeStderr && len(f.Payload) > 0 {
				if _, err := adbSt.Write(f.Payload); err != nil {
					doorDone.Store(true)
					_ = door.Cancel()
					return
				}
			}
		case agentdoor.FrameClose:
			doorDone.Store(true)
			return
		}
	}
}

func validateForwardTarget(target string) error {
	if strings.HasPrefix(target, "tcp:") {
		portStr := strings.TrimPrefix(target, "tcp:")
		if portStr == "" {
			return fmt.Errorf("missing tcp port")
		}
		for i := 0; i < len(portStr); i++ {
			if portStr[i] < '0' || portStr[i] > '9' {
				return fmt.Errorf("invalid tcp port %q", portStr)
			}
		}
		port, err := strconv.Atoi(portStr)
		if err != nil || port < 1 || port > 65535 {
			return fmt.Errorf("tcp port out of range: %q", portStr)
		}
		return nil
	}
	if strings.HasPrefix(target, "localabstract:") {
		name := strings.TrimPrefix(target, "localabstract:")
		if name == "" || strings.IndexByte(name, 0) >= 0 {
			return fmt.Errorf("invalid localabstract target %q", target)
		}
		return nil
	}
	return fmt.Errorf("unsupported forward target %q", target)
}

func (t *transport) handleForward(remoteID uint32, target string) {
	if err := validateForwardTarget(target); err != nil {
		t.refuseOpen(remoteID)
		return
	}

	door, err := t.srv.Opener.Open(t.ctx, agentdoor.ReqOpenPayload{
		Op:     "forward",
		Target: target,
	})
	if err != nil {
		t.srv.reportDoorError(err)
		t.refuseOpen(remoteID)
		return
	}
	defer door.Close()

	// Wait for the helper's first frame: empty (or data-bearing) FrameStdout
	// confirms connect succeeded; FrameClose means connect failed.
	first, err := door.ReadFrame()
	if err != nil {
		t.srv.reportDoorError(err)
		t.refuseOpen(remoteID)
		return
	}
	if first.Type != agentdoor.FrameStdout {
		t.refuseOpen(remoteID)
		return
	}

	adbSt, err := t.acceptOpen(remoteID)
	if err != nil {
		_ = door.Cancel()
		return
	}
	defer adbSt.Close()

	if len(first.Payload) > 0 {
		if _, err := adbSt.Write(first.Payload); err != nil {
			_ = door.Cancel()
			return
		}
	}

	var doorDone atomic.Bool
	go func() {
		buf := make([]byte, agentdoor.StreamChunkSize)
		for {
			n, rerr := adbSt.Read(buf)
			if n > 0 {
				if werr := door.WriteStdin(buf[:n]); werr != nil {
					return
				}
			}
			if rerr != nil {
				if !doorDone.Load() {
					_ = door.Cancel()
				}
				return
			}
		}
	}()

	for {
		f, err := door.ReadFrame()
		if err != nil {
			doorDone.Store(true)
			t.srv.reportDoorError(err)
			return
		}
		switch f.Type {
		case agentdoor.FrameStdout:
			if len(f.Payload) > 0 {
				if _, err := adbSt.Write(f.Payload); err != nil {
					doorDone.Store(true)
					_ = door.Cancel()
					return
				}
			}
		case agentdoor.FrameClose:
			doorDone.Store(true)
			return
		}
	}
}
