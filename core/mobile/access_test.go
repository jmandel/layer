package mobile

import (
	"path/filepath"
	"strings"
	"testing"
)

// The provider's calls for "list pass.entry", in the order LayerProvider
// makes them (declareFrom → visible → filterIDs/filterRecord), with the
// namespaces each app's manifest declares. Only Pass may list pass.entry.
func TestProviderRefusesPassListingForOtherApps(t *testing.T) {
	a, err := OpenAccess(filepath.Join(t.TempDir(), "access.json"), "dev.mandel.layer")
	if err != nil {
		t.Fatal(err)
	}
	manifests := map[string]string{
		"dev.mandel.layer.pass": "pass.,_meta.coll/pass.",
		"dev.mandel.layer.totp": codesManifest,
		"dev.mandel.antennapod": "antennapod.,_meta.coll/antennapod.",
		"dev.mandel.voice":      "voice.,_meta.coll/voice.",
		"dev.mandel.unknown":    "",
		// A layer-signed app trying to claim Pass's namespace is refused.
		"dev.mandel.sneaky": "pass.,sneaky.",
	}
	for pkg, ns := range manifests {
		refused := a.Declare(pkg, ns)
		if pkg == "dev.mandel.sneaky" {
			if refused != "pass." {
				t.Fatalf("sneaky claim: refused %q", refused)
			}
		} else if refused != "" {
			t.Fatalf("%s: refused %q", pkg, refused)
		}
	}
	ids := `["e1","e2"]`
	entry := `{"path":"example/bank","url":"bank.example.com","body":"pass1.x.y","test":true}`

	if !a.CanSeeCollection("dev.mandel.layer.pass", "pass.entry") || a.FilterIDs("dev.mandel.layer.pass", "pass.entry", ids) != ids {
		t.Fatal("Pass can't list its own entries")
	}
	for pkg := range manifests {
		if pkg == "dev.mandel.layer.pass" {
			continue
		}
		// visible() refuses the collection, so list/ids/deleted fail with "access denied".
		if a.CanSeeCollection(pkg, "pass.entry") {
			t.Errorf("%s may list pass.entry", pkg)
		}
		// Even if it got past that, every record is filtered out.
		if got := a.FilterIDs(pkg, "pass.entry", ids); got != "[]" {
			t.Errorf("%s sees ids %s", pkg, got)
		}
		if a.FilterRecord(pkg, "pass.entry", "e1", entry) != "" {
			t.Errorf("%s reads an entry", pkg)
		}
		if err := a.CheckRead(pkg, "pass.entry", "e1"); err == nil || !strings.Contains(err.Error(), "access denied") {
			t.Errorf("%s get: %v", pkg, err)
		}
		if err := a.CheckWrite(pkg, "pass.entry", "e1", `{"path":"x"}`); err == nil {
			t.Errorf("%s may write pass.entry", pkg)
		}
		if got := a.FilterIDs(pkg, "_meta.coll", `["pass.entry","pass.wrap"]`); got != "[]" {
			t.Errorf("%s sees Pass's collection names via _meta.coll: %s", pkg, got)
		}
	}
	// Refusals land in the local access log.
	a.Record("dev.mandel.layer.totp", "pass.entry", "list", 0, true)
	if !strings.Contains(a.Snapshot(), `"denied": true`) {
		t.Fatal("refusal not logged")
	}
}

// Codes' manifest (android/totp/src/main/AndroidManifest.xml).
const codesManifest = "totp.account/,totp.usage/,totp.wrap/,totp.member/,_meta.coll/totp.account/,_meta.coll/totp.usage/,_meta.coll/totp.wrap/,_meta.coll/totp.member/"

// Codes' records, including its vault (totp.wrap, totp.member), are Codes'
// alone: other apps can't list or read them, and the logo helper's grant
// returns only issuer and label, never the sealed (or a legacy plaintext)
// secret.
func TestProviderRefusesTotpForOtherApps(t *testing.T) {
	a, err := OpenAccess(filepath.Join(t.TempDir(), "access.json"), "dev.mandel.layer")
	if err != nil {
		t.Fatal(err)
	}
	manifests := map[string]string{
		"dev.mandel.layer.totp": codesManifest,
		"dev.mandel.layer.pass": "pass.,_meta.coll/pass.",
		"dev.mandel.antennapod": "antennapod.,_meta.coll/antennapod.",
		"dev.mandel.unknown":    "",
		"dev.mandel.sneaky":     "totp.wrap/,sneaky.",
	}
	for pkg, ns := range manifests {
		refused := a.Declare(pkg, ns)
		if pkg == "dev.mandel.sneaky" {
			if refused != "totp.wrap/" {
				t.Fatalf("sneaky claim: refused %q", refused)
			}
		} else if refused != "" {
			t.Fatalf("%s: refused %q", pkg, refused)
		}
	}
	ids := `["a1","a2"]`
	acct := `{"issuer":"GitHub","label":"me","sealed":"codes1.x.y","secret":"JBSWY3DPEHPK3PXP","digits":6}`
	for _, coll := range []string{"totp.account", "totp.wrap", "totp.member", "totp.usage"} {
		if !a.CanSeeCollection("dev.mandel.layer.totp", coll) || a.FilterIDs("dev.mandel.layer.totp", coll, ids) != ids {
			t.Fatalf("Codes can't list its own %s", coll)
		}
		if err := a.CheckWrite("dev.mandel.layer.totp", coll, "a1", `{"x":1}`); err != nil {
			t.Fatalf("Codes can't write %s: %v", coll, err)
		}
		for pkg := range manifests {
			if pkg == "dev.mandel.layer.totp" {
				continue
			}
			if a.CanSeeCollection(pkg, coll) {
				t.Errorf("%s may list %s", pkg, coll)
			}
			if got := a.FilterIDs(pkg, coll, ids); got != "[]" {
				t.Errorf("%s sees %s ids %s", pkg, coll, got)
			}
			if a.FilterRecord(pkg, coll, "a1", acct) != "" {
				t.Errorf("%s reads %s", pkg, coll)
			}
			if err := a.CheckRead(pkg, coll, "a1"); err == nil || !strings.Contains(err.Error(), "access denied") {
				t.Errorf("%s get %s: %v", pkg, coll, err)
			}
			if err := a.CheckWrite(pkg, coll, "a1", `{"issuer":"x"}`); err == nil {
				t.Errorf("%s may write %s", pkg, coll)
			}
		}
	}
	// The logo helper: issuer and label of accounts, nothing else, no vault records.
	const logos = "helper:fetch-logos"
	if got := a.FilterRecord(logos, "totp.account", "a1", acct); got != `{"issuer":"GitHub","label":"me"}` {
		t.Fatalf("logo helper sees %s", got)
	}
	for _, coll := range []string{"totp.wrap", "totp.member"} {
		if a.CanSeeCollection(logos, coll) || a.FilterRecord(logos, coll, "a1", acct) != "" {
			t.Errorf("logo helper reads %s", coll)
		}
	}
	if err := a.CheckWrite(logos, "totp.account", "a1", `{"issuer":"x"}`); err == nil {
		t.Error("logo helper may write accounts")
	}
}
