package main

import (
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"time"

	"personal-layer/core"
)

// cmdServe runs the keyless relay: it serves $LAYER_HOME/store to member
// devices, verifies roster changes, and stores segments and checkpoints from
// known roster authors without reading them (it never loads a device key,
// even if one is present). Its own device (config.self) may prune what its
// checkpoints cover. On woodear it runs as the `layer` system user.
func cmdServe(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	listen := fs.String("listen", ":7321", "listen address")
	received := fs.String("received", "", "file to rewrite after another device uploads (layer-helpers.path watches it)")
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
	hs := &http.Server{
		Addr:              *listen,
		Handler:           logRequests(markReceived(srv, *received, srv.Owner), out),
		ReadHeaderTimeout: 10 * time.Second,
	}
	fmt.Fprintf(out, "relaying %s on %s without a device key (LAN + Tailscale clients only)\n", store.Root, *listen)
	return hs.ListenAndServe()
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
