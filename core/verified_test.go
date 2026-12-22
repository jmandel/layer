package core

import (
	"encoding/json"
	"fmt"
	mrand "math/rand"
	"os"
	"path/filepath"
	"reflect"
	"testing"
	"time"
)

// What a device can observe, plus what decides its later behaviour.
func view(l *Layer) map[string]any {
	return map[string]any{
		"state": l.state, "applied": nonEmpty(l.applied), "unreadable": nonEmpty(l.unreadable), "failed": nonEmpty(l.failed),
		"covered": l.covered, "ckpts": l.ckpts, "own": l.ownSeq,
		"wall": l.clock.wall, "count": l.clock.count,
	}
}

func nonEmpty(m map[string]map[int]bool) map[string]map[int]bool {
	out := map[string]map[int]bool{}
	for k, v := range m {
		if len(v) > 0 {
			out[k] = v
		}
	}
	return out
}

func sameView(t *testing.T, step string, a, b *Layer) {
	t.Helper()
	// A full read forgets its own checkpoint's number once another device's
	// replaced it, and would use the number again; the verified state remembers.
	if a.ckptSeq < b.ckptSeq {
		t.Fatalf("%s: checkpoint number went back: %d < %d", step, a.ckptSeq, b.ckptSeq)
	}
	va, vb := view(a), view(b)
	for k := range va {
		if !reflect.DeepEqual(va[k], vb[k]) {
			t.Fatalf("%s: %s differs:\nverified %v\nfull     %v", step, k, va[k], vb[k])
		}
	}
}

// Whatever two devices do, continuing from the verified state gives exactly
// what reading the whole store gives.
func TestVerifiedStateMatchesFullRead(t *testing.T) {
	for seed := int64(0); seed < 12; seed++ {
		rng := mrand.New(mrand.NewSource(seed))
		desk, phone := must(NewDevice("desk")), must(NewDevice("phone"))
		ds, ps := DirStore{Root: t.TempDir()}, DirStore{Root: t.TempDir()}
		file := filepath.Join(t.TempDir(), "verified")
		ld := must(Create(desk, ds))
		ok(t, ld.AddDevice(phone.Card()))
		must(Replicate(ps, ds))
		lp := must(OpenVerified(phone, ps, desk.ID(), file))
		for i := 0; i < 60; i++ {
			l := []*Layer{ld, lp}[rng.Intn(2)]
			id := fmt.Sprint(rng.Intn(6))
			switch rng.Intn(9) {
			case 0:
				l.Delete("c", id)
				ok(t, l.Flush())
			case 1:
				l.Purge("c", id)
				ok(t, l.Flush())
			case 2:
				must(lp.SyncWith(ds))
				ok(t, ld.Sync())
			case 3:
				if rng.Intn(4) == 0 {
					ok(t, l.Checkpoint())
				}
			case 4:
				if rng.Intn(6) == 0 { // a new device: earlier segments aren't readable to it, and the roster moves on
					must(lp.SyncWith(ds))
					ok(t, ld.Sync())
					ok(t, ld.AddDevice(must(NewDevice("extra")).Card()))
				}
			case 5: // the app restarts
				full := must(Open(phone, ps, desk.ID()))
				lp = must(OpenVerified(phone, ps, desk.ID(), file))
				sameView(t, fmt.Sprintf("seed %d step %d", seed, i), lp, full)
			default:
				l.Set("c", id, map[string]json.RawMessage{"v": raw(rng.Intn(100)), fmt.Sprint("f", rng.Intn(3)): raw("x")})
				ok(t, l.Flush())
			}
		}
	}
}

func TestVerifiedStateIsUsedAndSealed(t *testing.T) {
	store := DirStore{Root: t.TempDir()}
	file := filepath.Join(t.TempDir(), "verified")
	dev := must(NewDevice("a"))
	must(Create(dev, store))
	l := must(OpenVerified(dev, store, dev.ID(), file))
	for i := 0; i < 100; i++ {
		l.Set("c", fmt.Sprint(i), map[string]json.RawMessage{"v": raw("SECRET")})
		ok(t, l.Flush())
	}
	ok(t, l.Sync())
	// Losing the old segments doesn't matter to it: they aren't read again.
	for i := 1; i <= 50; i++ {
		ok(t, store.Remove(segmentPath(dev.ID(), i)))
	}
	l = must(OpenVerified(dev, store, dev.ID(), file))
	if got := len(l.State().IDs("c")); got != 100 {
		t.Fatalf("%d records after reopening", got)
	}
	data := must(os.ReadFile(file))
	if string(data) == "" || contains(data, "SECRET") {
		t.Fatal("verified state isn't encrypted")
	}
	// Changed by anyone else, or another device's: ignored, and the store is read in full.
	data[len(data)/2] ^= 1
	ok(t, os.WriteFile(file, data, 0o600))
	l = must(OpenVerified(dev, store, dev.ID(), file))
	if got := len(l.State().IDs("c")); got != 50 {
		t.Fatalf("damaged file: %d records, want the 50 still in the store", got)
	}
}

func contains(b []byte, s string) bool {
	for i := 0; i+len(s) <= len(b); i++ {
		if string(b[i:i+len(s)]) == s {
			return true
		}
	}
	return false
}

func TestVerifiedStateOpensFast(t *testing.T) {
	store := DirStore{Root: t.TempDir()}
	file := filepath.Join(t.TempDir(), "verified")
	dev := must(NewDevice("a"))
	l := must(Create(dev, store))
	for i := 0; i < 1000; i++ {
		l.Set("c", fmt.Sprint(i%300), map[string]json.RawMessage{"v": raw(i)})
		ok(t, l.Flush())
	}
	st := time.Now()
	must(OpenVerified(dev, store, dev.ID(), file))
	first := time.Since(st)
	st = time.Now()
	must(OpenVerified(dev, store, dev.ID(), file))
	again := time.Since(st)
	t.Logf("1000 segments: first %v, then %v", first, again)
	if again > first/5 {
		t.Fatalf("reopening took %v, first %v", again, first)
	}
}
