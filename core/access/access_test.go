package access

import (
	"encoding/json"
	"errors"
	"path/filepath"
	"slices"
	"testing"
)

const admin = "dev.mandel.layer"

func declared(t *testing.T) *Policy {
	t.Helper()
	p := Default(admin)
	for principal, ns := range map[string][]string{
		Codes:      {"totp.account/", "totp.usage/", "_meta.coll/totp.account/", "_meta.coll/totp.usage/"},
		Pass:       {"pass.", "_meta.coll/pass."},
		AntennaPod: {"antennapod.", "_meta.coll/antennapod."},
		Voice:      {"voice.", "_meta.coll/voice."},
	} {
		if _, refused := p.Declare(principal, ns); len(refused) > 0 {
			t.Fatalf("%s: refused %v", principal, refused)
		}
	}
	return p
}

func TestOwnNamespaceOnly(t *testing.T) {
	p := declared(t)
	cases := []struct {
		who, coll, id string
		read          bool
	}{
		{Codes, "totp.account", "a1", true},
		{Codes, "totp.logo", "github", true}, // default grant
		{Codes, "pass.entry", "e1", false},
		{Codes, "antennapod.feed", "f", false},
		{Pass, "pass.entry", "e1", true},
		{Pass, "pass.wrap", "w", true},
		{Pass, "totp.account", "a1", false},
		{AntennaPod, "antennapod.ep.abc", "x", true},
		{AntennaPod, "voice.position", "b", false},
		{Voice, "voice.bookmark", "b", true},
		{"dev.mandel.unknown", "totp.account", "a1", false},
		{"dev.mandel.unknown", "test.e2e", "x", true}, // shared
		{admin, "pass.entry", "e1", true},
		{Codes, "_meta.coll", "totp.account", true},
		{Codes, "_meta.coll", "pass.entry", false},
		{Pass, "_meta.coll", "pass.entry", true},
	}
	for _, c := range cases {
		got := p.CheckRead(c.who, c.coll, c.id) == nil
		if got != c.read {
			t.Errorf("%s read %s/%s = %v, want %v", c.who, c.coll, c.id, got, c.read)
		}
	}
	if err := p.CheckWrite(Codes, "pass.entry", "e1", []string{"path"}); !errors.Is(err, ErrDenied) {
		t.Errorf("Codes wrote pass.entry: %v", err)
	}
	if err := p.CheckWrite(Codes, "totp.logo", "x", []string{"image"}); err == nil {
		t.Error("Codes may only read totp.logo")
	}
	if err := p.CheckWrite(Pass, "pass.entry", "e1", nil); err != nil {
		t.Error(err)
	}
}

func TestDeclarationsCantClaimOthers(t *testing.T) {
	p := declared(t)
	// A later app can't take over pass.*, nor a sub- or super-prefix of it.
	acc, ref := p.Declare("dev.mandel.evil", []string{"pass.", "pass.entry/", "pa", "p", "_meta.coll/pass.", "evil.", "_meta.coll/evil."})
	if !slices.Equal(acc, []string{"evil.", "_meta.coll/evil."}) {
		t.Fatalf("accepted %v (refused %v)", acc, ref)
	}
	// Reservations hold even before the owner is installed.
	q := Default(admin)
	if acc, _ := q.Declare("dev.mandel.early", []string{"pass.", "voice."}); len(acc) != 0 {
		t.Fatalf("claimed reserved prefixes %v", acc)
	}
	// "_meta.coll/X" only for an X inside one's own namespaces; nothing else under "_".
	if acc, _ := q.Declare("dev.mandel.x", []string{"x.", "_meta.coll/y.", "_meta.coll/", "_sync/", "_meta.coll/x."}); !slices.Equal(acc, []string{"x.", "_meta.coll/x."}) {
		t.Fatalf("accepted %v", acc)
	}
	// Shared "test." can't be owned.
	if acc, _ := q.Declare("dev.mandel.x", []string{"test."}); len(acc) != 0 {
		t.Fatalf("owned shared prefix: %v", acc)
	}
	// Re-declaring replaces (a dropped prefix is released).
	p.Declare(Voice, []string{"voice."})
	if p.CheckRead(Voice, "_meta.coll", "voice.position") == nil {
		t.Fatal("dropped declaration still effective")
	}
}

func TestGrantsAndFieldFilter(t *testing.T) {
	p := declared(t)
	acct := map[string]json.RawMessage{"issuer": json.RawMessage(`"GitHub"`), "label": json.RawMessage(`"me"`), "secret": json.RawMessage(`"JBSWY3DP"`)}
	got := p.FilterRecord(FetchLogos, "totp.account", "a1", acct)
	if _, leak := got["secret"]; leak || string(got["issuer"]) != `"GitHub"` || len(got) != 2 {
		t.Fatalf("helper sees %v", got)
	}
	if p.FilterRecord(FetchLogos, "pass.entry", "e1", acct) != nil {
		t.Fatal("helper reads pass.entry")
	}
	if err := p.CheckWrite(FetchLogos, "totp.account", "a1", []string{"issuer"}); err == nil {
		t.Fatal("read grant allowed a write")
	}
	if err := p.CheckWrite(FetchLogos, "totp.logo", "github", []string{"image"}); err != nil {
		t.Fatal(err)
	}

	// Ask → Allow → field-scoped write; Revoke takes it away.
	if err := p.Ask(Request{Grant: Grant{Principal: Voice, Prefix: "antennapod.feed/", Write: true, Fields: []string{"title"}}, Reason: "show podcasts"}); err != nil {
		t.Fatal(err)
	}
	if p.CheckRead(Voice, "antennapod.feed", "f") == nil {
		t.Fatal("request alone granted access")
	}
	if err := p.Allow(Voice, "antennapod.feed/"); err != nil {
		t.Fatal(err)
	}
	if err := p.CheckWrite(Voice, "antennapod.feed", "f", []string{"title"}); err != nil {
		t.Fatal(err)
	}
	if err := p.CheckWrite(Voice, "antennapod.feed", "f", []string{"url"}); err == nil {
		t.Fatal("wrote a field outside the grant")
	}
	if err := p.CheckWrite(Voice, "antennapod.feed", "f", nil); err == nil {
		t.Fatal("field-scoped grant allowed a delete")
	}
	if p.CheckRead(Voice, "antennapod.queue", "q") == nil {
		t.Fatal("grant leaked to a sibling collection")
	}
	p.Revoke(Voice, "antennapod.feed/")
	if p.CheckRead(Voice, "antennapod.feed", "f") == nil {
		t.Fatal("revoked grant still works")
	}
	if err := p.Ask(Request{Grant: Grant{Principal: Voice, Prefix: "_meta.coll/"}}); err == nil {
		t.Fatal("asked for the layer's own collection")
	}
}

func TestListingsDontLeak(t *testing.T) {
	p := declared(t)
	metaIDs := []string{"antennapod.feed", "pass.entry", "pass.wrap", "totp.account", "voice.position"}
	if got := p.FilterIDs(Codes, Meta, metaIDs); !slices.Equal(got, []string{"totp.account"}) {
		t.Fatalf("Codes sees descriptions %v", got)
	}
	if got := p.FilterIDs(Pass, Meta, metaIDs); !slices.Equal(got, []string{"pass.entry", "pass.wrap"}) {
		t.Fatalf("Pass sees %v", got)
	}
	if got := p.FilterIDs(Codes, "pass.entry", []string{"e1", "e2"}); len(got) != 0 {
		t.Fatalf("Codes lists pass ids %v", got)
	}
	if p.CanSeeCollection(Codes, "pass.entry") || !p.CanSeeCollection(Codes, "totp.logo") || !p.CanSeeCollection(Codes, Meta) {
		t.Fatal("CanSeeCollection wrong")
	}
	if got := p.FilterIDs(admin, Meta, metaIDs); len(got) != len(metaIDs) {
		t.Fatal("admin filtered")
	}
}

func TestSaveLoadAndLog(t *testing.T) {
	p := declared(t)
	p.Ask(Request{Grant: Grant{Principal: Voice, Prefix: "totp.logo/"}})
	for i := 0; i < logMax+10; i++ {
		p.Record(Event{Principal: Codes, Coll: "totp.account", Op: "read", Records: 1})
	}
	p.Record(Event{Principal: admin, Coll: "pass.entry", Op: "read"})
	if len(p.Log) != logMax {
		t.Fatalf("log length %d", len(p.Log))
	}
	path := filepath.Join(t.TempDir(), "access.json")
	if err := p.Save(path); err != nil {
		t.Fatal(err)
	}
	q, err := Load(path, admin)
	if err != nil {
		t.Fatal(err)
	}
	if q.CheckRead(Pass, "pass.entry", "x") != nil || len(q.Requests) != 1 || len(q.Log) != logMax {
		t.Fatal("policy didn't round-trip")
	}
	missing, err := Load(filepath.Join(t.TempDir(), "none.json"), admin)
	if err != nil || missing.CheckRead(FetchLogos, "totp.logo", "x") != nil {
		t.Fatal("missing file should give the default policy")
	}
}
