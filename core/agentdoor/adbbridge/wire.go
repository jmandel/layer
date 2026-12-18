package adbbridge

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
)

// ADB transport protocol commands (little-endian ASCII).
const (
	CmdSYNC uint32 = 0x434e5953 // "SYNC"
	CmdCNXN uint32 = 0x4e584e43 // "CNXN"
	CmdAUTH uint32 = 0x48545541 // "AUTH"
	CmdOPEN uint32 = 0x4e45504f // "OPEN"
	CmdOKAY uint32 = 0x59414b4f // "OKAY"
	CmdCLSE uint32 = 0x45534c43 // "CLSE"
	CmdWRTE uint32 = 0x45545257 // "WRTE"
	CmdSTLS uint32 = 0x534c5453 // "STLS"
)

// ADB transport protocol versions and payload sizing.
const (
	Version1            uint32 = 0x01000000
	VersionSkipChecksum uint32 = 0x01000001

	DefaultMaxData   uint32 = 256 * 1024 // 256 KiB per WRTE chunk
	MinMaxData       uint32 = 4096
	MaxPacketPayload uint32 = 1 << 20 // 1 MiB ceiling (AOSP MAX_PAYLOAD)
)

// Packet is one ADB transport message: 24-byte little-endian header + payload.
type Packet struct {
	Command uint32
	Arg0    uint32
	Arg1    uint32
	Data    []byte
}

// Checksum computes the ADB v1 payload checksum (unsigned byte sum).
func Checksum(data []byte) uint32 {
	var sum uint32
	for _, b := range data {
		sum += uint32(b)
	}
	return sum
}

// CommandName formats a 4-byte ADB command code for logs and errors.
func CommandName(cmd uint32) string {
	var b [4]byte
	binary.LittleEndian.PutUint32(b[:], cmd)
	for _, c := range b {
		if c < 0x20 || c > 0x7e {
			return fmt.Sprintf("0x%08x", cmd)
		}
	}
	return string(b[:])
}

// WritePacket writes p as a 24-byte ADB header followed by p.Data.
func WritePacket(w io.Writer, p Packet, withChecksum bool) error {
	if uint32(len(p.Data)) > MaxPacketPayload {
		return fmt.Errorf("adb packet payload %d exceeds max %d", len(p.Data), MaxPacketPayload)
	}
	var hdr [24]byte
	var csum uint32
	if withChecksum {
		csum = Checksum(p.Data)
	}
	binary.LittleEndian.PutUint32(hdr[0:4], p.Command)
	binary.LittleEndian.PutUint32(hdr[4:8], p.Arg0)
	binary.LittleEndian.PutUint32(hdr[8:12], p.Arg1)
	binary.LittleEndian.PutUint32(hdr[12:16], uint32(len(p.Data)))
	binary.LittleEndian.PutUint32(hdr[16:20], csum)
	binary.LittleEndian.PutUint32(hdr[20:24], p.Command^0xffffffff)

	if _, err := w.Write(hdr[:]); err != nil {
		return err
	}
	if len(p.Data) > 0 {
		if _, err := w.Write(p.Data); err != nil {
			return err
		}
	}
	return nil
}

// ReadPacket reads one ADB transport message from r and validates its magic
// (and payload checksum when verifyChecksum is true).
func ReadPacket(r io.Reader, verifyChecksum bool) (Packet, error) {
	var hdr [24]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Packet{}, err
	}
	cmd := binary.LittleEndian.Uint32(hdr[0:4])
	arg0 := binary.LittleEndian.Uint32(hdr[4:8])
	arg1 := binary.LittleEndian.Uint32(hdr[8:12])
	length := binary.LittleEndian.Uint32(hdr[12:16])
	csum := binary.LittleEndian.Uint32(hdr[16:20])
	magic := binary.LittleEndian.Uint32(hdr[20:24])

	if magic != cmd^0xffffffff {
		return Packet{}, fmt.Errorf("adb bad magic for %s: got 0x%08x want 0x%08x", CommandName(cmd), magic, cmd^0xffffffff)
	}
	if length > MaxPacketPayload {
		return Packet{}, fmt.Errorf("adb payload length %d exceeds max %d", length, MaxPacketPayload)
	}
	var data []byte
	if length > 0 {
		data = make([]byte, length)
		if _, err := io.ReadFull(r, data); err != nil {
			return Packet{}, err
		}
	}
	if verifyChecksum && Checksum(data) != csum {
		return Packet{}, fmt.Errorf("adb checksum mismatch for %s", CommandName(cmd))
	}
	return Packet{
		Command: cmd,
		Arg0:    arg0,
		Arg1:    arg1,
		Data:    data,
	}, nil
}

// ValidateListenAddr enforces loopback-only binding (127.0.0.1 / ::1 / localhost)
// unless unsafeBind is explicitly true.
func ValidateListenAddr(addr string, unsafeBind bool) error {
	host, portStr, err := net.SplitHostPort(strings.TrimSpace(addr))
	if err != nil {
		return fmt.Errorf("invalid --listen address %q: %w", addr, err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 0 || port > 65535 {
		return fmt.Errorf("invalid --listen port %q", portStr)
	}
	if unsafeBind {
		return nil
	}
	if host == "" {
		return errors.New("refusing to bind all interfaces (empty host); use 127.0.0.1:<port> or pass --unsafe-bind")
	}
	if strings.EqualFold(host, "localhost") {
		return nil
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return fmt.Errorf("refusing to bind non-loopback address %q (use 127.0.0.1 or ::1, or pass --unsafe-bind)", host)
	}
	return nil
}
