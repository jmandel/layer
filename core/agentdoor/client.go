package agentdoor

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	"personal-layer/core/feedback"
)

// Client talks to `layer serve`'s local agent-door Unix socket.
type Client struct {
	SockPath string
}

// Status lists all currently connected phones without sending an on-demand ping probe.
func (c *Client) Status() ([]DeviceInfo, error) {
	return c.status(false)
}

// StatusProbed lists all live connected phones, sending a quick on-demand PING probe
// to each connected phone so `layer phone status` catches silent drops or helper death immediately.
func (c *Client) StatusProbed() ([]DeviceInfo, error) {
	return c.status(true)
}

func (c *Client) status(probe bool) ([]DeviceInfo, error) {
	conn, err := net.DialTimeout("unix", c.SockPath, 3*time.Second)
	if err != nil {
		return nil, fmt.Errorf("agent door socket %s (is layer-serve running?): %w", c.SockPath, err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))

	b, _ := json.Marshal(LocalControlReq{Action: "status", Probe: probe})
	if _, err := conn.Write(append(b, '\n')); err != nil {
		return nil, err
	}
	line, err := bufio.NewReader(conn).ReadBytes('\n')
	if err != nil {
		return nil, err
	}
	var resp LocalControlResp
	if err := json.Unmarshal(line, &resp); err != nil {
		return nil, err
	}
	if !resp.OK {
		return nil, errors.New(resp.Error)
	}
	return resp.Devices, nil
}

// LocalStream is an open bidirectional stream between `layer phone` and a phone via `layer serve`.
type LocalStream struct {
	DeviceID   string
	DeviceName string

	conn    net.Conn
	br      *bufio.Reader
	writeMu sync.Mutex
	closed  bool
}

// Open opens a streaming command/install/push/pull session against the selected phone.
func (c *Client) Open(ctx context.Context, device string, req ReqOpenPayload) (*LocalStream, error) {
	var d net.Dialer
	d.Timeout = 3 * time.Second
	conn, err := d.DialContext(ctx, "unix", c.SockPath)
	if err != nil {
		return nil, fmt.Errorf("agent door socket %s (is layer-serve running?): %w", c.SockPath, err)
	}
	b, err := json.Marshal(LocalControlReq{Action: "open", Device: device, Req: &req})
	if err != nil {
		conn.Close()
		return nil, err
	}
	if _, err := conn.Write(append(b, '\n')); err != nil {
		conn.Close()
		return nil, err
	}
	br := bufio.NewReader(conn)
	line, err := br.ReadBytes('\n')
	if err != nil {
		conn.Close()
		return nil, err
	}
	var resp LocalControlResp
	if err := json.Unmarshal(line, &resp); err != nil {
		conn.Close()
		return nil, err
	}
	if !resp.OK {
		conn.Close()
		return nil, errors.New(resp.Error)
	}
	ls := &LocalStream{
		DeviceID:   resp.DeviceID,
		DeviceName: resp.DeviceName,
		conn:       conn,
		br:         br,
	}
	if ctx != nil && ctx.Done() != nil {
		go func() {
			<-ctx.Done()
			_ = ls.Cancel()
		}()
	}
	return ls, nil
}

// WriteStdin streams bytes to the remote command/upload.
func (s *LocalStream) WriteStdin(p []byte) error {
	for len(p) > 0 {
		n := len(p)
		if n > StreamChunkSize {
			n = StreamChunkSize
		}
		s.writeMu.Lock()
		err := WriteFrame(s.conn, Frame{Type: FrameStdin, StreamID: 1, Payload: p[:n]})
		s.writeMu.Unlock()
		if err != nil {
			return err
		}
		p = p[n:]
	}
	return nil
}

// CloseStdin sends FrameStdinEOF.
func (s *LocalStream) CloseStdin() error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	if s.closed {
		return nil
	}
	return WriteFrame(s.conn, Frame{Type: FrameStdinEOF, StreamID: 1})
}

// Cancel sends FrameCancel and closes the local Unix socket.
func (s *LocalStream) Cancel() error {
	s.writeMu.Lock()
	if s.closed {
		s.writeMu.Unlock()
		return nil
	}
	s.closed = true
	_ = WriteFrame(s.conn, Frame{Type: FrameCancel, StreamID: 1})
	err := s.conn.Close()
	s.writeMu.Unlock()
	return err
}

// Close closes the underlying Unix socket.
func (s *LocalStream) Close() error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	if s.closed {
		return nil
	}
	s.closed = true
	return s.conn.Close()
}

// ReadFrame reads the next frame (STDOUT, STDERR, or CLOSE) from the remote stream.
func (s *LocalStream) ReadFrame() (Frame, error) {
	return ReadFrame(s.br)
}

// PumpOutput copies stdout and stderr frames until FrameClose arrives and returns ClosePayload.
func (s *LocalStream) PumpOutput(stdout, stderr io.Writer) (ClosePayload, error) {
	for {
		f, err := ReadFrame(s.br)
		if err != nil {
			return ClosePayload{Exit: 255, Error: err.Error()}, err
		}
		switch f.Type {
		case FrameStdout:
			if stdout != nil && len(f.Payload) > 0 {
				if _, err := stdout.Write(f.Payload); err != nil {
					_ = s.Cancel()
					return ClosePayload{Exit: 255, Error: err.Error()}, err
				}
			}
		case FrameStderr:
			if stderr != nil && len(f.Payload) > 0 {
				if _, err := stderr.Write(f.Payload); err != nil {
					_ = s.Cancel()
					return ClosePayload{Exit: 255, Error: err.Error()}, err
				}
			}
		case FrameClose:
			var cp ClosePayload
			if err := json.Unmarshal(f.Payload, &cp); err != nil {
				return ClosePayload{Exit: 255, Error: "malformed close frame"}, err
			}
			return cp, nil
		}
	}
}

func (c *Client) feedbackRoundTrip(req LocalControlReq, dst any) error {
	conn, err := net.DialTimeout("unix", c.SockPath, 3*time.Second)
	if err != nil {
		return fmt.Errorf("agent door socket %s (is layer-serve running?): %w", c.SockPath, err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(15 * time.Second))

	b, err := json.Marshal(req)
	if err != nil {
		return err
	}
	if _, err := conn.Write(append(b, '\n')); err != nil {
		return err
	}
	// bufio.Reader.ReadBytes handles arbitrarily large JSON lines (> 64 KiB, e.g. 512 KiB attachments).
	br := bufio.NewReaderSize(conn, 64*1024)
	line, err := br.ReadBytes('\n')
	if err != nil {
		return err
	}
	return json.Unmarshal(line, dst)
}

// FeedbackList lists feedback report metadata from the local mailbox over agent-door.sock.
func (c *Client) FeedbackList(openOnly bool) ([]feedback.RecordMeta, error) {
	var resp FeedbackListResp
	if err := c.feedbackRoundTrip(LocalControlReq{Action: "feedback_ls", OpenOnly: openOnly}, &resp); err != nil {
		return nil, err
	}
	if !resp.OK {
		return nil, errors.New(resp.Error)
	}
	return resp.Items, nil
}

// FeedbackGet fetches a single feedback record and optional base64-encoded sealed attachments.
func (c *Client) FeedbackGet(id string) (*feedback.Record, string, error) {
	var resp FeedbackGetResp
	if err := c.feedbackRoundTrip(LocalControlReq{Action: "feedback_get", ID: id}, &resp); err != nil {
		return nil, "", err
	}
	if !resp.OK {
		return nil, "", errors.New(resp.Error)
	}
	return resp.Record, resp.SealedAttachmentsB64, nil
}

// FeedbackReply stores a signed+sealed reply on id via agent-door.sock.
func (c *Client) FeedbackReply(id, status string, repliedAt int64, sealedReply string, purgeAttachments bool) error {
	var resp LocalControlResp
	err := c.feedbackRoundTrip(LocalControlReq{
		Action:           "feedback_reply",
		ID:               id,
		Status:           status,
		RepliedAt:        repliedAt,
		SealedReply:      sealedReply,
		PurgeAttachments: purgeAttachments,
	}, &resp)
	if err != nil {
		return err
	}
	if !resp.OK {
		return errors.New(resp.Error)
	}
	return nil
}

// FeedbackDelete deletes and tombstones id via agent-door.sock.
func (c *Client) FeedbackDelete(id string) error {
	var resp LocalControlResp
	if err := c.feedbackRoundTrip(LocalControlReq{Action: "feedback_delete", ID: id}, &resp); err != nil {
		return err
	}
	if !resp.OK {
		return errors.New(resp.Error)
	}
	return nil
}

// FeedbackWatch subscribes to instant new-report events over agent-door.sock.
// Calls onReady (if non-nil) once the server acknowledges subscription, then invokes
// onEvent for each arriving event until ctx is cancelled or the server closes the connection.
func (c *Client) FeedbackWatch(ctx context.Context, onReady func(), onEvent func(feedback.Event)) error {
	var d net.Dialer
	d.Timeout = 3 * time.Second
	conn, err := d.DialContext(ctx, "unix", c.SockPath)
	if err != nil {
		return fmt.Errorf("agent door socket %s (is layer-serve running?): %w", c.SockPath, err)
	}
	defer conn.Close()

	done := make(chan struct{})
	defer close(done)
	if ctx != nil && ctx.Done() != nil {
		go func() {
			select {
			case <-ctx.Done():
				_ = conn.Close()
			case <-done:
			}
		}()
	}

	b, _ := json.Marshal(LocalControlReq{Action: "feedback_watch"})
	if _, err := conn.Write(append(b, '\n')); err != nil {
		return err
	}

	br := bufio.NewReader(conn)
	line, err := br.ReadBytes('\n')
	if err != nil {
		return err
	}
	var ready FeedbackWatchReadyResp
	if err := json.Unmarshal(line, &ready); err != nil {
		return err
	}
	if !ready.OK {
		return errors.New(ready.Error)
	}
	if onReady != nil {
		onReady()
	}

	for {
		line, err := br.ReadBytes('\n')
		if err != nil {
			if ctx != nil && ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
		var ev feedback.Event
		if err := json.Unmarshal(line, &ev); err != nil {
			continue
		}
		if onEvent != nil {
			onEvent(ev)
		}
	}
}
