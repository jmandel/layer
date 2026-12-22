package feedback

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	// TombstoneRetention ensures tombstones outlive any phone outbox (90 days).
	TombstoneRetention = 90 * 24 * time.Hour

	// MaxAppPackageLen caps req.AppPackage to prevent oversized / control-injected metadata.
	MaxAppPackageLen = 128
)

var (
	ErrInvalidID            = errors.New("invalid feedback id")
	ErrInvalidRequest       = errors.New("invalid feedback request")
	ErrAttachmentDisallowed = errors.New("attachments not allowed for appPackage")
	ErrConflict             = errors.New("feedback id conflict")
	ErrDeleted              = errors.New("feedback item was deleted")
	ErrNotFound             = errors.New("feedback item not found")
	ErrQuotaExceeded        = errors.New("feedback mailbox storage quota exceeded")
)

// StoreOptions configures a feedback mailbox Store.
type StoreOptions struct {
	// MaxBytes caps total mailbox disk usage (default DefaultMaxStoreBytes = 25 MiB).
	MaxBytes int64
	// ReceivedStamp, if non-empty, is rewritten (mode 0644) whenever a new report arrives.
	ReceivedStamp string
	// TombstoneRetention overrides the 90-day default (useful for tests).
	TombstoneRetention time.Duration
	// Now overrides time.Now (useful for tests).
	Now func() time.Time
}

// Store is the sole-writer on-disk feedback mailbox managed by `layer serve`.
// All state transitions are guarded by mu (independent of core.Server.mu).
type Store struct {
	root               string
	itemsDir           string
	tombstonesDir      string
	maxBytes           int64
	receivedStamp      string
	tombstoneRetention time.Duration
	nowFn              func() time.Time

	mu   sync.Mutex
	subM sync.Mutex
	subs map[uint64]chan Event
	next uint64
}

type tombstone struct {
	ID        string `json:"id"`
	DeletedAt int64  `json:"deletedAt"`
}

// NewStore opens or initializes a feedback mailbox directory at root.
func NewStore(root string, opts StoreOptions) (*Store, error) {
	if root == "" {
		return nil, errors.New("feedback store root is required")
	}
	itemsDir := filepath.Join(root, "items")
	tombDir := filepath.Join(root, "tombstones")
	if err := os.MkdirAll(itemsDir, 0o700); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(tombDir, 0o700); err != nil {
		return nil, err
	}
	maxBytes := opts.MaxBytes
	if maxBytes <= 0 {
		maxBytes = DefaultMaxStoreBytes
	}
	ret := opts.TombstoneRetention
	if ret <= 0 {
		ret = TombstoneRetention
	}
	nowFn := opts.Now
	if nowFn == nil {
		nowFn = time.Now
	}
	return &Store{
		root:               root,
		itemsDir:           itemsDir,
		tombstonesDir:      tombDir,
		maxBytes:           maxBytes,
		receivedStamp:      opts.ReceivedStamp,
		tombstoneRetention: ret,
		nowFn:              nowFn,
		subs:               map[uint64]chan Event{},
	}, nil
}

func (s *Store) itemPath(id string) string      { return filepath.Join(s.itemsDir, id+".json") }
func (s *Store) attPath(id string) string       { return filepath.Join(s.itemsDir, id+".att.age") }
func (s *Store) tombstonePath(id string) string { return filepath.Join(s.tombstonesDir, id+".tomb") }

// Subscribe registers an in-process listener notified whenever a new report is stored.
// Call the returned cancel function when done to avoid leaking the channel.
func (s *Store) Subscribe() (<-chan Event, func()) {
	ch := make(chan Event, 64)
	s.subM.Lock()
	s.next++
	id := s.next
	s.subs[id] = ch
	s.subM.Unlock()
	return ch, func() {
		s.subM.Lock()
		if c, ok := s.subs[id]; ok {
			delete(s.subs, id)
			close(c)
		}
		s.subM.Unlock()
	}
}

func (s *Store) broadcast(ev Event) {
	s.subM.Lock()
	for _, ch := range s.subs {
		select {
		case ch <- ev:
		default:
		}
	}
	s.subM.Unlock()
}

func (s *Store) touchReceivedStamp() {
	if s.receivedStamp == "" {
		return
	}
	_ = os.MkdirAll(filepath.Dir(s.receivedStamp), 0o755)
	_ = os.WriteFile(s.receivedStamp, []byte(s.nowFn().UTC().Format(time.RFC3339Nano)+"\n"), 0o644)
	_ = os.Chmod(s.receivedStamp, 0o644)
}

// Submit stores a new feedback report from verified deviceID.
// rawBody is the exact HTTP request body bytes used for SHA-256 idempotency.
//
// Returns:
//   - (SubmitResponse{Duplicate: false}, nil) on new creation (HTTP 201)
//   - (SubmitResponse{Duplicate: true}, nil) on exact SHA-256 duplicate (HTTP 200)
//   - ErrInvalidID / ErrInvalidRequest (HTTP 400)
//   - ErrAttachmentDisallowed (HTTP 422)
//   - ErrConflict (HTTP 409)
//   - ErrDeleted (HTTP 410)
//   - ErrQuotaExceeded (HTTP 507)
func (s *Store) Submit(deviceID string, rawBody []byte) (SubmitResponse, error) {
	if len(rawBody) == 0 {
		return SubmitResponse{}, fmt.Errorf("%w: empty body", ErrInvalidRequest)
	}
	var req SubmitRequest
	if err := json.Unmarshal(rawBody, &req); err != nil {
		return SubmitResponse{}, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	if !ValidID(req.ID) {
		return SubmitResponse{}, fmt.Errorf("%w: %q", ErrInvalidID, req.ID)
	}
	if err := validateAppPackage(req.AppPackage); err != nil {
		return SubmitResponse{}, err
	}
	if strings.TrimSpace(req.SealedReport) == "" {
		return SubmitResponse{}, fmt.Errorf("%w: missing sealedReport", ErrInvalidRequest)
	}
	if _, err := base64.StdEncoding.DecodeString(strings.TrimSpace(req.SealedReport)); err != nil {
		return SubmitResponse{}, fmt.Errorf("%w: invalid sealedReport base64", ErrInvalidRequest)
	}
	if req.CreatedAt <= 0 {
		return SubmitResponse{}, fmt.Errorf("%w: invalid createdAt", ErrInvalidRequest)
	}

	// Wall 5 strict allowlist check BEFORE touching disk.
	hasAttField := strings.TrimSpace(req.SealedAttachments) != ""
	if hasAttField || req.HasAttachments {
		if !IsAttachmentAllowed(req.AppPackage) {
			return SubmitResponse{}, fmt.Errorf("%w: %q", ErrAttachmentDisallowed, req.AppPackage)
		}
		if req.HasAttachments && !hasAttField {
			return SubmitResponse{}, fmt.Errorf("%w: hasAttachments is true but sealedAttachments is empty", ErrInvalidRequest)
		}
	}

	var attCiphertext []byte
	if hasAttField {
		var err error
		attCiphertext, err = base64.StdEncoding.DecodeString(strings.TrimSpace(req.SealedAttachments))
		if err != nil {
			return SubmitResponse{}, fmt.Errorf("%w: invalid sealedAttachments base64", ErrInvalidRequest)
		}
	}

	sum := sha256.Sum256(rawBody)
	sumHex := hex.EncodeToString(sum[:])

	s.mu.Lock()
	defer s.mu.Unlock()

	s.pruneExpiredTombstonesLocked()

	// Check tombstone first (Blocking #4).
	if s.hasTombstoneLocked(req.ID) {
		return SubmitResponse{}, ErrDeleted
	}

	// Check existing item for exact idempotency vs conflict (Blocking #4).
	if existing, err := s.readRecordLocked(req.ID); err == nil {
		if existing.SHA256 == sumHex {
			return SubmitResponse{
				ID:        existing.ID,
				SHA256:    existing.SHA256,
				Status:    existing.Status,
				Duplicate: true,
			}, nil
		}
		return SubmitResponse{}, ErrConflict
	} else if !errors.Is(err, os.ErrNotExist) {
		return SubmitResponse{}, err
	}

	nowMs := s.nowFn().UnixMilli()
	rec := Record{
		RecordMeta: RecordMeta{
			ID:             req.ID,
			AppPackage:     req.AppPackage,
			DeviceID:       deviceID,
			CreatedAt:      req.CreatedAt,
			ReceivedAt:     nowMs,
			UpdatedAt:      nowMs,
			Status:         StatusOpen,
			HasAttachments: len(attCiphertext) > 0,
			AttBytes:       int64(len(attCiphertext)),
			AttMeta:        req.AttMeta,
			SHA256:         sumHex,
		},
		SealedReport: strings.TrimSpace(req.SealedReport),
	}
	recJSON, err := json.Marshal(rec)
	if err != nil {
		return SubmitResponse{}, err
	}

	incomingBytes := int64(len(recJSON)) + int64(len(attCiphertext))
	if err := s.ensureQuotaLocked(incomingBytes, nowMs); err != nil {
		return SubmitResponse{}, err
	}

	// Atomicity order (Required #9): write attachments FIRST, then record JSON.
	if len(attCiphertext) > 0 {
		if err := writeFileAtomic(s.attPath(req.ID), attCiphertext, 0o600); err != nil {
			return SubmitResponse{}, err
		}
	}
	if err := writeFileAtomic(s.itemPath(req.ID), recJSON, 0o600); err != nil {
		if len(attCiphertext) > 0 {
			_ = os.Remove(s.attPath(req.ID))
		}
		return SubmitResponse{}, err
	}

	s.touchReceivedStamp()
	s.broadcast(Event{
		Type:       "new",
		ID:         rec.ID,
		AppPackage: rec.AppPackage,
		CreatedAt:  rec.CreatedAt,
	})

	return SubmitResponse{
		ID:     rec.ID,
		SHA256: rec.SHA256,
		Status: rec.Status,
	}, nil
}

// List returns metadata for all stored feedback reports (newest first).
// Never includes attachment bytes or SealedReport.
func (s *Store) List(openOnly bool) ([]RecordMeta, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	recs, err := s.readAllRecordsLocked()
	if err != nil {
		return nil, err
	}
	items := make([]RecordMeta, 0, len(recs))
	for _, r := range recs {
		if openOnly && r.Status != StatusOpen {
			continue
		}
		items = append(items, r.RecordMeta)
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].CreatedAt != items[j].CreatedAt {
			return items[i].CreatedAt > items[j].CreatedAt
		}
		return items[i].ID > items[j].ID
	})
	return items, nil
}

// Get returns the full Record and optional raw sealed attachment ciphertext bytes.
func (s *Store) Get(id string) (*Record, []byte, error) {
	if !ValidID(id) {
		return nil, nil, fmt.Errorf("%w: %q", ErrInvalidID, id)
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.hasTombstoneLocked(id) {
		return nil, nil, ErrDeleted
	}
	rec, err := s.readRecordLocked(id)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil, ErrNotFound
		}
		return nil, nil, err
	}
	var att []byte
	if rec.HasAttachments {
		att, err = os.ReadFile(s.attPath(id))
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return nil, nil, err
		}
	}
	return rec, att, nil
}

// Reply records woodear's signed+sealed reply and status update on id, optionally
// purging its attachment file.
func (s *Store) Reply(id, status string, repliedAt int64, sealedReply string, purgeAttachments bool) error {
	if !ValidID(id) {
		return fmt.Errorf("%w: %q", ErrInvalidID, id)
	}
	if !ValidStatus(status) {
		return fmt.Errorf("%w: invalid status %q", ErrInvalidRequest, status)
	}
	if strings.TrimSpace(sealedReply) == "" {
		return fmt.Errorf("%w: missing sealedReply", ErrInvalidRequest)
	}
	if _, err := base64.StdEncoding.DecodeString(strings.TrimSpace(sealedReply)); err != nil {
		return fmt.Errorf("%w: invalid sealedReply base64", ErrInvalidRequest)
	}
	if repliedAt <= 0 {
		repliedAt = s.nowFn().UnixMilli()
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	if s.hasTombstoneLocked(id) {
		return ErrDeleted
	}
	rec, err := s.readRecordLocked(id)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return ErrNotFound
		}
		return err
	}

	rec.Status = status
	rec.RepliedAt = repliedAt
	rec.SealedReply = strings.TrimSpace(sealedReply)
	rec.UpdatedAt = s.nowFn().UnixMilli()
	if purgeAttachments {
		_ = os.Remove(s.attPath(id))
		rec.HasAttachments = false
		rec.AttBytes = 0
		rec.AttMeta = nil
	}

	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	if err := writeFileAtomic(s.itemPath(id), b, 0o600); err != nil {
		return err
	}
	if purgeAttachments {
		_ = syncDir(s.itemsDir)
	}
	return nil
}

// Delete removes id (record + attachments) and writes a tombstone.
// Per Blocking Condition #4, deleting an unknown ID STILL writes a tombstone and succeeds.
func (s *Store) Delete(id string) error {
	if !ValidID(id) {
		return fmt.Errorf("%w: %q", ErrInvalidID, id)
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	s.pruneExpiredTombstonesLocked()

	// Write tombstone FIRST so a crash never resurrects a partially deleted item.
	tomb, _ := json.Marshal(tombstone{
		ID:        id,
		DeletedAt: s.nowFn().UnixMilli(),
	})
	if err := writeFileAtomic(s.tombstonePath(id), tomb, 0o600); err != nil {
		return err
	}
	_ = os.Remove(s.attPath(id))
	_ = os.Remove(s.itemPath(id))
	_ = syncDir(s.itemsDir)
	return nil
}

// DeleteAttachments removes only the attachment file for id, keeping the report text intact.
func (s *Store) DeleteAttachments(id string) error {
	if !ValidID(id) {
		return fmt.Errorf("%w: %q", ErrInvalidID, id)
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.hasTombstoneLocked(id) {
		return ErrDeleted
	}
	rec, err := s.readRecordLocked(id)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return ErrNotFound
		}
		return err
	}
	if err := os.Remove(s.attPath(id)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	rec.HasAttachments = false
	rec.AttBytes = 0
	rec.AttMeta = nil
	rec.UpdatedAt = s.nowFn().UnixMilli()
	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	if err := writeFileAtomic(s.itemPath(id), b, 0o600); err != nil {
		return err
	}
	_ = syncDir(s.itemsDir)
	return nil
}

// DiskUsage returns the current total bytes used by records and attachments in items/.
func (s *Store) DiskUsage() (int64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.itemsDiskUsageLocked()
}

func (s *Store) itemsDiskUsageLocked() (int64, error) {
	ents, err := os.ReadDir(s.itemsDir)
	if err != nil {
		return 0, err
	}
	var total int64
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".") {
			continue
		}
		fi, err := e.Info()
		if err != nil {
			continue
		}
		total += fi.Size()
	}
	return total, nil
}

// ensureQuotaLocked enforces the mailbox disk quota (Blocking #6):
//  1. Evict attachments of resolved reports (oldest first).
//  2. Evict attachments of open reports (oldest first).
//  3. NEVER evict report JSON text; if still over quota, return ErrQuotaExceeded (507)
//     without needlessly destroying existing attachments if even evicting all won't fit.
func (s *Store) ensureQuotaLocked(incomingBytes, nowMs int64) error {
	used, err := s.itemsDiskUsageLocked()
	if err != nil {
		return err
	}
	if used+incomingBytes <= s.maxBytes {
		return nil
	}

	recs, err := s.readAllRecordsLocked()
	if err != nil {
		return err
	}

	type candidate struct {
		rec     *Record
		attSize int64
	}
	var resolvedCands, openCands []candidate
	var totalEvictable int64
	for _, r := range recs {
		if !r.HasAttachments {
			continue
		}
		fi, err := os.Stat(s.attPath(r.ID))
		if err != nil {
			continue
		}
		c := candidate{rec: r, attSize: fi.Size()}
		totalEvictable += fi.Size()
		if r.Status == StatusResolved {
			resolvedCands = append(resolvedCands, c)
		} else {
			openCands = append(openCands, c)
		}
	}

	// If even evicting every evictable attachment cannot fit incomingBytes,
	// fail fast with 507 without destroying existing attachments.
	if used-totalEvictable+incomingBytes > s.maxBytes {
		return ErrQuotaExceeded
	}

	// Sort resolved oldest-first (by RepliedAt, fallback CreatedAt, tie-break ID).
	sort.Slice(resolvedCands, func(i, j int) bool {
		ti := resolvedCands[i].rec.RepliedAt
		if ti <= 0 {
			ti = resolvedCands[i].rec.CreatedAt
		}
		tj := resolvedCands[j].rec.RepliedAt
		if tj <= 0 {
			tj = resolvedCands[j].rec.CreatedAt
		}
		if ti != tj {
			return ti < tj
		}
		return resolvedCands[i].rec.ID < resolvedCands[j].rec.ID
	})

	// Sort open oldest-first (by CreatedAt, tie-break ID).
	sort.Slice(openCands, func(i, j int) bool {
		if openCands[i].rec.CreatedAt != openCands[j].rec.CreatedAt {
			return openCands[i].rec.CreatedAt < openCands[j].rec.CreatedAt
		}
		return openCands[i].rec.ID < openCands[j].rec.ID
	})

	ordered := append(resolvedCands, openCands...)
	for _, c := range ordered {
		if used+incomingBytes <= s.maxBytes {
			break
		}
		if err := os.Remove(s.attPath(c.rec.ID)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		oldJSONFi, _ := os.Stat(s.itemPath(c.rec.ID))
		var oldJSONSize int64
		if oldJSONFi != nil {
			oldJSONSize = oldJSONFi.Size()
		}
		c.rec.HasAttachments = false
		c.rec.AttachmentsEvicted = true
		c.rec.AttBytes = 0
		c.rec.AttMeta = nil
		c.rec.UpdatedAt = nowMs
		b, err := json.Marshal(c.rec)
		if err != nil {
			return err
		}
		if err := writeFileAtomic(s.itemPath(c.rec.ID), b, 0o600); err != nil {
			return err
		}
		used = used - c.attSize - oldJSONSize + int64(len(b))
	}
	_ = syncDir(s.itemsDir)

	// Final exact disk usage re-check.
	used, err = s.itemsDiskUsageLocked()
	if err != nil {
		return err
	}
	if used+incomingBytes > s.maxBytes {
		return ErrQuotaExceeded
	}
	return nil
}

func (s *Store) hasTombstoneLocked(id string) bool {
	_, err := os.Stat(s.tombstonePath(id))
	return err == nil
}

func (s *Store) pruneExpiredTombstonesLocked() {
	ents, err := os.ReadDir(s.tombstonesDir)
	if err != nil {
		return
	}
	cutoff := s.nowFn().Add(-s.tombstoneRetention).UnixMilli()
	for _, e := range ents {
		if !strings.HasSuffix(e.Name(), ".tomb") {
			continue
		}
		p := filepath.Join(s.tombstonesDir, e.Name())
		b, err := os.ReadFile(p)
		if err != nil {
			continue
		}
		var t tombstone
		if err := json.Unmarshal(b, &t); err != nil {
			continue
		}
		if t.DeletedAt > 0 && t.DeletedAt < cutoff {
			_ = os.Remove(p)
		}
	}
}

func (s *Store) readRecordLocked(id string) (*Record, error) {
	b, err := os.ReadFile(s.itemPath(id))
	if err != nil {
		return nil, err
	}
	var rec Record
	if err := json.Unmarshal(b, &rec); err != nil {
		return nil, fmt.Errorf("parse record %s: %w", id, err)
	}
	return &rec, nil
}

func (s *Store) readAllRecordsLocked() ([]*Record, error) {
	ents, err := os.ReadDir(s.itemsDir)
	if err != nil {
		return nil, err
	}
	var recs []*Record
	for _, e := range ents {
		name := e.Name()
		if strings.HasPrefix(name, ".") || !strings.HasSuffix(name, ".json") {
			continue
		}
		id := strings.TrimSuffix(name, ".json")
		if !ValidID(id) {
			continue
		}
		rec, err := s.readRecordLocked(id)
		if err != nil {
			continue
		}
		recs = append(recs, rec)
	}
	return recs, nil
}

// writeFileAtomic writes data to path via temp file + chmod + fsync + rename + dir fsync.
func writeFileAtomic(path string, data []byte, perm os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".tmp-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()
	if err := tmp.Chmod(perm); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, path); err != nil {
		return err
	}
	cleanup = false
	return syncDir(dir)
}

func validateAppPackage(pkg string) error {
	if len(pkg) > MaxAppPackageLen {
		return fmt.Errorf("%w: appPackage exceeds %d bytes", ErrInvalidRequest, MaxAppPackageLen)
	}
	if !utf8.ValidString(pkg) {
		return fmt.Errorf("%w: appPackage must be valid UTF-8", ErrInvalidRequest)
	}
	for _, r := range pkg {
		if unicode.IsControl(r) {
			return fmt.Errorf("%w: appPackage contains control characters", ErrInvalidRequest)
		}
	}
	return nil
}

func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}
