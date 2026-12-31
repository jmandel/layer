package feedback

import (
	"encoding/json"
	"regexp"
)

const (
	StatusOpen     = "open"
	StatusResolved = "resolved"

	// MaxRequestBodyBytes is the hard per-request cap for POST /v1/feedback (384 KiB).
	MaxRequestBodyBytes = 384 * 1024

	// DefaultMaxStoreBytes is the total on-disk quota for the feedback mailbox (25 MiB).
	DefaultMaxStoreBytes = 25 * 1024 * 1024

	// KVCollectionKey and KVRecordIDKey identify the mailbox public key in Layer KV.
	KVCollectionKey = "layer.feedback.key"
	KVRecordIDKey   = "mailbox"
)

// IDRegex anchors the feedback report ID format: 13-digit epoch ms + '-' + 8 lowercase hex chars.
var IDRegex = regexp.MustCompile(`^[0-9]{13}-[0-9a-f]{8}$`)

// ValidID reports whether id matches the anchored feedback ID format.
func ValidID(id string) bool {
	return IDRegex.MatchString(id)
}

// ValidStatus reports whether status is a valid feedback status ("open" or "resolved").
func ValidStatus(status string) bool {
	return status == StatusOpen || status == StatusResolved
}

// AllowedAttachmentPackages is the Wall 5 strict allowlist of Android packages
// permitted to carry debug attachments (screenshots, state, logcat).
// Vault packages (e.g. .pass, .totp, and any debug/test variants) are never permitted.
var AllowedAttachmentPackages = map[string]bool{
	"dev.mandel.layer":        true,
	"dev.mandel.layer.pods":   true,
	"dev.mandel.layer.scroll": true,
	"dev.mandel.layer.helm":   true,
	"dev.mandel.layer.leaf":   true,
}

// IsAttachmentAllowed reports whether appPackage is on the strict Wall 5 allowlist.
func IsAttachmentAllowed(appPackage string) bool {
	return AllowedAttachmentPackages[appPackage]
}

// AttMeta holds unencrypted outer byte-size hints for a report's attachments.
type AttMeta struct {
	ShotBytes  int `json:"shotBytes,omitempty"`
	StateBytes int `json:"stateBytes,omitempty"`
	LogBytes   int `json:"logBytes,omitempty"`
}

// SubmitRequest is the wire JSON body for POST /v1/feedback?nonce=<nonce>.
type SubmitRequest struct {
	ID                string   `json:"id"`
	AppPackage        string   `json:"appPackage"`
	CreatedAt         int64    `json:"createdAt"`
	HasAttachments    bool     `json:"hasAttachments"`
	AttMeta           *AttMeta `json:"attMeta,omitempty"`
	SealedReport      string   `json:"sealedReport"`
	SealedAttachments string   `json:"sealedAttachments,omitempty"`
}

// SubmitResponse is returned by POST /v1/feedback on 201 Created or 200 OK (idempotent duplicate).
type SubmitResponse struct {
	ID        string `json:"id"`
	SHA256    string `json:"sha256"`
	Status    string `json:"status"`
	Duplicate bool   `json:"duplicate,omitempty"`
}

// RecordMeta is the server-side metadata returned by GET /v1/feedback and feedback_ls.
// It never includes attachment ciphertext bytes.
type RecordMeta struct {
	ID                 string   `json:"id"`
	AppPackage         string   `json:"appPackage"`
	DeviceID           string   `json:"deviceId"`
	CreatedAt          int64    `json:"createdAt"`
	ReceivedAt         int64    `json:"receivedAt"`
	UpdatedAt          int64    `json:"updatedAt"`
	Status             string   `json:"status"`
	RepliedAt          int64    `json:"repliedAt,omitempty"`
	SealedReply        string   `json:"sealedReply,omitempty"`
	HasAttachments     bool     `json:"hasAttachments"`
	AttachmentsEvicted bool     `json:"attachmentsEvicted,omitempty"`
	AttBytes           int64    `json:"attBytes,omitempty"`
	AttMeta            *AttMeta `json:"attMeta,omitempty"`
	SHA256             string   `json:"sha256"`
}

// Record is the full on-disk record stored in items/<id>.json (excluding attachment bytes,
// which live in items/<id>.att.age so they can be evicted or purged independently).
type Record struct {
	RecordMeta
	SealedReport string `json:"sealedReport"`
}

// DecryptedReport is the inner JSON sealed inside SealedReport.
type DecryptedReport struct {
	ID             string          `json:"id"`
	AppPackage     string          `json:"appPackage"`
	AppName        string          `json:"appName,omitempty"`
	AppVersion     string          `json:"appVersion,omitempty"`
	Screen         string          `json:"screen,omitempty"`
	Folded         bool            `json:"folded,omitempty"`
	Dark           bool            `json:"dark,omitempty"`
	Title          string          `json:"title,omitempty"`
	Body           string          `json:"body,omitempty"`
	Text           string          `json:"text,omitempty"`
	CreatedAt      int64           `json:"createdAt"`
	ReplyRecipient string          `json:"replyRecipient,omitempty"`
	Att            json.RawMessage `json:"att,omitempty"`
}

// DecryptedAttachments is the inner JSON sealed inside SealedAttachments (<id>.att.age).
type DecryptedAttachments struct {
	AppPackage    string          `json:"appPackage"`
	ScreenshotB64 string          `json:"screenshotB64,omitempty"`
	ShotWidth     int             `json:"shotWidth,omitempty"`
	ShotHeight    int             `json:"shotHeight,omitempty"`
	State         json.RawMessage `json:"state,omitempty"`
	Log           string          `json:"log,omitempty"`
}

// Event is broadcast to local feedback_watch subscribers when a new report is stored.
type Event struct {
	Type       string `json:"event"`
	ID         string `json:"id"`
	AppPackage string `json:"appPackage"`
	CreatedAt  int64  `json:"createdAt"`
}
