package agentdoor

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"time"
)

// ServeUnix exposes the Hub on a local-only Unix domain socket for `layer phone`.
//
// Security model:
//   - Every accepted connection is checked with kernel-verified SO_PEERCRED.
//   - If allowedUIDs is non-empty, only UIDs in allowedUIDs (plus os.Getuid()
//     and root uid 0) may connect; the socket mode is set to 0o666 so the owner
//     (e.g. jmandel, uid 1000) can immediately talk to the `layer` system service
//     even without re-logging in for supplementary group refresh, while every
//     other local user is rejected by SO_PEERCRED before a single byte is read.
//   - If allowedUIDs is empty, only os.Getuid() (and root) may connect and the
//     socket mode is 0o600.
func (h *Hub) ServeUnix(ctx context.Context, sockPath string, allowedUIDs []int) error {
	if err := os.MkdirAll(filepath.Dir(sockPath), 0o755); err != nil {
		return err
	}
	_ = os.Remove(sockPath)
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		return err
	}
	mode := os.FileMode(0o600)
	if len(allowedUIDs) > 0 {
		mode = 0o666
	}
	if err := os.Chmod(sockPath, mode); err != nil {
		ln.Close()
		_ = os.Remove(sockPath)
		return err
	}

	allow := map[int]bool{
		os.Getuid(): true,
		0:           true,
	}
	for _, uid := range allowedUIDs {
		if uid >= 0 {
			allow[uid] = true
		}
	}

	go func() {
		<-ctx.Done()
		ln.Close()
	}()

	defer func() {
		ln.Close()
		_ = os.Remove(sockPath)
	}()

	for {
		c, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		go h.handleLocalConn(ctx, c, allow)
	}
}

func (h *Hub) handleLocalConn(ctx context.Context, conn net.Conn, allow map[int]bool) {
	defer conn.Close()
	uc, ok := conn.(*net.UnixConn)
	if !ok {
		return
	}
	uid, err := peerUID(uc)
	if err != nil || !allow[uid] {
		h.logf("agent-door unix rejected uid=%d err=%v", uid, err)
		return
	}

	br := bufio.NewReader(conn)
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	line, err := br.ReadBytes('\n')
	_ = conn.SetReadDeadline(time.Time{})
	if err != nil {
		return
	}
	var req LocalControlReq
	if err := json.Unmarshal(line, &req); err != nil {
		writeLocalResp(conn, LocalControlResp{OK: false, Error: "invalid request: " + err.Error()})
		return
	}

	switch req.Action {
	case "status":
		var devs []DeviceInfo
		if req.Probe {
			devs = h.DevicesProbed(ctx)
		} else {
			devs = h.Devices()
		}
		writeLocalResp(conn, LocalControlResp{OK: true, Devices: devs})
		return
	case "open":
		if req.Req == nil || req.Req.Op == "" {
			writeLocalResp(conn, LocalControlResp{OK: false, Error: "missing req.op"})
			return
		}
		sess, err := h.Resolve(req.Device)
		if err != nil {
			writeLocalResp(conn, LocalControlResp{OK: false, Error: err.Error()})
			return
		}
		streamCtx, cancel := context.WithCancel(ctx)
		defer cancel()
		st, err := sess.OpenStream(streamCtx, *req.Req)
		if err != nil {
			writeLocalResp(conn, LocalControlResp{OK: false, Error: err.Error()})
			return
		}
		defer st.Close()

		if err := writeLocalResp(conn, LocalControlResp{
			OK:         true,
			DeviceID:   sess.DeviceID(),
			DeviceName: sess.DeviceName(),
		}); err != nil {
			st.Cancel()
			return
		}

		// Pump CLI -> phone (STDIN / STDIN_EOF / CANCEL).
		cliDone := make(chan struct{})
		go func() {
			defer close(cliDone)
			for {
				f, err := ReadFrame(br)
				if err != nil {
					if !errors.Is(err, io.EOF) {
						st.Cancel()
					} else {
						// Local client closed its connection prematurely; cancel remote stream
						// if it hasn't closed yet.
						st.Cancel()
					}
					return
				}
				switch f.Type {
				case FrameStdin:
					if err := st.WriteStdin(f.Payload); err != nil {
						return
					}
				case FrameStdinEOF:
					_ = st.CloseStdin()
				case FrameCancel:
					st.Cancel()
					return
				}
			}
		}()

		// Pump phone -> CLI (STDOUT / STDERR / CLOSE).
		for f := range st.Events() {
			f.StreamID = 1
			if err := WriteFrame(conn, f); err != nil {
				st.Cancel()
				return
			}
			if f.Type == FrameClose {
				return
			}
		}
	default:
		writeLocalResp(conn, LocalControlResp{OK: false, Error: fmt.Sprintf("unknown action %q", req.Action)})
	}
}

func writeLocalResp(w io.Writer, resp LocalControlResp) error {
	b, err := json.Marshal(resp)
	if err != nil {
		return err
	}
	_, err = w.Write(append(b, '\n'))
	return err
}
