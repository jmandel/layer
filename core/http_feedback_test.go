package core

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"personal-layer/core/feedback"
)

func setupFeedbackServer(t *testing.T, opts feedback.StoreOptions) (*Server, *Device, *Device, *Device, *httptest.Server) {
	t.Helper()
	woodear := must(NewDevice("woodear"))
	phone := must(NewDevice("fold"))
	outsider := must(NewDevice("outsider"))

	store := DirStore{Root: t.TempDir()}
	w := must(Create(woodear, store))
	ok(t, w.AddDevice(phone.Card()))
	relay := must(OpenRelay(store, woodear.ID()))

	srv := NewServer(relay)
	srv.Owner = woodear.ID()
	fb, err := feedback.NewStore(t.TempDir(), opts)
	if err != nil {
		t.Fatal(err)
	}
	srv.Feedback = fb
	hs := httptest.NewServer(srv)
	t.Cleanup(hs.Close)
	return srv, woodear, phone, outsider, hs
}

func signedFeedbackReq(t *testing.T, dev *Device, baseURL, method, target string, body []byte) (*http.Response, []byte) {
	t.Helper()
	when := strconv.FormatInt(time.Now().UnixMilli(), 10)
	sig, err := dev.SignHTTP(method, target, when, body)
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest(method, baseURL+target, bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("X-Layer-Device", dev.ID())
	req.Header.Set("X-Layer-Time", when)
	req.Header.Set("X-Layer-Sig", base64.StdEncoding.EncodeToString(sig))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var buf bytes.Buffer
	_, _ = buf.ReadFrom(resp.Body)
	return resp, buf.Bytes()
}

func TestHTTPFeedbackUnconfiguredReturns404(t *testing.T) {
	woodear := must(NewDevice("woodear"))
	phone := must(NewDevice("fold"))
	store := DirStore{Root: t.TempDir()}
	w := must(Create(woodear, store))
	ok(t, w.AddDevice(phone.Card()))
	srv := NewServer(w) // Feedback == nil (like on phones)
	hs := httptest.NewServer(srv)
	defer hs.Close()

	resp, _ := signedFeedbackReq(t, phone, hs.URL, http.MethodGet, "/v1/feedback?nonce=n1", nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("unconfigured server status = %d, want 404", resp.StatusCode)
	}
	if resp.Header.Get("X-Layer-Feedback") == "enabled" {
		t.Fatal("unconfigured server should not set X-Layer-Feedback: enabled")
	}
}

func TestHTTPFeedbackAuthReplaySizeCapAndDeviceID(t *testing.T) {
	_, _, phone, outsider, hs := setupFeedbackServer(t, feedback.StoreOptions{})

	// Missing nonce rejected on POST, GET, DELETE.
	for _, tc := range []struct{ method, path string }{
		{http.MethodGet, "/v1/feedback"},
		{http.MethodPost, "/v1/feedback"},
		{http.MethodDelete, "/v1/feedback?id=1734800000001-a1b2c3d4"},
	} {
		resp, _ := signedFeedbackReq(t, phone, hs.URL, tc.method, tc.path, nil)
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("%s %s without nonce: status = %d, want 400", tc.method, tc.path, resp.StatusCode)
		}
	}

	// Outsider rejected with 401.
	resp, _ := signedFeedbackReq(t, outsider, hs.URL, http.MethodGet, "/v1/feedback?nonce=out1", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("outsider status = %d, want 401", resp.StatusCode)
	}

	// Body > 384 KiB rejected with 413.
	huge := bytes.Repeat([]byte("x"), feedback.MaxRequestBodyBytes+10)
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=big1", huge)
	if resp.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("oversized body status = %d, want 413", resp.StatusCode)
	}

	// Replay protection on GET, POST, DELETE.
	// 1. GET with nonce=r1 succeeds once, second time fails 401.
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodGet, "/v1/feedback?nonce=r1", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("first GET status = %d, want 200", resp.StatusCode)
	}
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodGet, "/v1/feedback?nonce=r1", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("replayed GET status = %d, want 401", resp.StatusCode)
	}

	// 2. POST with forged deviceId in body: server MUST derive deviceId from verified card!
	forgedBody, _ := json.Marshal(map[string]any{
		"id":           "1734800000010-12345678",
		"deviceId":     "forged-device-id",
		"appPackage":   "dev.mandel.layer.pods",
		"createdAt":    1734800000010,
		"sealedReport": base64.StdEncoding.EncodeToString([]byte("sealed-payload")),
	})
	resp, body := signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=p1", forgedBody)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("POST status = %d (%s), want 201", resp.StatusCode, body)
	}
	// Replay of POST nonce=p1 rejected 401.
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=p1", forgedBody)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("replayed POST status = %d, want 401", resp.StatusCode)
	}

	// Verify GET returns verified phone.ID() (not forged) and never leaks sealedReport/sealedAttachments.
	resp, body = signedFeedbackReq(t, phone, hs.URL, http.MethodGet, "/v1/feedback?nonce=g2", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET status = %d, want 200", resp.StatusCode)
	}
	if strings.Contains(string(body), "sealedReport") || strings.Contains(string(body), "sealedAttachments") {
		t.Fatalf("GET leaked sealed report/attachments: %s", body)
	}
	var listResp struct {
		Items []feedback.RecordMeta `json:"items"`
	}
	if err := json.Unmarshal(body, &listResp); err != nil || len(listResp.Items) != 1 {
		t.Fatalf("unexpected GET body: %s (err=%v)", body, err)
	}
	if listResp.Items[0].DeviceID != phone.ID() {
		t.Fatalf("deviceId = %q, want verified %q", listResp.Items[0].DeviceID, phone.ID())
	}

	// 3. DELETE with nonce=d1 succeeds (204), replay rejected (401).
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback?id=1734800000010-12345678&nonce=d1", nil)
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("DELETE status = %d, want 204", resp.StatusCode)
	}
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback?id=1734800000010-12345678&nonce=d1", nil)
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("replayed DELETE status = %d, want 401", resp.StatusCode)
	}
}

func TestHTTPFeedbackIdempotencyWall5AndQuota(t *testing.T) {
	_, _, phone, _, hs := setupFeedbackServer(t, feedback.StoreOptions{MaxBytes: 4000})

	// Wall 5: vault/disallowed packages with attachments -> 422.
	for i, pkg := range []string{"dev.mandel.layer.pass", "dev.mandel.layer.totp", "dev.mandel.layer.pass.debug", "org.other.app"} {
		b, _ := json.Marshal(feedback.SubmitRequest{
			ID:                "1734800000100-0000000" + strconv.Itoa(i),
			AppPackage:        pkg,
			CreatedAt:         1734800000100 + int64(i),
			HasAttachments:    true,
			SealedReport:      base64.StdEncoding.EncodeToString([]byte("rep")),
			SealedAttachments: base64.StdEncoding.EncodeToString([]byte("att")),
		})
		resp, _ := signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=w5-"+strconv.Itoa(i), b)
		if resp.StatusCode != http.StatusUnprocessableEntity {
			t.Fatalf("pkg %q with att: status = %d, want 422", pkg, resp.StatusCode)
		}
	}

	// Allowed package -> 201, exact duplicate -> 200, conflict -> 409.
	b1, _ := json.Marshal(feedback.SubmitRequest{
		ID:                "1734800000200-abcdef01",
		AppPackage:        "dev.mandel.layer.pods",
		CreatedAt:         1734800000200,
		HasAttachments:    true,
		SealedReport:      base64.StdEncoding.EncodeToString([]byte("rep1")),
		SealedAttachments: base64.StdEncoding.EncodeToString([]byte("att1")),
	})
	resp, body := signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=idemp-1", b1)
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create status = %d (%s), want 201", resp.StatusCode, body)
	}
	var sr1 feedback.SubmitResponse
	_ = json.Unmarshal(body, &sr1)

	resp, body = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=idemp-2", b1)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("duplicate status = %d (%s), want 200", resp.StatusCode, body)
	}
	var srDup feedback.SubmitResponse
	_ = json.Unmarshal(body, &srDup)
	if !srDup.Duplicate || srDup.SHA256 != sr1.SHA256 || srDup.ID != sr1.ID {
		t.Fatalf("unexpected duplicate response: %+v", srDup)
	}

	bConflict, _ := json.Marshal(feedback.SubmitRequest{
		ID:           "1734800000200-abcdef01",
		AppPackage:   "dev.mandel.layer.pods",
		CreatedAt:    1734800000200,
		SealedReport: base64.StdEncoding.EncodeToString([]byte("rep-changed")),
	})
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=idemp-3", bConflict)
	if resp.StatusCode != http.StatusConflict {
		t.Fatalf("conflict status = %d, want 409", resp.StatusCode)
	}

	// DELETE /v1/feedback/attachments -> 200 on existing, 404 on unknown; both echo JSON "id".
	resp, body = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback/attachments?id=1734800000200-abcdef01&nonce=da-1", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("delete attachments status = %d, want 200", resp.StatusCode)
	}
	var attResp map[string]any
	if err := json.Unmarshal(body, &attResp); err != nil || attResp["id"] != "1734800000200-abcdef01" || attResp["hasAttachments"] != false {
		t.Fatalf("delete attachments 200 body = %s (err=%v), want matching id + hasAttachments=false", body, err)
	}
	resp, body = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback/attachments?id=1734800000999-ffffffff&nonce=da-2", nil)
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("delete attachments unknown status = %d, want 404", resp.StatusCode)
	}
	var att404 map[string]string
	if err := json.Unmarshal(body, &att404); err != nil || att404["id"] != "1734800000999-ffffffff" || att404["error"] != "not found" {
		t.Fatalf("delete attachments 404 body = %s (err=%v), want matching id + error=not found", body, err)
	}

	// DELETE -> 204, then re-POST -> 410 Gone, then DELETE attachments -> 410 Gone echoing "id".
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback?id=1734800000200-abcdef01&nonce=del-1", nil)
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("delete status = %d, want 204", resp.StatusCode)
	}
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=del-2", b1)
	if resp.StatusCode != http.StatusGone {
		t.Fatalf("post after delete status = %d, want 410", resp.StatusCode)
	}
	resp, body = signedFeedbackReq(t, phone, hs.URL, http.MethodDelete, "/v1/feedback/attachments?id=1734800000200-abcdef01&nonce=del-3", nil)
	if resp.StatusCode != http.StatusGone {
		t.Fatalf("delete attachments after delete status = %d, want 410", resp.StatusCode)
	}
	var att410 map[string]string
	if err := json.Unmarshal(body, &att410); err != nil || att410["id"] != "1734800000200-abcdef01" {
		t.Fatalf("delete attachments 410 body = %s (err=%v), want matching id", body, err)
	}

	// Invalid appPackage (control chars or >128 chars) -> 400 even on text-only reports.
	for i, badPkg := range []string{"dev.mandel.\x1b[31mred", "dev.mandel\nnewline", strings.Repeat("a", 129)} {
		badReq, _ := json.Marshal(feedback.SubmitRequest{
			ID:           "1734800000250-0000000" + strconv.Itoa(i),
			AppPackage:   badPkg,
			CreatedAt:    1734800000250 + int64(i),
			SealedReport: base64.StdEncoding.EncodeToString([]byte("rep")),
		})
		resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=badpkg-"+strconv.Itoa(i), badReq)
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("bad appPackage #%d: status = %d, want 400", i, resp.StatusCode)
		}
	}

	// Quota exceeded -> 507 Insufficient Storage.
	bigRep, _ := json.Marshal(feedback.SubmitRequest{
		ID:           "1734800000300-abcdef02",
		AppPackage:   "dev.mandel.layer",
		CreatedAt:    1734800000300,
		SealedReport: base64.StdEncoding.EncodeToString(bytes.Repeat([]byte("Z"), 5000)),
	})
	resp, _ = signedFeedbackReq(t, phone, hs.URL, http.MethodPost, "/v1/feedback?nonce=q-1", bigRep)
	if resp.StatusCode != http.StatusInsufficientStorage {
		t.Fatalf("quota full status = %d, want 507", resp.StatusCode)
	}
}
