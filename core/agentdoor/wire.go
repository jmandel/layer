package agentdoor

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"

	"personal-layer/core/feedback"
)

// Wire protocol constants shared between the Go relay/CLI and the Android app / uid 2000 helper.
const (
	UpgradeProtocol = "layer-agent-door/1"
	ProtocolVersion = 1

	// MaxFramePayload caps a single binary frame; streaming transfers (APK install,
	// file push/pull, large stdout) chunk into StreamChunkSize frames with no total cap.
	MaxFramePayload = 1 << 20 // 1 MiB
	StreamChunkSize = 64 << 10
)

// Frame types on the multiplexed tunnel and local helper connections.
const (
	FrameHello    byte = 0x01 // phone -> relay: HelloPayload JSON (stream 0)
	FrameStatus   byte = 0x02 // phone -> relay: StatusPayload JSON (stream 0)
	FramePing     byte = 0x03 // bidirectional keepalive (stream 0)
	FramePong     byte = 0x04 // bidirectional keepalive reply (stream 0)
	FrameReqOpen  byte = 0x10 // host -> phone: ReqOpenPayload JSON (stream N)
	FrameStdin    byte = 0x11 // host -> phone: raw bytes (stream N)
	FrameStdinEOF byte = 0x12 // host -> phone: empty (stream N)
	FrameStdout   byte = 0x13 // phone -> host: raw bytes (stream N)
	FrameStderr   byte = 0x14 // phone -> host: raw bytes (stream N)
	FrameClose    byte = 0x15 // phone -> host: ClosePayload JSON (stream N)
	FrameCancel   byte = 0x16 // host -> phone: empty (stream N)
)

// Frame is one length-prefixed binary packet: [type:1][streamID:4 BE][length:4 BE][payload].
type Frame struct {
	Type     byte
	StreamID uint32
	Payload  []byte
}

// WriteFrame writes f to w atomically (header + payload).
func WriteFrame(w io.Writer, f Frame) error {
	if len(f.Payload) > MaxFramePayload {
		return fmt.Errorf("frame payload %d exceeds max %d", len(f.Payload), MaxFramePayload)
	}
	var hdr [9]byte
	hdr[0] = f.Type
	binary.BigEndian.PutUint32(hdr[1:5], f.StreamID)
	binary.BigEndian.PutUint32(hdr[5:9], uint32(len(f.Payload)))
	if _, err := w.Write(hdr[:]); err != nil {
		return err
	}
	if len(f.Payload) > 0 {
		if _, err := w.Write(f.Payload); err != nil {
			return err
		}
	}
	return nil
}

// ReadFrame reads one length-prefixed frame from r.
func ReadFrame(r io.Reader) (Frame, error) {
	var hdr [9]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return Frame{}, err
	}
	f := Frame{
		Type:     hdr[0],
		StreamID: binary.BigEndian.Uint32(hdr[1:5]),
	}
	n := binary.BigEndian.Uint32(hdr[5:9])
	if n > MaxFramePayload {
		return Frame{}, fmt.Errorf("frame length %d exceeds max %d", n, MaxFramePayload)
	}
	if n > 0 {
		f.Payload = make([]byte, n)
		if _, err := io.ReadFull(r, f.Payload); err != nil {
			return Frame{}, err
		}
	}
	return f, nil
}

// HelloPayload is sent by the phone immediately after HTTP 101 upgrade.
// Device identity is taken from the cryptographically verified Layer roster card,
// not trusted from this payload.
type HelloPayload struct {
	Version     int   `json:"version"`
	HelperReady bool  `json:"helper_ready"`
	ExpiresAtMs int64 `json:"expires_at_ms,omitempty"` // 0 = until manually stopped
}

// StatusPayload is sent by the phone whenever helper readiness or expiry changes.
type StatusPayload struct {
	HelperReady bool  `json:"helper_ready"`
	ExpiresAtMs int64 `json:"expires_at_ms,omitempty"`
}

// ReqOpenPayload opens a new command/transfer stream on the phone's uid 2000 helper.
type ReqOpenPayload struct {
	Op      string   `json:"op"`                // "exec", "install", "push", "pull", "forward", "ping", "shutdown"
	Command string   `json:"command,omitempty"` // for op="exec" via sh -c
	Argv    []string `json:"argv,omitempty"`    // for op="exec" direct execve
	Size    int64    `json:"size,omitempty"`    // for op="install" (-S bytes)
	Args    []string `json:"args,omitempty"`    // for op="install" (e.g. ["-r"])
	Path    string   `json:"path,omitempty"`    // for op="push" / "pull"
	Mode    uint32   `json:"mode,omitempty"`    // optional chmod mode for op="push"
	Target  string   `json:"target,omitempty"`  // for op="forward" ("tcp:<port>" or "localabstract:<name>")
}

// ClosePayload terminates a stream with its exit code and optional error text.
type ClosePayload struct {
	Exit  int    `json:"exit"`
	Error string `json:"error,omitempty"`
}

// DeviceInfo describes one phone currently connected to the relay's agent-door hub.
type DeviceInfo struct {
	DeviceID      string `json:"device_id"`
	DeviceName    string `json:"device_name"`
	HelperReady   bool   `json:"helper_ready"`
	ExpiresAtMs   int64  `json:"expires_at_ms,omitempty"`
	ConnectedAtMs int64  `json:"connected_at_ms"`
	RemoteAddr    string `json:"remote_addr,omitempty"`
	ActiveStreams int    `json:"active_streams"`
}

// LocalControlReq is the 1-line JSON header sent by `layer phone` and `layer feedback`
// over the local Unix socket.
type LocalControlReq struct {
	Action string          `json:"action"` // "status", "open", "feedback_ls", "feedback_get", "feedback_reply", "feedback_delete", "feedback_watch"
	Device string          `json:"device,omitempty"`
	Probe  bool            `json:"probe,omitempty"` // for "status": send on-demand PING probe to verify live phone + helper
	Req    *ReqOpenPayload `json:"req,omitempty"`

	// Feedback mailbox actions
	ID               string `json:"id,omitempty"`
	OpenOnly         bool   `json:"open_only,omitempty"`
	Status           string `json:"status,omitempty"`
	RepliedAt        int64  `json:"replied_at,omitempty"`
	SealedReply      string `json:"sealed_reply,omitempty"`
	PurgeAttachments bool   `json:"purge_attachments,omitempty"`
}

// LocalControlResp is the 1-line JSON reply from `layer serve` over the local Unix socket.
type LocalControlResp struct {
	OK         bool         `json:"ok"`
	Error      string       `json:"error,omitempty"`
	DeviceID   string       `json:"device_id,omitempty"`
	DeviceName string       `json:"device_name,omitempty"`
	Devices    []DeviceInfo `json:"devices,omitempty"`
}

// FeedbackListResp is the 1-line JSON reply for action="feedback_ls".
type FeedbackListResp struct {
	OK    bool                  `json:"ok"`
	Error string                `json:"error,omitempty"`
	Items []feedback.RecordMeta `json:"items"`
}

// FeedbackGetResp is the 1-line JSON reply for action="feedback_get".
type FeedbackGetResp struct {
	OK                   bool             `json:"ok"`
	Error                string           `json:"error,omitempty"`
	Record               *feedback.Record `json:"record,omitempty"`
	SealedAttachmentsB64 string           `json:"sealedAttachmentsB64,omitempty"`
}

// FeedbackWatchReadyResp is the initial 1-line JSON handshake for action="feedback_watch".
type FeedbackWatchReadyResp struct {
	OK    bool   `json:"ok"`
	Ready bool   `json:"ready,omitempty"`
	Error string `json:"error,omitempty"`
}

func marshalFrame(typ byte, streamID uint32, v any) (Frame, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return Frame{}, err
	}
	return Frame{Type: typ, StreamID: streamID, Payload: b}, nil
}

// ErrStreamClosed indicates the stream or underlying tunnel closed before completion.
var ErrStreamClosed = errors.New("agent door stream closed")
