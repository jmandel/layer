package adbbridge

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"

	"personal-layer/core/agentdoor"
)

// Stream is one open bidirectional RPC stream over Layer's Remote Agent Door.
type Stream interface {
	WriteStdin(p []byte) error
	CloseStdin() error
	ReadFrame() (agentdoor.Frame, error)
	Cancel() error
	Close() error
}

// Opener opens multiplexed RPC streams to a target phone via Layer's Remote Agent Door.
type Opener interface {
	Open(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error)
}

// ClientOpener adapts an *agentdoor.Client targeting one specific device to Opener.
type ClientOpener struct {
	Client *agentdoor.Client
	Device string
}

// Open opens a new Layer Remote Agent Door stream to the configured device.
func (c *ClientOpener) Open(ctx context.Context, req agentdoor.ReqOpenPayload) (Stream, error) {
	return c.Client.Open(ctx, c.Device, req)
}

// DeviceProps holds the device banner fields advertised in the ADB CNXN response.
type DeviceProps struct {
	ProductName   string
	ProductModel  string
	ProductDevice string
}

// Banner formats the ADB device CNXN banner, advertising only features genuinely implemented.
func (p DeviceProps) Banner() string {
	clean := func(s, fallback string) string {
		s = strings.TrimSpace(s)
		s = strings.ReplaceAll(s, ";", "_")
		s = strings.ReplaceAll(s, "\r", "")
		s = strings.ReplaceAll(s, "\n", "")
		if s == "" {
			return fallback
		}
		return s
	}
	name := clean(p.ProductName, "layer")
	model := clean(p.ProductModel, name)
	dev := clean(p.ProductDevice, name)
	return fmt.Sprintf("device::ro.product.name=%s;ro.product.model=%s;ro.product.device=%s;features=shell_v2,cmd",
		name, model, dev)
}

// ProbeDeviceProps queries ro.product.* properties from the phone, falling back
// cleanly to fallbackName when getprop is unavailable (e.g. JVM tests).
func ProbeDeviceProps(ctx context.Context, opener Opener, fallbackName string) DeviceProps {
	props := DeviceProps{
		ProductName:   fallbackName,
		ProductModel:  fallbackName,
		ProductDevice: fallbackName,
	}
	st, err := opener.Open(ctx, agentdoor.ReqOpenPayload{
		Op:      "exec",
		Command: "if command -v getprop >/dev/null 2>&1; then getprop ro.product.name; getprop ro.product.model; getprop ro.product.device; fi",
	})
	if err != nil {
		return props
	}
	defer st.Close()
	_ = st.CloseStdin()

	var sb strings.Builder
	for {
		f, err := st.ReadFrame()
		if err != nil {
			break
		}
		if f.Type == agentdoor.FrameStdout {
			sb.Write(f.Payload)
		} else if f.Type == agentdoor.FrameClose {
			break
		}
	}
	lines := strings.Split(strings.TrimRight(sb.String(), "\r\n"), "\n")
	if len(lines) >= 1 && strings.TrimSpace(lines[0]) != "" {
		props.ProductName = strings.TrimSpace(lines[0])
	}
	if len(lines) >= 2 && strings.TrimSpace(lines[1]) != "" {
		props.ProductModel = strings.TrimSpace(lines[1])
	}
	if len(lines) >= 3 && strings.TrimSpace(lines[2]) != "" {
		props.ProductDevice = strings.TrimSpace(lines[2])
	}
	return props
}

// Server speaks the ADB device transport protocol over TCP, bridging ADB services
// onto a phone's Layer Remote Agent Door.
type Server struct {
	Opener      Opener
	Props       DeviceProps
	Logf        func(format string, args ...any)
	OnDoorError func(err error)
}

func (s *Server) logf(format string, args ...any) {
	if s.Logf != nil {
		s.Logf(format, args...)
	}
}

func (s *Server) reportDoorError(err error) {
	if err != nil && s.OnDoorError != nil {
		s.OnDoorError(err)
	}
}

// Serve accepts ADB transport connections on ln until ctx is cancelled or ln closes.
func (s *Server) Serve(ctx context.Context, ln net.Listener) error {
	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()

	var wg sync.WaitGroup
	defer wg.Wait()

	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		wg.Add(1)
		go func(c net.Conn) {
			defer wg.Done()
			_ = s.ServeConn(ctx, c)
		}(conn)
	}
}

// ServeConn handles one ADB TCP transport connection (from `adb connect`).
func (s *Server) ServeConn(ctx context.Context, conn net.Conn) error {
	defer conn.Close()
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}

	connCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() {
		<-connCtx.Done()
		_ = conn.Close()
	}()

	br := bufio.NewReaderSize(conn, 64*1024)

	// Wait for host CNXN. Initial packet is read with checksum unchecked because
	// modern adb v2 (0x01000001) sends 0 for CNXN checksum.
	pkt, err := ReadPacket(br, false)
	if err != nil {
		return err
	}
	if pkt.Command != CmdCNXN {
		return fmt.Errorf("adb expected CNXN, got %s", CommandName(pkt.Command))
	}

	version := VersionSkipChecksum
	if pkt.Arg0 < version {
		version = Version1
	}
	maxData := pkt.Arg1
	if maxData == 0 || maxData > DefaultMaxData {
		maxData = DefaultMaxData
	}
	if maxData < MinMaxData {
		maxData = MinMaxData
	}
	useChecksum := version < VersionSkipChecksum

	t := &transport{
		srv:         s,
		ctx:         connCtx,
		conn:        conn,
		br:          br,
		version:     version,
		maxData:     maxData,
		useChecksum: useChecksum,
		streams:     map[uint32]*adbStream{},
	}

	banner := s.Props.Banner()
	if err := t.sendPacket(Packet{
		Command: CmdCNXN,
		Arg0:    version,
		Arg1:    maxData,
		Data:    []byte(banner),
	}); err != nil {
		return err
	}

	defer t.closeAllStreams()
	return t.readLoop()
}

type transport struct {
	srv         *Server
	ctx         context.Context
	conn        net.Conn
	br          *bufio.Reader
	version     uint32
	maxData     uint32
	useChecksum bool

	writeMu sync.Mutex

	mu      sync.Mutex
	streams map[uint32]*adbStream
	nextID  atomic.Uint32
}

func (t *transport) sendPacket(p Packet) error {
	t.writeMu.Lock()
	defer t.writeMu.Unlock()
	return WritePacket(t.conn, p, t.useChecksum)
}

func (t *transport) readLoop() error {
	for {
		pkt, err := ReadPacket(t.br, t.useChecksum)
		if err != nil {
			return err
		}
		switch pkt.Command {
		case CmdOPEN:
			remoteID := pkt.Arg0
			if remoteID == 0 {
				continue
			}
			service := string(pkt.Data)
			if nul := strings.IndexByte(service, 0); nul >= 0 {
				service = service[:nul]
			}
			go t.handleOpen(remoteID, service)

		case CmdOKAY:
			localID := pkt.Arg1
			st := t.getStream(localID)
			if st != nil {
				st.deliverOkay()
			}

		case CmdWRTE:
			localID := pkt.Arg1
			st := t.getStream(localID)
			if st != nil {
				st.deliverWrite(pkt.Data)
			} else if pkt.Arg0 != 0 {
				_ = t.sendPacket(Packet{Command: CmdCLSE, Arg0: 0, Arg1: pkt.Arg0})
			}

		case CmdCLSE:
			localID := pkt.Arg1
			if localID == 0 {
				continue
			}
			st := t.removeStream(localID)
			if st != nil {
				st.remoteClose(pkt.Arg0 != 0)
			}

		case CmdCNXN:
			// Ignore duplicate CNXN after handshake.
		}
	}
}

func (t *transport) registerStream(remoteID uint32) *adbStream {
	localID := t.nextID.Add(1)
	if localID == 0 {
		localID = t.nextID.Add(1)
	}
	st := &adbStream{
		t:        t,
		localID:  localID,
		remoteID: remoteID,
		okayCh:   make(chan struct{}, 1),
		inNotify: make(chan struct{}, 1),
		closedCh: make(chan struct{}),
	}
	// After device replies OKAY to OPEN, device has 1 initial send credit.
	st.okayCh <- struct{}{}

	t.mu.Lock()
	t.streams[localID] = st
	t.mu.Unlock()
	return st
}

func (t *transport) getStream(localID uint32) *adbStream {
	t.mu.Lock()
	st := t.streams[localID]
	t.mu.Unlock()
	return st
}

func (t *transport) removeStream(localID uint32) *adbStream {
	t.mu.Lock()
	st := t.streams[localID]
	delete(t.streams, localID)
	t.mu.Unlock()
	return st
}

func (t *transport) closeAllStreams() {
	t.mu.Lock()
	list := make([]*adbStream, 0, len(t.streams))
	for _, st := range t.streams {
		list = append(list, st)
	}
	t.streams = map[uint32]*adbStream{}
	t.mu.Unlock()
	for _, st := range list {
		st.abortLocal()
	}
}

// adbStream is one multiplexed bidirectional ADB stream with per-WRTE OKAY flow control.
type adbStream struct {
	t        *transport
	localID  uint32
	remoteID uint32

	okayCh   chan struct{}
	closedCh chan struct{}

	inMu     sync.Mutex
	inQueue  [][]byte
	inCur    []byte
	inEOF    bool
	inNotify chan struct{}

	closeOnce sync.Once
	inOnce    sync.Once
}

func (s *adbStream) deliverOkay() {
	select {
	case s.okayCh <- struct{}{}:
	default:
	}
}

func (s *adbStream) deliverWrite(data []byte) {
	if len(data) == 0 {
		_ = s.t.sendPacket(Packet{Command: CmdOKAY, Arg0: s.localID, Arg1: s.remoteID})
		return
	}
	s.inMu.Lock()
	if s.inEOF {
		s.inMu.Unlock()
		return
	}
	s.inQueue = append(s.inQueue, data)
	s.inMu.Unlock()
	select {
	case s.inNotify <- struct{}{}:
	default:
	}
}

func (s *adbStream) closeInput() {
	s.inOnce.Do(func() {
		s.inMu.Lock()
		s.inEOF = true
		s.inMu.Unlock()
		close(s.closedCh)
	})
}

func (s *adbStream) remoteClose(replyCLSE bool) {
	s.closeInput()
	if replyCLSE {
		s.closeOnce.Do(func() {
			_ = s.t.sendPacket(Packet{Command: CmdCLSE, Arg0: s.localID, Arg1: s.remoteID})
		})
	} else {
		s.closeOnce.Do(func() {})
	}
}

func (s *adbStream) abortLocal() {
	s.closeInput()
	s.closeOnce.Do(func() {})
}

// Close closes the stream from the device side and sends CLSE to the host.
func (s *adbStream) Close() error {
	s.t.removeStream(s.localID)
	s.closeInput()
	var err error
	s.closeOnce.Do(func() {
		err = s.t.sendPacket(Packet{Command: CmdCLSE, Arg0: s.localID, Arg1: s.remoteID})
	})
	return err
}

// Read reads bytes sent by the host via WRTE packets, sending OKAY once each
// incoming WRTE packet has been fully consumed.
func (s *adbStream) Read(p []byte) (int, error) {
	for {
		s.inMu.Lock()
		if len(s.inCur) == 0 && len(s.inQueue) > 0 {
			s.inCur = s.inQueue[0]
			s.inQueue = s.inQueue[1:]
		}
		if len(s.inCur) > 0 {
			n := copy(p, s.inCur)
			s.inCur = s.inCur[n:]
			packetDone := len(s.inCur) == 0
			s.inMu.Unlock()
			if packetDone {
				_ = s.t.sendPacket(Packet{Command: CmdOKAY, Arg0: s.localID, Arg1: s.remoteID})
			}
			return n, nil
		}
		eof := s.inEOF
		s.inMu.Unlock()
		if eof {
			return 0, io.EOF
		}
		select {
		case <-s.inNotify:
		case <-s.closedCh:
		}
	}
}

// Write sends p to the host in flow-controlled WRTE packets (<= maxData each),
// waiting for host OKAY between packets.
func (s *adbStream) Write(p []byte) (int, error) {
	total := 0
	maxChunk := int(s.t.maxData)
	for len(p) > 0 {
		n := len(p)
		if n > maxChunk {
			n = maxChunk
		}
		select {
		case <-s.closedCh:
			return total, io.ErrClosedPipe
		case <-s.okayCh:
		}
		select {
		case <-s.closedCh:
			return total, io.ErrClosedPipe
		default:
		}
		if err := s.t.sendPacket(Packet{
			Command: CmdWRTE,
			Arg0:    s.localID,
			Arg1:    s.remoteID,
			Data:    p[:n],
		}); err != nil {
			return total, err
		}
		total += n
		p = p[n:]
	}
	return total, nil
}
