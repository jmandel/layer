package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
	"unicode"

	"personal-layer/core/agentdoor"
	"personal-layer/core/feedback"
)

const (
	feedbackUsage = `usage: layer feedback <subcommand> [options]

  init [--publish] [--force] [--key PATH]
      generate ~/.config/layer/feedback.key (0600) and print public descriptor;
      --publish writes layer.feedback.key/mailbox into Layer KV (uses YubiKey once)
  ls [--open] [--json] [--sock PATH]
      list feedback reports in the local mailbox (no YubiKey required)
  pull <id> [--out DIR] [--key PATH] [--sock PATH]
      decrypt report + allowed attachments into DIR (default ~/.local/state/layer/feedback-inbox/<id>)
  reply <id> --status open|resolved --message TEXT [--keep-attachments] [--key PATH] [--sock PATH]
      sign and seal a reply to the report's replyRecipient
  delete <id> [--sock PATH]
      delete and tombstone a feedback report
  watch [--out DIR] [--once] [--key PATH] [--sock PATH]
      watch for new open reports via agent-door.sock and print compact JSON triage lines

Environment:
  LAYER_FEEDBACK_KEY      path to mailbox private key (default ~/.config/layer/feedback.key)
  LAYER_AGENT_DOOR_SOCK   path to layer serve's Unix socket (default /run/layer/agent-door.sock)
`

	watchMaxPerWake        = 5
	maxTriageEnvelopeBytes = 2048
)

var (
	ansiEscapeRe = regexp.MustCompile(`\x1b(?:\[[0-?]*[ -/]*[@-~]|\][^\x07\x1b]*(?:\x07|\x1b\\)|[@-Z\\-_])`)
	logLevelRe   = regexp.MustCompile(`(?m)^(?:\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+)?([WEF])(?:/|\s+)([^\s:(]+)[^:]*:\s*(.*)$`)
)

func defaultFeedbackInboxRoot() (string, error) {
	if xdg := os.Getenv("XDG_STATE_HOME"); xdg != "" {
		return filepath.Join(xdg, "layer", "feedback-inbox"), nil
	}
	h, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(h, ".local", "state", "layer", "feedback-inbox"), nil
}

func resolveFeedbackKeyPath(flagVal string) (string, error) {
	if flagVal != "" {
		return flagVal, nil
	}
	return feedback.DefaultKeyPath()
}

func resolveFeedbackSockPath(flagVal string) string {
	if flagVal != "" {
		return flagVal
	}
	return agentDoorSockPath()
}

func cmdFeedback(args []string, out io.Writer) error {
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" || args[0] == "help" {
		fmt.Fprint(os.Stderr, feedbackUsage)
		if len(args) == 0 {
			return exitCode(2)
		}
		return nil
	}
	sub, rest := args[0], args[1:]
	switch sub {
	case "init":
		return cmdFeedbackInit(rest, out)
	case "ls":
		return cmdFeedbackLS(rest, out)
	case "pull":
		return cmdFeedbackPull(rest, out)
	case "reply":
		return cmdFeedbackReply(rest, out)
	case "delete":
		return cmdFeedbackDelete(rest, out)
	case "watch":
		return cmdFeedbackWatch(rest, out)
	default:
		fmt.Fprintf(os.Stderr, "layer feedback: unknown subcommand %q\n%s", sub, feedbackUsage)
		return exitCode(2)
	}
}

func cmdFeedbackInit(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback init", flag.ContinueOnError)
	publish := fs.Bool("publish", false, "publish public key descriptor to Layer KV (layer.feedback.key/mailbox)")
	force := fs.Bool("force", false, "overwrite existing feedback key")
	keyFlag := fs.String("key", "", "mailbox key path")
	if fs.Parse(args) != nil {
		return exitCode(2)
	}
	keyPath, err := resolveFeedbackKeyPath(*keyFlag)
	if err != nil {
		return err
	}

	var key *feedback.MailboxKey
	created := false
	if _, statErr := os.Stat(keyPath); statErr == nil {
		if !*force {
			if !*publish {
				return fmt.Errorf("feedback key already exists at %s (use --force to overwrite, or --publish to publish existing key)", keyPath)
			}
			key, err = feedback.LoadMailboxKey(keyPath)
			if err != nil {
				return err
			}
		}
	} else if !errors.Is(statErr, os.ErrNotExist) {
		return statErr
	}

	if key == nil {
		key, err = feedback.GenerateMailboxKey()
		if err != nil {
			return err
		}
		if err := feedback.SaveMailboxKey(keyPath, key); err != nil {
			return err
		}
		created = true
	}

	pub, err := key.Public()
	if err != nil {
		return err
	}

	published := false
	if *publish {
		ageJSON, _ := json.Marshal(pub.AgeRecipient)
		pubJSON, _ := json.Marshal(pub.ReplyPub)
		setArgs := []string{
			feedback.KVCollectionKey,
			feedback.KVRecordIDKey,
			fmt.Sprintf("version=%d", pub.Version),
			"ageRecipient=" + string(ageJSON),
			"replyPub=" + string(pubJSON),
		}
		if err := keyed("set", setArgs, io.Discard); err != nil {
			return fmt.Errorf("publish public key to Layer KV: %w", err)
		}
		published = true
	}

	resp := map[string]any{
		"keyPath":      keyPath,
		"created":      created,
		"published":    published,
		"version":      pub.Version,
		"ageRecipient": pub.AgeRecipient,
		"replyPub":     pub.ReplyPub,
	}
	b, _ := json.MarshalIndent(resp, "", "  ")
	fmt.Fprintln(out, string(b))
	return nil
}

func cmdFeedbackLS(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback ls", flag.ContinueOnError)
	openOnly := fs.Bool("open", false, "only list open reports")
	asJSON := fs.Bool("json", false, "output JSON array")
	sockFlag := fs.String("sock", "", "agent-door Unix socket path")
	if fs.Parse(args) != nil {
		return exitCode(2)
	}
	client := &agentdoor.Client{SockPath: resolveFeedbackSockPath(*sockFlag)}
	items, err := client.FeedbackList(*openOnly)
	if err != nil {
		return err
	}
	if items == nil {
		items = []feedback.RecordMeta{}
	}
	if *asJSON {
		b, _ := json.MarshalIndent(items, "", "  ")
		fmt.Fprintln(out, string(b))
		return nil
	}
	if len(items) == 0 {
		fmt.Fprintln(out, "no feedback reports")
		return nil
	}
	for _, it := range items {
		attState := "no"
		if it.HasAttachments {
			attState = fmt.Sprintf("yes(%dB)", it.AttBytes)
		} else if it.AttachmentsEvicted {
			attState = "evicted"
		}
		replied := "no"
		if it.RepliedAt > 0 {
			replied = "yes"
		}
		ts := time.UnixMilli(it.CreatedAt).UTC().Format(time.RFC3339)
		fmt.Fprintf(out, "%s  %-8s  %-24s  %s  att=%-12s  reply=%s\n",
			it.ID, it.Status, sanitizeSingleLine(it.AppPackage), ts, attState, replied)
	}
	return nil
}

type logSummary struct {
	WarnErrorCount int      `json:"warnErrorCount"`
	TopSignatures  []string `json:"topSignatures,omitempty"`
}

type triageEnvelope struct {
	ID                 string      `json:"id"`
	AppPackage         string      `json:"appPackage"`
	AppName            string      `json:"appName,omitempty"`
	AppVersion         string      `json:"appVersion,omitempty"`
	Status             string      `json:"status"`
	DeviceID           string      `json:"deviceId"`
	CreatedAt          int64       `json:"createdAt"`
	Title              string      `json:"title,omitempty"`
	BodySnippet        string      `json:"bodySnippet,omitempty"`
	Dir                string      `json:"dir"`
	Files              []string    `json:"files"`
	AttachmentsEvicted bool        `json:"attachmentsEvicted,omitempty"`
	LogSummary         *logSummary `json:"logSummary,omitempty"`
	Warning            string      `json:"warning,omitempty"`
}

func cmdFeedbackPull(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback pull", flag.ContinueOnError)
	outFlag := fs.String("out", "", "output directory (default ~/.local/state/layer/feedback-inbox/<id>)")
	keyFlag := fs.String("key", "", "mailbox key path")
	sockFlag := fs.String("sock", "", "agent-door Unix socket path")
	var id string
	parseArgs := args
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		id = args[0]
		parseArgs = args[1:]
	}
	if fs.Parse(parseArgs) != nil {
		return exitCode(2)
	}
	if id == "" && fs.NArg() == 1 {
		id = fs.Arg(0)
	} else if id != "" && fs.NArg() != 0 {
		fmt.Fprintln(os.Stderr, "usage: layer feedback pull <id> [--out DIR] [--key PATH] [--sock PATH]")
		return exitCode(2)
	}
	if id == "" {
		fmt.Fprintln(os.Stderr, "usage: layer feedback pull <id> [--out DIR] [--key PATH] [--sock PATH]")
		return exitCode(2)
	}
	if !feedback.ValidID(id) {
		return fmt.Errorf("%w: %q", feedback.ErrInvalidID, id)
	}
	keyPath, err := resolveFeedbackKeyPath(*keyFlag)
	if err != nil {
		return err
	}
	key, err := feedback.LoadMailboxKey(keyPath)
	if err != nil {
		return err
	}
	outDir := *outFlag
	if outDir == "" {
		root, err := defaultFeedbackInboxRoot()
		if err != nil {
			return err
		}
		outDir = filepath.Join(root, id)
	}
	client := &agentdoor.Client{SockPath: resolveFeedbackSockPath(*sockFlag)}
	env, err := pullAndMaterialize(client, key, id, outDir)
	if err != nil {
		return err
	}
	b := marshalCompactTriage(env)
	fmt.Fprintln(out, string(b))
	return nil
}

func pullAndMaterialize(client *agentdoor.Client, key *feedback.MailboxKey, id, outDir string) (*triageEnvelope, error) {
	rec, sealedAttB64, err := client.FeedbackGet(id)
	if err != nil {
		return nil, err
	}
	repCipher, err := base64.StdEncoding.DecodeString(strings.TrimSpace(rec.SealedReport))
	if err != nil {
		return nil, fmt.Errorf("decode sealedReport: %w", err)
	}
	repPlain, err := feedback.UnsealWithIdentity(key.AgeIdentity, repCipher)
	if err != nil {
		return nil, fmt.Errorf("decrypt report %s: %w", id, err)
	}
	var rep feedback.DecryptedReport
	if err := json.Unmarshal(repPlain, &rep); err != nil {
		return nil, fmt.Errorf("parse decrypted report %s: %w", id, err)
	}
	if rep.ID != "" && rep.ID != id {
		return nil, fmt.Errorf("decrypted report id %q does not match requested id %q", rep.ID, id)
	}
	if rep.ID == "" {
		rep.ID = id
	}
	if rep.AppPackage == "" {
		rep.AppPackage = rec.AppPackage
	}

	// Sanitize text fields against terminal escape injection / control chars.
	rep.AppName = sanitizeSingleLine(rep.AppName)
	rep.AppPackage = sanitizeSingleLine(rep.AppPackage)
	rep.AppVersion = sanitizeSingleLine(rep.AppVersion)
	rep.Screen = sanitizeSingleLine(rep.Screen)
	rep.Title = sanitizeSingleLine(rep.Title)
	rep.Body = sanitizeMultiline(rep.Body)
	rep.Text = sanitizeMultiline(rep.Text)

	var att *feedback.DecryptedAttachments
	if strings.TrimSpace(sealedAttB64) != "" {
		attCipher, err := base64.StdEncoding.DecodeString(strings.TrimSpace(sealedAttB64))
		if err != nil {
			return nil, fmt.Errorf("decode sealedAttachments: %w", err)
		}
		attPlain, err := feedback.UnsealWithIdentity(key.AgeIdentity, attCipher)
		if err != nil {
			return nil, fmt.Errorf("decrypt attachments %s: %w", id, err)
		}
		var parsed feedback.DecryptedAttachments
		if err := json.Unmarshal(attPlain, &parsed); err != nil {
			return nil, fmt.Errorf("parse decrypted attachments %s: %w", id, err)
		}
		parsed.AppPackage = sanitizeSingleLine(parsed.AppPackage)

		// Wall 5 allowlist check on DECRYPTED appPackage (Blocking #5).
		// Reject if EITHER report or attachments package is not on the strict allowlist
		// or if they disagree.
		if !feedback.IsAttachmentAllowed(rep.AppPackage) ||
			!feedback.IsAttachmentAllowed(parsed.AppPackage) ||
			(parsed.AppPackage != rep.AppPackage) {
			return nil, fmt.Errorf("%w: decrypted report=%q attachments=%q",
				feedback.ErrAttachmentDisallowed, rep.AppPackage, parsed.AppPackage)
		}
		att = &parsed
	}

	if err := os.MkdirAll(outDir, 0o700); err != nil {
		return nil, err
	}
	_ = os.Chmod(outDir, 0o700)

	files := []string{}
	reportDoc := map[string]any{
		"id":                 rep.ID,
		"appPackage":         rep.AppPackage,
		"appName":            rep.AppName,
		"appVersion":         rep.AppVersion,
		"screen":             rep.Screen,
		"folded":             rep.Folded,
		"dark":               rep.Dark,
		"title":              rep.Title,
		"body":               rep.Body,
		"text":               rep.Text,
		"createdAt":          rep.CreatedAt,
		"receivedAt":         rec.ReceivedAt,
		"status":             rec.Status,
		"deviceId":           rec.DeviceID,
		"attachmentsEvicted": rec.AttachmentsEvicted,
		"hasReplyRecipient":  rep.ReplyRecipient != "",
	}
	if len(rep.Att) > 0 {
		reportDoc["att"] = rep.Att
	}
	repBytes, _ := json.MarshalIndent(reportDoc, "", "  ")
	if err := writePrivateFile(filepath.Join(outDir, "report.json"), append(repBytes, '\n')); err != nil {
		return nil, err
	}
	files = append(files, "report.json")

	var lsum *logSummary
	var warning string
	if att != nil {
		if strings.TrimSpace(att.ScreenshotB64) != "" {
			shot, err := base64.StdEncoding.DecodeString(strings.TrimSpace(att.ScreenshotB64))
			if err != nil || !isValidWebP(shot) {
				warning = "screenshot skipped: invalid WebP magic"
			} else {
				if err := writePrivateFile(filepath.Join(outDir, "screenshot.webp"), shot); err != nil {
					return nil, err
				}
				files = append(files, "screenshot.webp")
			}
		}
		if len(bytes.TrimSpace(att.State)) > 0 && string(bytes.TrimSpace(att.State)) != "null" {
			var pretty bytes.Buffer
			if err := json.Indent(&pretty, att.State, "", "  "); err == nil {
				pretty.WriteByte('\n')
				sanitized := sanitizeMultiline(pretty.String())
				if err := writePrivateFile(filepath.Join(outDir, "state.json"), []byte(sanitized)); err != nil {
					return nil, err
				}
				files = append(files, "state.json")
			}
		}
		if att.Log != "" {
			cleanLog := sanitizeMultiline(att.Log)
			if err := writePrivateFile(filepath.Join(outDir, "logcat.txt"), []byte(cleanLog)); err != nil {
				return nil, err
			}
			files = append(files, "logcat.txt")
			lsum = summarizeLogcat(cleanLog)
		}
	}

	bodyText := rep.Body
	if bodyText == "" {
		bodyText = rep.Text
	}
	createdAt := rep.CreatedAt
	if createdAt <= 0 {
		createdAt = rec.CreatedAt
	}

	return &triageEnvelope{
		ID:                 rep.ID,
		AppPackage:         rep.AppPackage,
		AppName:            rep.AppName,
		AppVersion:         rep.AppVersion,
		Status:             rec.Status,
		DeviceID:           rec.DeviceID,
		CreatedAt:          createdAt,
		Title:              truncateRunes(rep.Title, 140),
		BodySnippet:        truncateRunes(collapseWhitespace(bodyText), 240),
		Dir:                outDir,
		Files:              files,
		AttachmentsEvicted: rec.AttachmentsEvicted,
		LogSummary:         lsum,
		Warning:            warning,
	}, nil
}

func cmdFeedbackReply(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback reply", flag.ContinueOnError)
	status := fs.String("status", "", "new status: open or resolved")
	message := fs.String("message", "", "reply message")
	keepAtt := fs.Bool("keep-attachments", false, "keep attachments when resolving")
	keyFlag := fs.String("key", "", "mailbox key path")
	sockFlag := fs.String("sock", "", "agent-door Unix socket path")

	// Support `layer feedback reply <id> --status ... --message ...` (ID before flags).
	if len(args) == 0 {
		fmt.Fprintln(os.Stderr, "usage: layer feedback reply <id> --status open|resolved --message TEXT [--keep-attachments]")
		return exitCode(2)
	}
	var id string
	parseArgs := args
	if !strings.HasPrefix(args[0], "-") {
		id = args[0]
		parseArgs = args[1:]
	}
	if fs.Parse(parseArgs) != nil {
		return exitCode(2)
	}
	if id == "" && fs.NArg() == 1 {
		id = fs.Arg(0)
	}
	if !feedback.ValidID(id) {
		return fmt.Errorf("%w: %q", feedback.ErrInvalidID, id)
	}
	if !feedback.ValidStatus(*status) {
		return fmt.Errorf("invalid --status %q (must be 'open' or 'resolved')", *status)
	}
	if strings.TrimSpace(*message) == "" {
		return errors.New("--message is required")
	}

	keyPath, err := resolveFeedbackKeyPath(*keyFlag)
	if err != nil {
		return err
	}
	key, err := feedback.LoadMailboxKey(keyPath)
	if err != nil {
		return err
	}
	client := &agentdoor.Client{SockPath: resolveFeedbackSockPath(*sockFlag)}
	rec, _, err := client.FeedbackGet(id)
	if err != nil {
		return err
	}
	repCipher, err := base64.StdEncoding.DecodeString(strings.TrimSpace(rec.SealedReport))
	if err != nil {
		return fmt.Errorf("decode sealedReport: %w", err)
	}
	repPlain, err := feedback.UnsealWithIdentity(key.AgeIdentity, repCipher)
	if err != nil {
		return fmt.Errorf("decrypt report %s: %w", id, err)
	}
	var rep feedback.DecryptedReport
	if err := json.Unmarshal(repPlain, &rep); err != nil {
		return fmt.Errorf("parse report %s: %w", id, err)
	}
	if strings.TrimSpace(rep.ReplyRecipient) == "" {
		return fmt.Errorf("report %s has no replyRecipient", id)
	}

	repliedAt := time.Now().UnixMilli()
	sealedReply, err := feedback.SealReply(key, rep.ReplyRecipient, id, *status, repliedAt, *message)
	if err != nil {
		return fmt.Errorf("seal reply: %w", err)
	}
	purge := (*status == feedback.StatusResolved) && !*keepAtt
	if err := client.FeedbackReply(id, *status, repliedAt, sealedReply, purge); err != nil {
		return err
	}

	b, _ := json.Marshal(map[string]any{
		"ok":                true,
		"id":                id,
		"status":            *status,
		"repliedAt":         repliedAt,
		"purgedAttachments": purge,
	})
	fmt.Fprintln(out, string(b))
	return nil
}

func cmdFeedbackDelete(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback delete", flag.ContinueOnError)
	sockFlag := fs.String("sock", "", "agent-door Unix socket path")
	var id string
	parseArgs := args
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		id = args[0]
		parseArgs = args[1:]
	}
	if fs.Parse(parseArgs) != nil {
		return exitCode(2)
	}
	if id == "" && fs.NArg() == 1 {
		id = fs.Arg(0)
	}
	if !feedback.ValidID(id) {
		return fmt.Errorf("%w: %q", feedback.ErrInvalidID, id)
	}
	client := &agentdoor.Client{SockPath: resolveFeedbackSockPath(*sockFlag)}
	if err := client.FeedbackDelete(id); err != nil {
		return err
	}
	b, _ := json.Marshal(map[string]any{"ok": true, "id": id})
	fmt.Fprintln(out, string(b))
	return nil
}

func cmdFeedbackWatch(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("feedback watch", flag.ContinueOnError)
	outFlag := fs.String("out", "", "inbox root directory (default ~/.local/state/layer/feedback-inbox)")
	once := fs.Bool("once", false, "process pending open reports once and exit")
	keyFlag := fs.String("key", "", "mailbox key path")
	sockFlag := fs.String("sock", "", "agent-door Unix socket path")
	if fs.Parse(args) != nil {
		return exitCode(2)
	}
	keyPath, err := resolveFeedbackKeyPath(*keyFlag)
	if err != nil {
		return err
	}
	key, err := feedback.LoadMailboxKey(keyPath)
	if err != nil {
		return err
	}
	inboxRoot := *outFlag
	if inboxRoot == "" {
		inboxRoot, err = defaultFeedbackInboxRoot()
		if err != nil {
			return err
		}
	}
	if err := os.MkdirAll(inboxRoot, 0o700); err != nil {
		return err
	}
	client := &agentdoor.Client{SockPath: resolveFeedbackSockPath(*sockFlag)}
	seenPath := filepath.Join(inboxRoot, ".seen.json")

	drain := func() error {
		return watchDrainOnce(client, key, inboxRoot, seenPath, out)
	}

	if *once {
		return drain()
	}

	ctx, stop := signalContext()
	defer stop()

	if err := drain(); err != nil {
		fmt.Fprintf(os.Stderr, "layer feedback watch: initial drain: %v\n", err)
	}

	backoff := 200 * time.Millisecond
	for {
		if ctx.Err() != nil {
			return nil
		}
		err := client.FeedbackWatch(ctx,
			func() {
				backoff = 200 * time.Millisecond
				if derr := drain(); derr != nil {
					fmt.Fprintf(os.Stderr, "layer feedback watch: drain: %v\n", derr)
				}
			},
			func(_ feedback.Event) {
				if derr := drain(); derr != nil {
					fmt.Fprintf(os.Stderr, "layer feedback watch: drain: %v\n", derr)
				}
			},
		)
		if ctx.Err() != nil {
			return nil
		}
		if err != nil {
			fmt.Fprintf(os.Stderr, "layer feedback watch: disconnected (%v), retrying in %s\n", err, backoff)
		}
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(backoff):
		}
		if backoff < 5*time.Second {
			backoff *= 2
		}
	}
}

func watchDrainOnce(client *agentdoor.Client, key *feedback.MailboxKey, inboxRoot, seenPath string, out io.Writer) error {
	items, err := client.FeedbackList(true)
	if err != nil {
		return err
	}
	seen, err := loadSeenIDs(seenPath)
	if err != nil {
		return err
	}

	// Select unseen open items, oldest first, and stop once watchMaxPerWake (5) items have
	// been successfully materialized & printed so failing items cannot head-of-line starve newer ones.
	var unseen []feedback.RecordMeta
	for _, it := range items {
		if !seen[it.ID] {
			unseen = append(unseen, it)
		}
	}
	sort.Slice(unseen, func(i, j int) bool {
		if unseen[i].CreatedAt != unseen[j].CreatedAt {
			return unseen[i].CreatedAt < unseen[j].CreatedAt
		}
		return unseen[i].ID < unseen[j].ID
	})

	materialized := 0
	for _, it := range unseen {
		if materialized >= watchMaxPerWake {
			break
		}
		// Strict write -> print -> save seen order so transient errors never lose a report.
		env, err := pullAndMaterialize(client, key, it.ID, filepath.Join(inboxRoot, it.ID))
		if err != nil {
			fmt.Fprintf(os.Stderr, "layer feedback watch: skip %s: %v\n", it.ID, err)
			continue
		}
		line := marshalCompactTriage(env)
		if _, err := fmt.Fprintln(out, string(line)); err != nil {
			return err
		}
		if f, ok := out.(*os.File); ok {
			_ = f.Sync()
		}
		seen[it.ID] = true
		if err := saveSeenIDs(seenPath, seen); err != nil {
			return err
		}
		materialized++
	}
	return nil
}

func loadSeenIDs(path string) (map[string]bool, error) {
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return map[string]bool{}, nil
	}
	if err != nil {
		return nil, err
	}
	var ids []string
	if err := json.Unmarshal(b, &ids); err != nil {
		return map[string]bool{}, nil
	}
	out := make(map[string]bool, len(ids))
	for _, id := range ids {
		out[id] = true
	}
	return out, nil
}

func saveSeenIDs(path string, seen map[string]bool) error {
	ids := make([]string, 0, len(seen))
	for id := range seen {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	b, _ := json.MarshalIndent(ids, "", "  ")
	return writePrivateFile(path, append(b, '\n'))
}

func writePrivateFile(path string, data []byte) error {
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
	if err := tmp.Chmod(0o600); err != nil {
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
	return nil
}

func isValidWebP(b []byte) bool {
	return len(b) >= 12 && bytes.Equal(b[0:4], []byte("RIFF")) && bytes.Equal(b[8:12], []byte("WEBP"))
}

func sanitizeSingleLine(s string) string {
	s = ansiEscapeRe.ReplaceAllString(s, "")
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range s {
		if r == '\n' || r == '\r' || r == '\t' {
			b.WriteByte(' ')
			continue
		}
		if unicode.IsControl(r) {
			continue
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

func sanitizeMultiline(s string) string {
	s = ansiEscapeRe.ReplaceAllString(s, "")
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range s {
		if r == '\r' {
			continue
		}
		if r == '\n' || r == '\t' || !unicode.IsControl(r) {
			b.WriteRune(r)
		}
	}
	return b.String()
}

func collapseWhitespace(s string) string {
	return strings.Join(strings.Fields(s), " ")
}

func truncateRunes(s string, max int) string {
	r := []rune(s)
	if len(r) <= max {
		return s
	}
	if max <= 1 {
		return string(r[:max])
	}
	return string(r[:max-1]) + "…"
}

func summarizeLogcat(logText string) *logSummary {
	matches := logLevelRe.FindAllStringSubmatch(logText, -1)
	if len(matches) == 0 {
		return &logSummary{WarnErrorCount: 0}
	}
	counts := map[string]int{}
	for _, m := range matches {
		sig := sanitizeSingleLine(m[1] + "/" + m[2] + ": " + truncateRunes(strings.TrimSpace(m[3]), 80))
		counts[sig]++
	}
	type kv struct {
		sig string
		n   int
	}
	list := make([]kv, 0, len(counts))
	for sig, n := range counts {
		list = append(list, kv{sig, n})
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].n != list[j].n {
			return list[i].n > list[j].n
		}
		return list[i].sig < list[j].sig
	})
	top := make([]string, 0, 2)
	for i := 0; i < len(list) && i < 2; i++ {
		top = append(top, fmt.Sprintf("(%dx) %s", list[i].n, list[i].sig))
	}
	return &logSummary{
		WarnErrorCount: len(matches),
		TopSignatures:  top,
	}
}

// marshalCompactTriage serializes env as a single-line JSON object guaranteed <= 2048 bytes.
func marshalCompactTriage(env *triageEnvelope) []byte {
	cp := *env
	b, _ := json.Marshal(cp)
	if len(b) <= maxTriageEnvelopeBytes {
		return b
	}
	cp.BodySnippet = truncateRunes(cp.BodySnippet, 80)
	cp.Title = truncateRunes(cp.Title, 80)
	if cp.LogSummary != nil && len(cp.LogSummary.TopSignatures) > 0 {
		sigs := make([]string, 0, len(cp.LogSummary.TopSignatures))
		for _, s := range cp.LogSummary.TopSignatures {
			sigs = append(sigs, truncateRunes(s, 60))
		}
		cp.LogSummary = &logSummary{WarnErrorCount: cp.LogSummary.WarnErrorCount, TopSignatures: sigs}
	}
	b, _ = json.Marshal(cp)
	if len(b) <= maxTriageEnvelopeBytes {
		return b
	}
	cp.BodySnippet = ""
	if cp.LogSummary != nil {
		cp.LogSummary = &logSummary{WarnErrorCount: cp.LogSummary.WarnErrorCount}
	}
	b, _ = json.Marshal(cp)
	return b
}
