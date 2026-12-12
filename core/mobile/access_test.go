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
		"dev.mandel.layer.totp": "totp.account/,totp.usage/,_meta.coll/totp.account/,_meta.coll/totp.usage/",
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
