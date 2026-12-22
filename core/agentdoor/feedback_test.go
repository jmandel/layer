package agentdoor_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"path/filepath"
	"testing"
	"time"

	"personal-layer/core/agentdoor"
	"personal-layer/core/feedback"
)

func TestAgentDoorFeedbackSocketRoundTrip(t *testing.T) {
	tr := newTestRelay(t)
	fbStore, err := feedback.NewStore(filepath.Join(t.TempDir(), "feedback"), feedback.StoreOptions{})
	if err != nil {
		t.Fatal(err)
	}
	tr.srv.Feedback = fbStore
	tr.hub.Feedback = fbStore

	client := &agentdoor.Client{SockPath: tr.sockPath}

	// Start feedback_watch before submitting to verify instant wake with 0 polling.
	watchCtx, watchCancel := context.WithCancel(context.Background())
	defer watchCancel()
	readyCh := make(chan struct{}, 1)
	evCh := make(chan feedback.Event, 4)
	watchDone := make(chan error, 1)
	go func() {
		watchDone <- client.FeedbackWatch(watchCtx,
			func() { readyCh <- struct{}{} },
			func(ev feedback.Event) { evCh <- ev },
		)
	}()
	select {
	case <-readyCh:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for feedback_watch ready")
	}

	// Submit a report with a > 64 KiB attachment payload (~180 KiB raw -> ~240 KiB base64)
	// to prove socket JSON line reader handles large payloads cleanly without 64 KiB cap!
	largeAtt := bytes.Repeat([]byte{0x42, 0x7f, 0x11, 0x99}, 45*1024) // 180 KiB
	id := "1734800001234-a1b2c3d4"
	subBody, _ := json.Marshal(feedback.SubmitRequest{
		ID:                id,
		AppPackage:        "dev.mandel.layer.pods",
		CreatedAt:         1734800001234,
		HasAttachments:    true,
		AttMeta:           &feedback.AttMeta{ShotBytes: len(largeAtt)},
		SealedReport:      base64.StdEncoding.EncodeToString([]byte("sealed-report-body")),
		SealedAttachments: base64.StdEncoding.EncodeToString(largeAtt),
	})
	if _, err := fbStore.Submit(tr.phone.ID(), subBody); err != nil {
		t.Fatalf("Submit: %v", err)
	}

	// Instant watch event arrives.
	select {
	case ev := <-evCh:
		if ev.Type != "new" || ev.ID != id || ev.AppPackage != "dev.mandel.layer.pods" {
			t.Fatalf("unexpected watch event: %+v", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for feedback_watch event")
	}

	// feedback_ls (all & open_only).
	items, err := client.FeedbackList(true)
	if err != nil || len(items) != 1 || items[0].ID != id {
		t.Fatalf("FeedbackList(open): items=%+v err=%v", items, err)
	}

	// feedback_get with 180 KiB attachment payload.
	rec, attB64, err := client.FeedbackGet(id)
	if err != nil {
		t.Fatalf("FeedbackGet: %v", err)
	}
	if rec.ID != id || rec.DeviceID != tr.phone.ID() {
		t.Fatalf("unexpected record: %+v", rec)
	}
	attDecoded, err := base64.StdEncoding.DecodeString(attB64)
	if err != nil || !bytes.Equal(attDecoded, largeAtt) {
		t.Fatalf("attachment mismatch: decodedLen=%d want=%d err=%v", len(attDecoded), len(largeAtt), err)
	}

	// feedback_reply (resolves + purges attachments).
	sealedReply := base64.StdEncoding.EncodeToString([]byte("sealed-reply-bytes"))
	if err := client.FeedbackReply(id, feedback.StatusResolved, 1734800005000, sealedReply, true); err != nil {
		t.Fatalf("FeedbackReply: %v", err)
	}
	openItems, err := client.FeedbackList(true)
	if err != nil || len(openItems) != 0 {
		t.Fatalf("expected 0 open items after resolve, got %+v err=%v", openItems, err)
	}
	allItems, err := client.FeedbackList(false)
	if err != nil || len(allItems) != 1 || allItems[0].Status != feedback.StatusResolved || allItems[0].HasAttachments {
		t.Fatalf("unexpected all items after resolve+purge: %+v err=%v", allItems, err)
	}

	// feedback_delete.
	if err := client.FeedbackDelete(id); err != nil {
		t.Fatalf("FeedbackDelete: %v", err)
	}
	afterDel, err := client.FeedbackList(false)
	if err != nil || len(afterDel) != 0 {
		t.Fatalf("expected 0 items after delete, got %+v err=%v", afterDel, err)
	}

	watchCancel()
	<-watchDone
}
