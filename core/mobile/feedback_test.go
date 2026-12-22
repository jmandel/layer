package mobile

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"personal-layer/core"
	"personal-layer/core/feedback"
)

func TestMobileFeedbackRequestFallbackAndNoSyncMuBlock(t *testing.T) {
	peerDev, err := core.NewDevice("woodear")
	if err != nil {
		t.Fatal(err)
	}
	phoneSecret, err := NewDeviceSecret("fold")
	if err != nil {
		t.Fatal(err)
	}
	phoneDev, err := core.LoadDevice(phoneSecret)
	if err != nil {
		t.Fatal(err)
	}

	peerStore := core.DirStore{Root: filepath.Join(t.TempDir(), "peer-store")}
	peerLayer, err := core.Create(peerDev, peerStore)
	if err != nil {
		t.Fatal(err)
	}
	if err := peerLayer.AddDevice(phoneDev.Card()); err != nil {
		t.Fatal(err)
	}

	// Peer 1: another phone without feedback enabled (returns 404).
	noFbSrv := core.NewServer(peerLayer)
	tsNoFb := httptest.NewServer(noFbSrv)
	defer tsNoFb.Close()

	// Peer 2: woodear relay WITH feedback enabled, and a stall hook on /v1/list.
	var slowSync atomic.Bool
	syncEntered := make(chan struct{}, 1)
	woodearSrv := core.NewServer(peerLayer)
	fbStore, err := feedback.NewStore(filepath.Join(t.TempDir(), "fb"), feedback.StoreOptions{})
	if err != nil {
		t.Fatal(err)
	}
	woodearSrv.Feedback = fbStore
	tsWoodear := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if slowSync.Load() && r.URL.Path == "/v1/list" {
			select {
			case syncEntered <- struct{}{}:
			default:
			}
			time.Sleep(400 * time.Millisecond)
		}
		woodearSrv.ServeHTTP(w, r)
	}))
	defer tsWoodear.Close()

	node, err := OpenNode(t.TempDir(), phoneSecret, peerDev.ID(), tsWoodear.URL)
	if err != nil {
		t.Fatalf("OpenNode: %v", err)
	}

	// 1. FeedbackRequest skips peer 1 (404 without mailbox) and hits peer 2 (woodear).
	peersCSV := tsNoFb.URL + "," + tsWoodear.URL
	postBody, _ := json.Marshal(feedback.SubmitRequest{
		ID:           "1734800050000-abcdef12",
		AppPackage:   "dev.mandel.layer.pods",
		CreatedAt:    1734800050000,
		SealedReport: base64.StdEncoding.EncodeToString([]byte("sealed-mobile-report")),
	})
	resp, err := node.FeedbackRequest(peersCSV, "POST", "/v1/feedback", postBody)
	if err != nil {
		t.Fatalf("FeedbackRequest POST: %v", err)
	}
	if resp.Status != http.StatusCreated || resp.Peer != tsWoodear.URL {
		t.Fatalf("unexpected POST resp: %+v", resp)
	}

	// 2. When NO peer hosts feedback, FeedbackRequest returns the 404 response.
	resp404, err := node.FeedbackRequest(tsNoFb.URL, "GET", "/v1/feedback", nil)
	if err != nil {
		t.Fatalf("FeedbackRequest 404 fallback err: %v", err)
	}
	if resp404.Status != http.StatusNotFound {
		t.Fatalf("expected 404 from non-feedback peer, got %+v", resp404)
	}

	// 3. FeedbackRequest does NOT block on syncMu while SyncPeers is stalled in flight!
	slowSync.Store(true)
	syncDone := make(chan error, 1)
	go func() {
		_, err := node.SyncPeers(tsWoodear.URL)
		syncDone <- err
	}()
	select {
	case <-syncEntered:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for SyncPeers to stall")
	}

	t0 := time.Now()
	getResp, err := node.FeedbackRequest(peersCSV, "GET", "/v1/feedback", nil)
	dt := time.Since(t0)
	if err != nil {
		t.Fatalf("FeedbackRequest GET during sync: %v", err)
	}
	if getResp.Status != http.StatusOK || !strings.Contains(getResp.Body, "1734800050000-abcdef12") {
		t.Fatalf("unexpected GET resp: %+v", getResp)
	}
	if dt > 250*time.Millisecond {
		t.Fatalf("FeedbackRequest took %v while SyncPeers stalled (should not block on syncMu)", dt)
	}
	if err := <-syncDone; err != nil {
		t.Fatalf("SyncPeers failed: %v", err)
	}
}

func TestMobileFeedbackCryptoHelpers(t *testing.T) {
	rkJSON, err := FeedbackGenerateReplyKey()
	if err != nil {
		t.Fatalf("FeedbackGenerateReplyKey: %v", err)
	}
	var rk struct {
		Identity  string `json:"identity"`
		Recipient string `json:"recipient"`
	}
	if err := json.Unmarshal([]byte(rkJSON), &rk); err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(rk.Identity, "AGE-SECRET-KEY-1") || !strings.HasPrefix(rk.Recipient, "age1") {
		t.Fatalf("unexpected reply key pair: %+v", rk)
	}

	msg := []byte("secret mobile feedback")
	ct, err := FeedbackSeal(rk.Recipient, msg)
	if err != nil {
		t.Fatalf("FeedbackSeal: %v", err)
	}
	pt, err := FeedbackUnseal(rk.Identity, ct)
	if err != nil {
		t.Fatalf("FeedbackUnseal: %v", err)
	}
	if !bytes.Equal(pt, msg) {
		t.Fatalf("unsealed mismatch: %q != %q", pt, msg)
	}

	mbKey, err := feedback.GenerateMailboxKey()
	if err != nil {
		t.Fatal(err)
	}
	pub, err := mbKey.Public()
	if err != nil {
		t.Fatal(err)
	}
	seed, err := mbKey.ReplySeed()
	if err != nil {
		t.Fatal(err)
	}
	sig, err := feedback.SignReply(seed, "1734800050000-abcdef12", "resolved", 1734800051111, "Done!")
	if err != nil {
		t.Fatal(err)
	}
	if err := FeedbackVerifyReply(pub.ReplyPub, "1734800050000-abcdef12", "resolved", 1734800051111, "Done!", sig); err != nil {
		t.Fatalf("FeedbackVerifyReply valid: %v", err)
	}
	if err := FeedbackVerifyReply(pub.ReplyPub, "1734800050000-abcdef12", "resolved", 1734800051111, "Forged!", sig); err == nil {
		t.Fatal("FeedbackVerifyReply should reject tampered message")
	}
}
