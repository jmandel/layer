package main

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"time"

	"personal-layer/core"
	"personal-layer/core/agentdoor"
	"personal-layer/core/feedback"
)

// cmdServe runs the keyless relay: it serves $LAYER_HOME/store to member
// devices, verifies roster changes, and stores segments and checkpoints from
// known roster authors without reading them (it never loads a device key,
// even if one is present). Its own device (config.self) may prune what its
// checkpoints cover. On woodear it runs as the `layer` system user.
//
// It also terminates authenticated outbound reverse tunnels on /v1/agent-tunnel
// (still keyless: verified against the trusted roster public keys) and exposes
// them locally over a SO_PEERCRED-gated Unix socket for `layer phone`.
func cmdServe(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	listen := fs.String("listen", ":7321", "listen address")
	received := fs.String("received", "", "file to rewrite after another device uploads (layer-helpers.path watches it)")
	feedbackDir := fs.String("feedback-dir", "", "directory for the feedback mailbox store (default $LAYER_HOME/feedback; 'none' disables)")
	feedbackReceived := fs.String("feedback-received", "", "optional wake-up stamp file rewritten (0644) when a new feedback report arrives")
	doorSock := fs.String("agent-door-sock", "", "Unix socket for `layer phone` (default $LAYER_HOME/agent-door.sock; 'none' disables)")
	var doorUIDs intMulti
	fs.Var(&doorUIDs, "agent-door-uid", "additional local UID permitted on the agent-door Unix socket (repeatable)")
	if fs.Parse(args) != nil {
		return errUsage
	}
	c, err := loadConfig()
	if err != nil {
		return err
	}
	store := core.DirStore{Root: homeFile("store")}
	relay, err := core.OpenRelay(store, c.Pinned)
	if err != nil {
		return err
	}
	srv := core.NewServer(relay)
	srv.Owner = c.Self
	if srv.Owner == "" {
		srv.Owner = c.Pinned
	}

	var fbStore *feedback.Store
	fbPath := *feedbackDir
	if fbPath == "" {
		fbPath = homeFile("feedback")
	}
	if fbPath != "none" {
		fbStamp := *feedbackReceived
		if fbStamp == "" && *received != "" {
			fbStamp = filepath.Join(filepath.Dir(*received), "feedback-received")
		}
		fbStore, err = feedback.NewStore(fbPath, feedback.StoreOptions{
			ReceivedStamp: fbStamp,
		})
		if err != nil {
			return fmt.Errorf("feedback store %s: %w", fbPath, err)
		}
		srv.Feedback = fbStore
		fmt.Fprintf(out, "feedback mailbox: %s\n", fbPath)
	}

	sockPath := *doorSock
	if sockPath == "" {
		sockPath = homeFile("agent-door.sock")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	if sockPath != "none" {
		hub := agentdoor.NewHub()
		hub.Feedback = fbStore
		hub.Logf = func(format string, args ...any) {
			fmt.Fprintf(out, format+"\n", args...)
		}
		srv.AgentTunnel = hub
		defer hub.CloseAll()

		allowed := append([]int(nil), c.AgentDoorUIDs...)
		allowed = append(allowed, doorUIDs...)
		go func() {
			if err := hub.ServeUnix(ctx, sockPath, allowed); err != nil {
				fmt.Fprintf(out, "agent-door unix socket error: %v\n", err)
			}
		}()
		fmt.Fprintf(out, "agent-door local socket: %s\n", sockPath)
	}

	hs := &http.Server{
		Addr:              *listen,
		Handler:           logRequests(markReceived(srv, *received, srv.Owner), out),
		ReadHeaderTimeout: 10 * time.Second,
	}
	fmt.Fprintf(out, "relaying %s on %s without a device key (LAN + Tailscale clients only)\n", store.Root, *listen)
	return hs.ListenAndServe()
}

type intMulti []int

func (m *intMulti) String() string { return fmt.Sprint([]int(*m)) }
func (m *intMulti) Set(v string) error {
	n, err := strconv.Atoi(v)
	if err != nil || n < 0 {
		return fmt.Errorf("bad uid %q", v)
	}
	*m = append(*m, n)
	return nil
}

// markReceived rewrites stamp (mode 0644: it holds only a time) after a
// device other than owner uploads a file, so the owner's helpers can react
// (deploy/layer-helpers.path). Empty stamp: off.
func markReceived(h http.Handler, stamp, owner string) http.Handler {
	if stamp == "" {
		return h
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		h.ServeHTTP(sw, r)
		if r.Method == http.MethodPut && sw.code == http.StatusCreated && r.Header.Get("X-Layer-Device") != owner {
			os.WriteFile(stamp, []byte(time.Now().UTC().Format(time.RFC3339Nano)+"\n"), 0o644)
			os.Chmod(stamp, 0o644)
		}
	})
}

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int) { w.code = c; w.ResponseWriter.WriteHeader(c) }
func (w *statusWriter) Unwrap() http.ResponseWriter {
	return w.ResponseWriter
}
func (w *statusWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	return http.NewResponseController(w.ResponseWriter).Hijack()
}

func logRequests(h http.Handler, out io.Writer) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &statusWriter{ResponseWriter: w, code: 200}
		h.ServeHTTP(sw, r)
		// Not logged: reads, and reads of the next roster version that doesn't exist yet.
		if r.URL.Path != "/v1/ping" && (r.Method != http.MethodGet || sw.code >= 400 && sw.code != http.StatusNotFound) {
			fmt.Fprintf(out, "%s %s %s %d\n", r.RemoteAddr, r.Method, r.URL.RequestURI(), sw.code)
		}
	})
}
