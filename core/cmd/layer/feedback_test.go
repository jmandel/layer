package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"personal-layer/core/agentdoor"
	"personal-layer/core/feedback"
)

func setupFeedbackCLIEnv(t *testing.T) (*feedback.Store, *feedback.MailboxKey, string, string) {
	t.Helper()
	// Empty LAYER_HOME with NO device.key / device.keyguard — proves feedback CLI
	// never invokes keyed() / YubiKey for init/ls/pull/reply/delete/watch!
	t.Setenv("LAYER_HOME", t.TempDir())

	fbStore, err := feedback.NewStore(filepath.Join(t.TempDir(), "feedback"), feedback.StoreOptions{})
	if err != nil {
		t.Fatal(err)
	}
	hub := agentdoor.NewHub()
	hub.Feedback = fbStore
	sockPath := filepath.Join(t.TempDir(), "agent-door.sock")
	ctx, cancel := context.WithCancel(context.Background())
	errCh := make(chan error, 1)
	go func() { errCh <- hub.ServeUnix(ctx, sockPath, nil) }()
	for i := 0; i < 50; i++ {
		if _, err := os.Stat(sockPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Cleanup(func() {
		cancel()
		hub.CloseAll()
		<-errCh
	})
	t.Setenv("LAYER_AGENT_DOOR_SOCK", sockPath)

	keyPath := filepath.Join(t.TempDir(), "feedback.key")
	t.Setenv(feedback.DefaultKeyEnvVar, keyPath)

	// Run `layer feedback init` via main dispatcher run().
	var initOut bytes.Buffer
	if err := run("feedback", []string{"init"}, &initOut); err != nil {
		t.Fatalf("feedback init: %v", err)
	}
	// Refuses overwrite without --force.
	if err := run("feedback", []string{"init"}, &bytes.Buffer{}); err == nil {
		t.Fatal("expected second feedback init without --force to refuse overwrite")
	}

	key, err := feedback.LoadMailboxKey(keyPath)
	if err != nil {
		t.Fatal(err)
	}
	return fbStore, key, keyPath, sockPath
}

func sealSubmitReport(t *testing.T, pub *feedback.PublicKeyDescriptor, id, outerPkg string, rep feedback.DecryptedReport, att *feedback.DecryptedAttachments) []byte {
	t.Helper()
	repRaw, _ := json.Marshal(rep)
	repCT, err := feedback.SealToRecipient(pub.AgeRecipient, repRaw)
	if err != nil {
		t.Fatal(err)
	}
	req := feedback.SubmitRequest{
		ID:           id,
		AppPackage:   outerPkg,
		CreatedAt:    rep.CreatedAt,
		SealedReport: base64.StdEncoding.EncodeToString(repCT),
	}
	if att != nil {
		attRaw, _ := json.Marshal(att)
		attCT, err := feedback.SealToRecipient(pub.AgeRecipient, attRaw)
		if err != nil {
			t.Fatal(err)
		}
		req.HasAttachments = true
		req.SealedAttachments = base64.StdEncoding.EncodeToString(attCT)
	}
	b, _ := json.Marshal(req)
	return b
}

func TestFeedbackCLIPullReplyDeleteAndWall5(t *testing.T) {
	fbStore, key, _, _ := setupFeedbackCLIEnv(t)
	pub, err := key.Public()
	if err != nil {
		t.Fatal(err)
	}

	replyID, replyRecip, err := feedback.GenerateReplyKey()
	if err != nil {
		t.Fatal(err)
	}

	validWebP := append([]byte("RIFF\x10\x00\x00\x00WEBP"), []byte("VP8 dummy")...)
	id1 := "1734800010000-1111aaaa"
	body1 := sealSubmitReport(t, pub, id1, "dev.mandel.layer.pods", feedback.DecryptedReport{
		ID:             id1,
		AppPackage:     "dev.mandel.layer.pods",
		AppName:        "Pods",
		AppVersion:     "1.4.0",
		Title:          "Crash on \x1b[31mred\x1b[0m episode",
		Body:           "Playback stalls\x07 when offline",
		CreatedAt:      1734800010000,
		ReplyRecipient: replyRecip,
	}, &feedback.DecryptedAttachments{
		AppPackage:    "dev.mandel.layer.pods",
		ScreenshotB64: base64.StdEncoding.EncodeToString(validWebP),
		ShotWidth:     1080,
		ShotHeight:    2400,
		State:         json.RawMessage(`{"playing":false,"queueLen":3}`),
		Log: "12-21 10:00:01.000 100 100 I Pods: normal\n" +
			"12-21 10:00:02.000 100 100 E Player: HTTP 503 timeout\n" +
			"12-21 10:00:03.000 100 100 E Player: HTTP 503 timeout\n" +
			"12-21 10:00:04.000 100 100 W Sync: \x1b[33mretry scheduled\x1b[0m\n",
	})
	if _, err := fbStore.Submit("phone-dev-1", body1); err != nil {
		t.Fatalf("Submit id1: %v", err)
	}

	// `layer feedback ls --open --json`
	var lsOut bytes.Buffer
	if err := run("feedback", []string{"ls", "--open", "--json"}, &lsOut); err != nil {
		t.Fatalf("feedback ls: %v", err)
	}
	var listed []feedback.RecordMeta
	if err := json.Unmarshal(lsOut.Bytes(), &listed); err != nil || len(listed) != 1 || listed[0].ID != id1 {
		t.Fatalf("unexpected ls output: %s (err=%v)", lsOut.String(), err)
	}

	// `layer feedback pull <id> --out <dir>`
	outDir := filepath.Join(t.TempDir(), "pulled", id1)
	var pullOut bytes.Buffer
	if err := run("feedback", []string{"pull", id1, "--out", outDir}, &pullOut); err != nil {
		t.Fatalf("feedback pull: %v", err)
	}
	if pullOut.Len() > maxTriageEnvelopeBytes {
		t.Fatalf("triage envelope too large: %d > %d", pullOut.Len(), maxTriageEnvelopeBytes)
	}
	if strings.Contains(pullOut.String(), "\x1b[") || strings.Contains(pullOut.String(), "RIFF") {
		t.Fatalf("triage output leaked ANSI or raw binary: %s", pullOut.String())
	}
	var env triageEnvelope
	if err := json.Unmarshal(pullOut.Bytes(), &env); err != nil {
		t.Fatalf("parse triage envelope: %v (%s)", err, pullOut.String())
	}
	if env.Title != "Crash on red episode" {
		t.Fatalf("ANSI not sanitized in title: %q", env.Title)
	}
	if env.LogSummary == nil || env.LogSummary.WarnErrorCount != 3 || len(env.LogSummary.TopSignatures) != 2 {
		t.Fatalf("unexpected logSummary: %+v", env.LogSummary)
	}
	for _, fn := range []string{"report.json", "screenshot.webp", "state.json", "logcat.txt"} {
		fi, err := os.Stat(filepath.Join(outDir, fn))
		if err != nil {
			t.Fatalf("expected file %s missing: %v", fn, err)
		}
		if fi.Mode().Perm() != 0o600 {
			t.Fatalf("file %s mode = %o, want 0600", fn, fi.Mode().Perm())
		}
	}
	shotBytes, _ := os.ReadFile(filepath.Join(outDir, "screenshot.webp"))
	if !bytes.Equal(shotBytes, validWebP) {
		t.Fatal("screenshot.webp content mismatch")
	}

	// Wall 5 on CLI pull: outer appPackage spoofed as allowed (.pods), inner decrypted
	// appPackage is a vault app (.pass) -> pull MUST reject and write ZERO attachment files!
	idSpoof := "1734800010001-2222bbbb"
	bodySpoof := sealSubmitReport(t, pub, idSpoof, "dev.mandel.layer.pods", feedback.DecryptedReport{
		ID:         idSpoof,
		AppPackage: "dev.mandel.layer.pass",
		CreatedAt:  1734800010001,
	}, &feedback.DecryptedAttachments{
		AppPackage:    "dev.mandel.layer.pass",
		ScreenshotB64: base64.StdEncoding.EncodeToString(validWebP),
		Log:           "sensitive vault log",
	})
	if _, err := fbStore.Submit("phone-dev-1", bodySpoof); err != nil {
		t.Fatalf("Submit spoof: %v", err)
	}
	spoofDir := filepath.Join(t.TempDir(), "spoof")
	err = run("feedback", []string{"pull", idSpoof, "--out", spoofDir}, &bytes.Buffer{})
	if !errors.Is(err, feedback.ErrAttachmentDisallowed) {
		t.Fatalf("expected ErrAttachmentDisallowed for spoofed inner package, got %v", err)
	}
	for _, fn := range []string{"screenshot.webp", "state.json", "logcat.txt"} {
		if _, statErr := os.Stat(filepath.Join(spoofDir, fn)); statErr == nil {
			t.Fatalf("attachment file %s must NOT be written for disallowed decrypted package", fn)
		}
	}

	// `layer feedback reply <id> --status resolved --message "..."`
	var replyOut bytes.Buffer
	if err := run("feedback", []string{"reply", id1, "--status", "resolved", "--message", "Fixed in build 42"}, &replyOut); err != nil {
		t.Fatalf("feedback reply: %v", err)
	}
	rec, att, err := fbStore.Get(id1)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Status != feedback.StatusResolved || rec.HasAttachments || len(att) != 0 {
		t.Fatalf("expected resolved + purged attachments, got status=%s hasAtt=%v attLen=%d", rec.Status, rec.HasAttachments, len(att))
	}
	// Phone decrypts and verifies Ed25519 signature of woodear's reply!
	rp, err := feedback.UnsealAndVerifyReply(replyID, pub.ReplyPub, rec.SealedReply, id1)
	if err != nil {
		t.Fatalf("phone UnsealAndVerifyReply: %v", err)
	}
	if rp.Message != "Fixed in build 42" || rp.Status != feedback.StatusResolved {
		t.Fatalf("unexpected verified reply: %+v", rp)
	}

	// `layer feedback delete <id>`
	if err := run("feedback", []string{"delete", id1}, &bytes.Buffer{}); err != nil {
		t.Fatalf("feedback delete: %v", err)
	}
	if _, _, err := fbStore.Get(id1); !errors.Is(err, feedback.ErrDeleted) {
		t.Fatalf("expected ErrDeleted after CLI delete, got %v", err)
	}
}

func TestFeedbackCLIWatchCapAndSeenTracking(t *testing.T) {
	fbStore, key, _, _ := setupFeedbackCLIEnv(t)
	pub, _ := key.Public()

	// Submit 7 open reports.
	for i := 0; i < 7; i++ {
		id := fmt.Sprintf("173480002000%d-0000000%d", i, i)
		b := sealSubmitReport(t, pub, id, "dev.mandel.layer", feedback.DecryptedReport{
			ID:         id,
			AppPackage: "dev.mandel.layer",
			Title:      fmt.Sprintf("Report %d", i),
			Body:       "body text",
			CreatedAt:  1734800020000 + int64(i),
		}, nil)
		if _, err := fbStore.Submit("phone-dev-1", b); err != nil {
			t.Fatal(err)
		}
	}

	inboxRoot := filepath.Join(t.TempDir(), "inbox")
	var out1 bytes.Buffer
	if err := run("feedback", []string{"watch", "--once", "--out", inboxRoot}, &out1); err != nil {
		t.Fatalf("watch --once #1: %v", err)
	}
	lines1 := strings.Split(strings.TrimSpace(out1.String()), "\n")
	if len(lines1) != 5 {
		t.Fatalf("expected 5-per-wake cap on first pass, got %d lines:\n%s", len(lines1), out1.String())
	}

	// Second pass picks up the remaining 2 reports and does not duplicate the first 5.
	var out2 bytes.Buffer
	if err := run("feedback", []string{"watch", "--once", "--out", inboxRoot}, &out2); err != nil {
		t.Fatalf("watch --once #2: %v", err)
	}
	lines2 := strings.Split(strings.TrimSpace(out2.String()), "\n")
	if len(lines2) != 2 {
		t.Fatalf("expected 2 remaining reports on second pass, got %d lines:\n%s", len(lines2), out2.String())
	}

	// Third pass emits nothing, and all 7 reports remain open (watch never mutates status).
	var out3 bytes.Buffer
	if err := run("feedback", []string{"watch", "--once", "--out", inboxRoot}, &out3); err != nil {
		t.Fatalf("watch --once #3: %v", err)
	}
	if strings.TrimSpace(out3.String()) != "" {
		t.Fatalf("expected 0 reports on third pass, got %q", out3.String())
	}
	openItems, err := fbStore.List(true)
	if err != nil || len(openItems) != 7 {
		t.Fatalf("watch must not mutate status: got %d open items (err=%v)", len(openItems), err)
	}
}

func TestFeedbackCLIWatchPoisonPillDoesNotStarveNewerReports(t *testing.T) {
	fbStore, key, _, _ := setupFeedbackCLIEnv(t)
	pub, _ := key.Public()

	// Create a second key so the oldest 6 reports cannot be decrypted (permanent poison pills).
	wrongKey, err := feedback.GenerateMailboxKey()
	if err != nil {
		t.Fatal(err)
	}
	wrongPub, err := wrongKey.Public()
	if err != nil {
		t.Fatal(err)
	}

	// Submit 6 older poison-pill reports (more than watchMaxPerWake = 5!).
	for i := 0; i < 6; i++ {
		id := fmt.Sprintf("173480003000%d-aaaa000%d", i, i)
		b := sealSubmitReport(t, wrongPub, id, "dev.mandel.layer.pods", feedback.DecryptedReport{
			ID:         id,
			AppPackage: "dev.mandel.layer.pods",
			Title:      fmt.Sprintf("Poison %d", i),
			Body:       "unreadable with current key",
			CreatedAt:  1734800030000 + int64(i),
		}, nil)
		if _, err := fbStore.Submit("phone-dev-1", b); err != nil {
			t.Fatal(err)
		}
	}

	// Submit 6 newer valid reports.
	validIDs := make([]string, 6)
	for i := 0; i < 6; i++ {
		id := fmt.Sprintf("173480004000%d-bbbb000%d", i, i)
		validIDs[i] = id
		b := sealSubmitReport(t, pub, id, "dev.mandel.layer.pods", feedback.DecryptedReport{
			ID:         id,
			AppPackage: "dev.mandel.layer.pods",
			Title:      fmt.Sprintf("Valid %d", i),
			Body:       "good body",
			CreatedAt:  1734800040000 + int64(i),
		}, nil)
		if _, err := fbStore.Submit("phone-dev-1", b); err != nil {
			t.Fatal(err)
		}
	}

	inboxRoot := filepath.Join(t.TempDir(), "inbox-poison")

	// Pass 1 must skip the 6 poison pills and still materialize & print the first 5 valid reports!
	var out1 bytes.Buffer
	if err := run("feedback", []string{"watch", "--once", "--out", inboxRoot}, &out1); err != nil {
		t.Fatalf("watch --once #1: %v", err)
	}
	lines1 := strings.Split(strings.TrimSpace(out1.String()), "\n")
	if len(lines1) != 5 {
		t.Fatalf("expected 5 materialized valid reports despite 6 older poison pills, got %d:\n%s", len(lines1), out1.String())
	}
	for i := 0; i < 5; i++ {
		var env triageEnvelope
		if err := json.Unmarshal([]byte(lines1[i]), &env); err != nil {
			t.Fatalf("parse line %d: %v", i, err)
		}
		if env.ID != validIDs[i] {
			t.Fatalf("line %d id = %s, want %s", i, env.ID, validIDs[i])
		}
	}

	// Pass 2 must materialize & print the 6th valid report.
	var out2 bytes.Buffer
	if err := run("feedback", []string{"watch", "--once", "--out", inboxRoot}, &out2); err != nil {
		t.Fatalf("watch --once #2: %v", err)
	}
	lines2 := strings.Split(strings.TrimSpace(out2.String()), "\n")
	if len(lines2) != 1 {
		t.Fatalf("expected 1 remaining valid report on pass #2, got %d:\n%s", len(lines2), out2.String())
	}
	var env6 triageEnvelope
	if err := json.Unmarshal([]byte(lines2[0]), &env6); err != nil || env6.ID != validIDs[5] {
		t.Fatalf("pass #2 envelope = %+v (err=%v), want id %s", env6, err, validIDs[5])
	}
}

func TestFeedbackCLILsSanitizesAppPackage(t *testing.T) {
	// Even if a pre-existing on-disk record has control/ANSI escapes in AppPackage,
	// `layer feedback ls` must sanitize it before writing to stdout.
	t.Setenv("LAYER_HOME", t.TempDir())
	storeDir := filepath.Join(t.TempDir(), "feedback")
	fbStore, err := feedback.NewStore(storeDir, feedback.StoreOptions{})
	if err != nil {
		t.Fatal(err)
	}
	const id = "1734800050000-cafe1234"
	rawRec, _ := json.Marshal(feedback.Record{
		RecordMeta: feedback.RecordMeta{
			ID:         id,
			AppPackage: "dev.mandel.\x1b[31mred\x1b[0m\nline2\x07",
			DeviceID:   "phone-dev-1",
			CreatedAt:  1734800050000,
			ReceivedAt: 1734800050000,
			UpdatedAt:  1734800050000,
			Status:     feedback.StatusOpen,
		},
		SealedReport: base64.StdEncoding.EncodeToString([]byte("sealed")),
	})
	if err := os.WriteFile(filepath.Join(storeDir, "items", id+".json"), rawRec, 0o600); err != nil {
		t.Fatal(err)
	}

	hub := agentdoor.NewHub()
	hub.Feedback = fbStore
	sockPath := filepath.Join(t.TempDir(), "agent-door.sock")
	ctx, cancel := context.WithCancel(context.Background())
	errCh := make(chan error, 1)
	go func() { errCh <- hub.ServeUnix(ctx, sockPath, nil) }()
	for i := 0; i < 50; i++ {
		if _, err := os.Stat(sockPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Cleanup(func() {
		cancel()
		hub.CloseAll()
		<-errCh
	})
	t.Setenv("LAYER_AGENT_DOOR_SOCK", sockPath)

	var lsOut bytes.Buffer
	if err := run("feedback", []string{"ls"}, &lsOut); err != nil {
		t.Fatalf("feedback ls: %v", err)
	}
	outStr := lsOut.String()
	if strings.Contains(outStr, "\x1b") || strings.Contains(outStr, "\x07") {
		t.Fatalf("feedback ls leaked raw escape/control bytes: %q", outStr)
	}
	lines := strings.Split(strings.TrimSpace(outStr), "\n")
	if len(lines) != 1 || !strings.Contains(lines[0], "dev.mandel.red line2") {
		t.Fatalf("unexpected sanitized ls output: %q", outStr)
	}
}
