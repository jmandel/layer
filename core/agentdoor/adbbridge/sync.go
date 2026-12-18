package adbbridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"strconv"
	"strings"

	"personal-layer/core/agentdoor"
)

// ADB sync v1 protocol limits (AOSP file_sync_protocol.h).
const (
	syncDataMax = 64 * 1024
	syncPathMax = 1024
)

func (t *transport) handleSync(remoteID uint32) {
	adbSt, err := t.acceptOpen(remoteID)
	if err != nil {
		return
	}
	defer adbSt.Close()

	var hdr [8]byte
	for {
		if _, err := io.ReadFull(adbSt, hdr[:]); err != nil {
			return
		}
		cmd := string(hdr[0:4])
		arg := binary.LittleEndian.Uint32(hdr[4:8])
		t.srv.logf("adb sync: %s arg=%d", cmd, arg)

		switch cmd {
		case "QUIT":
			return

		case "STAT":
			path, err := readSyncString(adbSt, arg)
			if err != nil {
				return
			}
			mode, size, mtime := syncStat(t.ctx, t.srv.Opener, path)
			var resp [16]byte
			copy(resp[0:4], "STAT")
			binary.LittleEndian.PutUint32(resp[4:8], mode)
			binary.LittleEndian.PutUint32(resp[8:12], size)
			binary.LittleEndian.PutUint32(resp[12:16], mtime)
			if _, err := adbSt.Write(resp[:]); err != nil {
				return
			}

		case "LIST":
			path, err := readSyncString(adbSt, arg)
			if err != nil {
				return
			}
			if err := syncList(t.ctx, t.srv.Opener, adbSt, path); err != nil {
				return
			}

		case "SEND":
			spec, err := readSyncString(adbSt, arg)
			if err != nil {
				return
			}
			if err := syncSend(t.ctx, t.srv.Opener, adbSt, spec); err != nil {
				return
			}

		case "RECV":
			path, err := readSyncString(adbSt, arg)
			if err != nil {
				return
			}
			if err := syncRecv(t.ctx, t.srv.Opener, adbSt, path); err != nil {
				return
			}

		default:
			_ = writeSyncFail(adbSt, "unsupported sync command: "+cmd)
			return
		}
	}
}

func readSyncString(r io.Reader, n uint32) (string, error) {
	if n > syncPathMax*4 {
		return "", fmt.Errorf("sync path too long: %d", n)
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(r, buf); err != nil {
		return "", err
	}
	return string(buf), nil
}

func writeSyncFail(w io.Writer, msg string) error {
	if len(msg) > 1024 {
		msg = msg[:1024]
	}
	buf := make([]byte, 8+len(msg))
	copy(buf[0:4], "FAIL")
	binary.LittleEndian.PutUint32(buf[4:8], uint32(len(msg)))
	copy(buf[8:], msg)
	_, err := w.Write(buf)
	return err
}

func writeSyncOkay(w io.Writer) error {
	var buf [8]byte
	copy(buf[0:4], "OKAY")
	_, err := w.Write(buf[:])
	return err
}

// shellQuote single-quotes s for POSIX /bin/sh and Android /system/bin/sh (mksh).
func shellQuote(s string) string {
	return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'"
}

func runExecCapture(ctx context.Context, opener Opener, command string) ([]byte, int, error) {
	st, err := opener.Open(ctx, agentdoor.ReqOpenPayload{
		Op:      "exec",
		Command: command,
	})
	if err != nil {
		return nil, 255, err
	}
	defer st.Close()
	_ = st.CloseStdin()

	var out bytes.Buffer
	for {
		f, err := st.ReadFrame()
		if err != nil {
			return out.Bytes(), 255, err
		}
		switch f.Type {
		case agentdoor.FrameStdout:
			out.Write(f.Payload)
		case agentdoor.FrameClose:
			var cp agentdoor.ClosePayload
			if err := json.Unmarshal(f.Payload, &cp); err != nil {
				return out.Bytes(), 255, err
			}
			return out.Bytes(), cp.Exit, nil
		}
	}
}

// syncStat runs lstat via `stat -c '%f %s %Y'` (supported by both GNU coreutils and Android toybox).
// Non-existent files return (0, 0, 0) per ADB STAT v1 convention.
func syncStat(ctx context.Context, opener Opener, path string) (mode, size, mtime uint32) {
	if path == "" || strings.IndexByte(path, 0) >= 0 {
		return 0, 0, 0
	}
	out, exit, err := runExecCapture(ctx, opener, "stat -c '%f %s %Y' -- "+shellQuote(path)+" 2>/dev/null")
	if err != nil || exit != 0 {
		return 0, 0, 0
	}
	return parseStatTriple(string(out))
}

func parseStatTriple(s string) (mode, size, mtime uint32) {
	fields := strings.Fields(s)
	if len(fields) < 3 {
		return 0, 0, 0
	}
	m, err1 := strconv.ParseUint(fields[0], 16, 32)
	sz, err2 := strconv.ParseUint(fields[1], 10, 64)
	mt, err3 := strconv.ParseUint(fields[2], 10, 64)
	if err1 != nil || err2 != nil || err3 != nil {
		return 0, 0, 0
	}
	return uint32(m), uint32(sz), uint32(mt)
}

func syncList(ctx context.Context, opener Opener, w io.Writer, dir string) error {
	if dir != "" && strings.IndexByte(dir, 0) < 0 {
		q := shellQuote(dir)
		script := "d=" + q + `; [ -d "$d" ] || exit 0; ` +
			`for p in "$d"/. "$d"/.. "$d"/* "$d"/.[!.]* "$d"/..?*; do ` +
			`[ -e "$p" ] || [ -L "$p" ] || continue; ` +
			`st=$(stat -c '%f %s %Y' -- "$p" 2>/dev/null) || continue; ` +
			`printf '%s\t%s\0' "$st" "${p##*/}"; done`
		out, _, err := runExecCapture(ctx, opener, script)
		if err == nil && len(out) > 0 {
			for _, rec := range bytes.Split(out, []byte{0}) {
				if len(rec) == 0 {
					continue
				}
				tab := bytes.IndexByte(rec, '\t')
				if tab < 0 {
					continue
				}
				mode, size, mtime := parseStatTriple(string(rec[:tab]))
				name := rec[tab+1:]
				buf := make([]byte, 20+len(name))
				copy(buf[0:4], "DENT")
				binary.LittleEndian.PutUint32(buf[4:8], mode)
				binary.LittleEndian.PutUint32(buf[8:12], size)
				binary.LittleEndian.PutUint32(buf[12:16], mtime)
				binary.LittleEndian.PutUint32(buf[16:20], uint32(len(name)))
				copy(buf[20:], name)
				if _, err := w.Write(buf); err != nil {
					return err
				}
			}
		}
	}
	var done [20]byte
	copy(done[0:4], "DONE")
	_, err := w.Write(done[:])
	return err
}

func syncSend(ctx context.Context, opener Opener, rw io.ReadWriter, spec string) error {
	comma := strings.LastIndexByte(spec, ',')
	if comma <= 0 {
		_ = drainSyncSend(rw)
		return writeSyncFail(rw, "invalid SEND spec")
	}
	remotePath := spec[:comma]
	modeVal, err := strconv.ParseUint(spec[comma+1:], 10, 32)
	if err != nil {
		_ = drainSyncSend(rw)
		return writeSyncFail(rw, "invalid SEND mode")
	}

	door, openErr := opener.Open(ctx, agentdoor.ReqOpenPayload{
		Op:   "push",
		Path: remotePath,
		Mode: uint32(modeVal) & 0o777,
	})
	if openErr != nil {
		_ = drainSyncSend(rw)
		return writeSyncFail(rw, openErr.Error())
	}
	defer door.Close()

	var hdr [8]byte
	var writeErr error
	for {
		if _, err := io.ReadFull(rw, hdr[:]); err != nil {
			_ = door.Cancel()
			return err
		}
		chunkCmd := string(hdr[0:4])
		n := binary.LittleEndian.Uint32(hdr[4:8])
		switch chunkCmd {
		case "DATA":
			if n > syncDataMax*2 {
				_ = door.Cancel()
				return fmt.Errorf("sync DATA chunk too large: %d", n)
			}
			buf := make([]byte, n)
			if n > 0 {
				if _, err := io.ReadFull(rw, buf); err != nil {
					_ = door.Cancel()
					return err
				}
				if writeErr == nil {
					writeErr = door.WriteStdin(buf)
				}
			}
		case "DONE":
			// hdr[4:8] is mtime; close stdin and await push result.
			if writeErr == nil {
				writeErr = door.CloseStdin()
			}
			var cp agentdoor.ClosePayload
			var closeErr error
			for {
				f, err := door.ReadFrame()
				if err != nil {
					closeErr = err
					break
				}
				if f.Type == agentdoor.FrameClose {
					if err := json.Unmarshal(f.Payload, &cp); err != nil {
						closeErr = err
					}
					break
				}
			}
			if cp.Error != "" {
				return writeSyncFail(rw, cp.Error)
			}
			if writeErr != nil {
				return writeSyncFail(rw, writeErr.Error())
			}
			if closeErr != nil {
				return writeSyncFail(rw, closeErr.Error())
			}
			if cp.Exit != 0 {
				return writeSyncFail(rw, fmt.Sprintf("push failed (exit %d)", cp.Exit))
			}
			return writeSyncOkay(rw)
		default:
			_ = door.Cancel()
			return writeSyncFail(rw, "unexpected sync SEND packet: "+chunkCmd)
		}
	}
}

func drainSyncSend(r io.Reader) error {
	var hdr [8]byte
	for {
		if _, err := io.ReadFull(r, hdr[:]); err != nil {
			return err
		}
		cmd := string(hdr[0:4])
		n := binary.LittleEndian.Uint32(hdr[4:8])
		if cmd == "DONE" {
			return nil
		}
		if cmd != "DATA" || n > syncDataMax*2 {
			return fmt.Errorf("unexpected sync packet %q", cmd)
		}
		if n > 0 {
			if _, err := io.CopyN(io.Discard, r, int64(n)); err != nil {
				return err
			}
		}
	}
}

func syncRecv(ctx context.Context, opener Opener, w io.Writer, path string) error {
	door, err := opener.Open(ctx, agentdoor.ReqOpenPayload{
		Op:   "pull",
		Path: path,
	})
	if err != nil {
		return writeSyncFail(w, err.Error())
	}
	defer door.Close()

	for {
		f, err := door.ReadFrame()
		if err != nil {
			return writeSyncFail(w, err.Error())
		}
		switch f.Type {
		case agentdoor.FrameStdout:
			data := f.Payload
			for len(data) > 0 {
				n := len(data)
				if n > syncDataMax {
					n = syncDataMax
				}
				buf := make([]byte, 8+n)
				copy(buf[0:4], "DATA")
				binary.LittleEndian.PutUint32(buf[4:8], uint32(n))
				copy(buf[8:], data[:n])
				if _, err := w.Write(buf); err != nil {
					_ = door.Cancel()
					return err
				}
				data = data[n:]
			}
		case agentdoor.FrameClose:
			var cp agentdoor.ClosePayload
			if err := json.Unmarshal(f.Payload, &cp); err != nil {
				return writeSyncFail(w, "malformed close frame")
			}
			if cp.Exit != 0 || cp.Error != "" {
				msg := cp.Error
				if msg == "" {
					msg = fmt.Sprintf("pull failed (exit %d)", cp.Exit)
				}
				return writeSyncFail(w, msg)
			}
			var done [8]byte
			copy(done[0:4], "DONE")
			_, err := w.Write(done[:])
			return err
		}
	}
}
