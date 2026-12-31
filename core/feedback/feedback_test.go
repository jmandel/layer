package feedback

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestCryptoRoundTripAndTamperRejection(t *testing.T) {
	key, err := GenerateMailboxKey()
	if err != nil {
		t.Fatalf("GenerateMailboxKey: %v", err)
	}
	keyPath := filepath.Join(t.TempDir(), "nested", "feedback.key")
	if err := SaveMailboxKey(keyPath, key); err != nil {
		t.Fatalf("SaveMailboxKey: %v", err)
	}
	fi, err := os.Stat(keyPath)
	if err != nil {
		t.Fatalf("stat key: %v", err)
	}
	if fi.Mode().Perm() != 0o600 {
		t.Fatalf("key mode = %o, want 0600", fi.Mode().Perm())
	}
	loaded, err := LoadMailboxKey(keyPath)
	if err != nil {
		t.Fatalf("LoadMailboxKey: %v", err)
	}
	pub, err := loaded.Public()
	if err != nil {
		t.Fatalf("Public: %v", err)
	}

	// Age seal & unseal round-trip.
	plain := []byte(`{"id":"1734800000000-a1b2c3d4","body":"hello encrypted world"}`)
	ct, err := SealToRecipient(pub.AgeRecipient, plain)
	if err != nil {
		t.Fatalf("SealToRecipient: %v", err)
	}
	if bytes.Contains(ct, []byte("hello encrypted world")) {
		t.Fatal("ciphertext contains plaintext")
	}
	got, err := UnsealWithIdentity(loaded.AgeIdentity, ct)
	if err != nil {
		t.Fatalf("UnsealWithIdentity: %v", err)
	}
	if !bytes.Equal(got, plain) {
		t.Fatalf("unsealed mismatch: got %q want %q", got, plain)
	}

	// Wrong key fails.
	otherKey, err := GenerateMailboxKey()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := UnsealWithIdentity(otherKey.AgeIdentity, ct); err == nil {
		t.Fatal("expected decryption with wrong key to fail")
	}

	// Reply key + signed & sealed reply round-trip.
	replyID, replyRecip, err := GenerateReplyKey()
	if err != nil {
		t.Fatalf("GenerateReplyKey: %v", err)
	}
	const reportID = "1734800000000-a1b2c3d4"
	const repliedAt int64 = 1734800123456
	sealedReply, err := SealReply(loaded, replyRecip, reportID, StatusResolved, repliedAt, "Fixed in v1.2")
	if err != nil {
		t.Fatalf("SealReply: %v", err)
	}
	rp, err := UnsealAndVerifyReply(replyID, pub.ReplyPub, sealedReply, reportID)
	if err != nil {
		t.Fatalf("UnsealAndVerifyReply: %v", err)
	}
	if rp.Status != StatusResolved || rp.Message != "Fixed in v1.2" || rp.RepliedAt != repliedAt {
		t.Fatalf("unexpected reply payload: %+v", rp)
	}

	// Wrong expected ID rejected.
	if _, err := UnsealAndVerifyReply(replyID, pub.ReplyPub, sealedReply, "1734800000000-deadbeef"); err == nil {
		t.Fatal("expected mismatched expectedID to fail")
	}
	// Wrong reply public key rejected.
	otherPub, _ := otherKey.Public()
	if _, err := UnsealAndVerifyReply(replyID, otherPub.ReplyPub, sealedReply, reportID); err == nil {
		t.Fatal("expected wrong replyPub to fail verification")
	}
	// Tampered message / status / timestamp rejected.
	if err := VerifyReply(pub.ReplyPub, reportID, StatusResolved, repliedAt, "Tampered", rp.Sig); err == nil {
		t.Fatal("expected tampered message to fail")
	}
	if err := VerifyReply(pub.ReplyPub, reportID, StatusOpen, repliedAt, rp.Message, rp.Sig); err == nil {
		t.Fatal("expected tampered status to fail")
	}
	if err := VerifyReply(pub.ReplyPub, reportID, StatusResolved, repliedAt+1, rp.Message, rp.Sig); err == nil {
		t.Fatal("expected tampered timestamp to fail")
	}
}

func TestValidIDAndWall5Allowlist(t *testing.T) {
	valid := []string{"1734800000000-a1b2c3d4", "0000000000000-00000000", "9999999999999-deadbeef"}
	for _, id := range valid {
		if !ValidID(id) {
			t.Errorf("ValidID(%q) = false, want true", id)
		}
	}
	invalid := []string{
		"", "fb-1234", "173480000000-a1b2c3d4", "17348000000000-a1b2c3d4",
		"1734800000000-A1B2C3D4", "1734800000000-a1b2c3d", "../1734800000000-a1b2c3d4",
		"1734800000000-a1b2c3d4\n",
	}
	for _, id := range invalid {
		if ValidID(id) {
			t.Errorf("ValidID(%q) = true, want false", id)
		}
	}

	allowed := []string{"dev.mandel.layer", "dev.mandel.layer.pods", "dev.mandel.layer.scroll", "dev.mandel.layer.helm", "dev.mandel.layer.leaf"}
	if len(AllowedAttachmentPackages) != len(allowed) {
		t.Fatalf("unexpected attachment packages: %v", AllowedAttachmentPackages)
	}
	for _, pkg := range allowed {
		if !IsAttachmentAllowed(pkg) {
			t.Errorf("IsAttachmentAllowed(%q) = false, want true", pkg)
		}
	}
	for _, pkg := range []string{
		"", "dev.mandel.layer.pass", "dev.mandel.layer.totp",
		"dev.mandel.layer.pass.debug", "dev.mandel.layer.totp.staging",
		"dev.mandel.layer.pods.debug", "dev.mandel.layer.reed", "dev.mandel.layer.scroll.debug", "com.example.other",
		"dev.mandel.layer.debug", "dev.mandel.layer.helm.debug", "dev.mandel.layer.leaf.debug", " dev.mandel.layer", "dev.mandel.layer.leaf ",
	} {
		if IsAttachmentAllowed(pkg) {
			t.Errorf("IsAttachmentAllowed(%q) = true, want false", pkg)
		}
	}
}

func makeSubmitBody(t *testing.T, id, pkg string, createdAt int64, reportBytes, attBytes []byte) []byte {
	t.Helper()
	req := SubmitRequest{
		ID:             id,
		AppPackage:     pkg,
		CreatedAt:      createdAt,
		HasAttachments: len(attBytes) > 0,
		SealedReport:   base64.StdEncoding.EncodeToString(reportBytes),
	}
	if len(attBytes) > 0 {
		req.SealedAttachments = base64.StdEncoding.EncodeToString(attBytes)
		req.AttMeta = &AttMeta{ShotBytes: len(attBytes)}
	}
	b, err := json.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestStoreIdempotencyTombstonesAndWall5(t *testing.T) {
	stamp := filepath.Join(t.TempDir(), "feedback-received")
	st, err := NewStore(t.TempDir(), StoreOptions{ReceivedStamp: stamp})
	if err != nil {
		t.Fatal(err)
	}

	evCh, unsub := st.Subscribe()
	defer unsub()

	// Wall 5: disallowed package with attachments rejected.
	for _, badPkg := range []string{"dev.mandel.layer.pass", "dev.mandel.layer.totp", "dev.mandel.layer.pass.debug", "com.evil.app"} {
		body := makeSubmitBody(t, "1734800000001-aaaa0001", badPkg, 1734800000001, []byte("rep"), []byte("secret-shot"))
		if _, err := st.Submit("dev1", body); !errors.Is(err, ErrAttachmentDisallowed) {
			t.Fatalf("pkg %q with attachment: got err=%v, want ErrAttachmentDisallowed", badPkg, err)
		}
	}
	// Disallowed package WITHOUT attachments IS allowed (text-only report).
	textOnly := makeSubmitBody(t, "1734800000001-aaaa0002", "dev.mandel.layer.pass", 1734800000001, []byte("rep-text"), nil)
	res0, err := st.Submit("dev1", textOnly)
	if err != nil || res0.Duplicate {
		t.Fatalf("text-only pass report failed: res=%+v err=%v", res0, err)
	}
	select {
	case ev := <-evCh:
		if ev.ID != "1734800000001-aaaa0002" {
			t.Fatalf("unexpected event: %+v", ev)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for subscribe event")
	}
	if fi, err := os.Stat(stamp); err != nil || fi.Mode().Perm() != 0o644 {
		t.Fatalf("received stamp stat: fi=%v err=%v", fi, err)
	}

	// Allowed package with attachment.
	id1 := "1734800000002-bbbb0001"
	body1 := makeSubmitBody(t, id1, "dev.mandel.layer.pods", 1734800000002, []byte("sealed-rep-1"), []byte("sealed-att-1"))
	res1, err := st.Submit("dev1", body1)
	if err != nil || res1.Duplicate || res1.Status != StatusOpen {
		t.Fatalf("first submit: res=%+v err=%v", res1, err)
	}

	// Exact duplicate -> Duplicate=true, same SHA256.
	resDup, err := st.Submit("dev1", body1)
	if err != nil || !resDup.Duplicate || resDup.SHA256 != res1.SHA256 {
		t.Fatalf("duplicate submit: res=%+v err=%v", resDup, err)
	}

	// Same ID + different bytes -> ErrConflict.
	bodyConflict := makeSubmitBody(t, id1, "dev.mandel.layer.pods", 1734800000002, []byte("different-rep"), []byte("sealed-att-1"))
	if _, err := st.Submit("dev1", bodyConflict); !errors.Is(err, ErrConflict) {
		t.Fatalf("conflict submit: got err=%v, want ErrConflict", err)
	}

	// DeleteAttachments removes attachment but preserves report.
	if err := st.DeleteAttachments(id1); err != nil {
		t.Fatalf("DeleteAttachments: %v", err)
	}
	rec, att, err := st.Get(id1)
	if err != nil || rec.HasAttachments || rec.AttachmentsEvicted || len(att) != 0 {
		t.Fatalf("after DeleteAttachments: rec=%+v attLen=%d err=%v", rec, len(att), err)
	}

	// Delete existing -> tombstoned -> re-POST returns ErrDeleted.
	if err := st.Delete(id1); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	if _, err := st.Submit("dev1", body1); !errors.Is(err, ErrDeleted) {
		t.Fatalf("submit after delete: got err=%v, want ErrDeleted", err)
	}
	if err := st.DeleteAttachments(id1); !errors.Is(err, ErrDeleted) {
		t.Fatalf("DeleteAttachments after delete: got err=%v, want ErrDeleted", err)
	}

	// Delete unknown ID STILL writes tombstone!
	unknownID := "1734800000099-cccccccc"
	if err := st.Delete(unknownID); err != nil {
		t.Fatalf("Delete unknown: %v", err)
	}
	bodyUnknown := makeSubmitBody(t, unknownID, "dev.mandel.layer", 1734800000099, []byte("late"), nil)
	if _, err := st.Submit("dev1", bodyUnknown); !errors.Is(err, ErrDeleted) {
		t.Fatalf("submit after deleting unknown id: got err=%v, want ErrDeleted", err)
	}

	// Invalid AppPackage (control chars or >128 chars) rejected even on text-only reports.
	for i, badPkg := range []string{
		"dev.mandel.\x1b[31mred\x1b[0m",
		"dev.mandel.layer\nforged",
		"dev.mandel.layer\x07",
		strings.Repeat("a", MaxAppPackageLen+1),
	} {
		idBad := fmt.Sprintf("173480000010%d-dddd000%d", i, i)
		bodyBad := makeSubmitBody(t, idBad, badPkg, 1734800000100+int64(i), []byte("rep"), nil)
		if _, err := st.Submit("dev1", bodyBad); !errors.Is(err, ErrInvalidRequest) {
			t.Fatalf("bad appPackage %q: got err=%v, want ErrInvalidRequest", badPkg, err)
		}
	}
	// Empty AppPackage (user toggled off context) and 128-char AppPackage are allowed for text-only reports.
	for i, okPkg := range []string{"", strings.Repeat("b", MaxAppPackageLen)} {
		idOk := fmt.Sprintf("173480000011%d-eeee000%d", i, i)
		bodyOk := makeSubmitBody(t, idOk, okPkg, 1734800000110+int64(i), []byte("rep"), nil)
		if _, err := st.Submit("dev1", bodyOk); err != nil {
			t.Fatalf("valid text-only appPackage len=%d: unexpected err=%v", len(okPkg), err)
		}
	}
}

func TestStoreQuotaEvictionOrderAndNeverEvictsReportText(t *testing.T) {
	// Quota sized to hold ~4 JSON records + ~2 attachments of 4000 bytes each (~10 KiB).
	st, err := NewStore(t.TempDir(), StoreOptions{MaxBytes: 10_000})
	if err != nil {
		t.Fatal(err)
	}

	att4k := bytes.Repeat([]byte("A"), 4000)
	rep := []byte("small-sealed-report")

	// Submit 2 open reports with 4000B attachments (total ~8.7 KiB <= 10 KiB).
	idOpenOld := "1734800001000-00000001"
	idResolved := "1734800002000-00000002"
	if _, err := st.Submit("dev1", makeSubmitBody(t, idOpenOld, "dev.mandel.layer.pods", 1734800001000, rep, att4k)); err != nil {
		t.Fatalf("submit open old: %v", err)
	}
	if _, err := st.Submit("dev1", makeSubmitBody(t, idResolved, "dev.mandel.layer.pods", 1734800002000, rep, att4k)); err != nil {
		t.Fatalf("submit resolved: %v", err)
	}
	// Resolve the newer report WITHOUT purging its attachment yet.
	if err := st.Reply(idResolved, StatusResolved, 1734800002500, base64.StdEncoding.EncodeToString([]byte("sealed-reply")), false); err != nil {
		t.Fatalf("reply: %v", err)
	}

	// Submit a 3rd report with 4000B attachment -> must evict RESOLVED report's attachment FIRST (even though it's newer than openOld!).
	idOpenNew := "1734800003000-00000003"
	if _, err := st.Submit("dev1", makeSubmitBody(t, idOpenNew, "dev.mandel.layer.scroll", 1734800003000, rep, att4k)); err != nil {
		t.Fatalf("submit open new: %v", err)
	}

	recRes, attRes, err := st.Get(idResolved)
	if err != nil {
		t.Fatalf("get resolved: %v", err)
	}
	if recRes.HasAttachments || !recRes.AttachmentsEvicted || len(attRes) != 0 {
		t.Fatalf("expected resolved attachment evicted, got hasAtt=%v evicted=%v attLen=%d",
			recRes.HasAttachments, recRes.AttachmentsEvicted, len(attRes))
	}
	if recRes.SealedReport == "" {
		t.Fatal("resolved report text was lost!")
	}
	recOpenOld, attOpenOld, err := st.Get(idOpenOld)
	if err != nil || !recOpenOld.HasAttachments || len(attOpenOld) != 4000 {
		t.Fatalf("expected openOld attachment preserved, got hasAtt=%v attLen=%d err=%v",
			recOpenOld.HasAttachments, len(attOpenOld), err)
	}

	// Submit a 4th report with 4000B attachment -> must evict oldest OPEN attachment (idOpenOld).
	idOpenNewest := "1734800004000-00000004"
	if _, err := st.Submit("dev1", makeSubmitBody(t, idOpenNewest, "dev.mandel.layer", 1734800004000, rep, att4k)); err != nil {
		t.Fatalf("submit open newest: %v", err)
	}
	recOpenOld, _, err = st.Get(idOpenOld)
	if err != nil || recOpenOld.HasAttachments || !recOpenOld.AttachmentsEvicted {
		t.Fatalf("expected openOld attachment evicted, got rec=%+v err=%v", recOpenOld, err)
	}

	// Now fill remaining quota with text-only reports until a new report exceeds quota -> must return ErrQuotaExceeded (507)
	// and NEVER evict any existing report JSON!
	smallQuota, err := NewStore(t.TempDir(), StoreOptions{MaxBytes: 1200})
	if err != nil {
		t.Fatal(err)
	}
	bigRep := bytes.Repeat([]byte("R"), 400)
	if _, err := smallQuota.Submit("dev1", makeSubmitBody(t, "1734800005000-00000001", "dev.mandel.layer", 1734800005000, bigRep, nil)); err != nil {
		t.Fatalf("smallQuota #1: %v", err)
	}
	if _, err := smallQuota.Submit("dev1", makeSubmitBody(t, "1734800005001-00000002", "dev.mandel.layer", 1734800005001, bigRep, nil)); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("smallQuota #2: got err=%v, want ErrQuotaExceeded", err)
	}
	// Verify report #1 is still intact!
	items, err := smallQuota.List(false)
	if err != nil || len(items) != 1 || items[0].ID != "1734800005000-00000001" {
		t.Fatalf("expected existing report preserved after 507, got items=%+v err=%v", items, err)
	}

	// Also verify incoming > MaxBytes fails fast without destroying existing attachments!
	stPreserve, err := NewStore(t.TempDir(), StoreOptions{MaxBytes: 5000})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := stPreserve.Submit("dev1", makeSubmitBody(t, "1734800006000-00000001", "dev.mandel.layer", 1734800006000, rep, bytes.Repeat([]byte("X"), 3000))); err != nil {
		t.Fatal(err)
	}
	if _, err := stPreserve.Submit("dev1", makeSubmitBody(t, "1734800006001-00000002", "dev.mandel.layer", 1734800006001, rep, bytes.Repeat([]byte("Y"), 6000))); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("oversized incoming: got %v, want ErrQuotaExceeded", err)
	}
	recKeep, attKeep, err := stPreserve.Get("1734800006000-00000001")
	if err != nil || !recKeep.HasAttachments || len(attKeep) != 3000 {
		t.Fatalf("existing attachment should not be destroyed when incoming cannot fit: hasAtt=%v attLen=%d err=%v",
			recKeep.HasAttachments, len(attKeep), err)
	}

	// Check List ordering is newest-first.
	all, err := st.List(false)
	if err != nil || len(all) != 4 {
		t.Fatalf("expected 4 records preserved, got %d err=%v", len(all), err)
	}
	for i := 1; i < len(all); i++ {
		if all[i-1].CreatedAt < all[i].CreatedAt {
			t.Fatalf("List not sorted newest-first: %+v", all)
		}
	}
	_ = fmt.Sprintf("verified %d records", len(all))
}
