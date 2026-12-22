package core

import (
	"bytes"
	"errors"
	"fmt"
	"path"
)

// Report says what one Replicate call moved.
type Report struct {
	Sent, Received int
}

// Replicate copies every roster version and segment that one side has and
// the other lacks, in both directions. Files are immutable, so copying is
// enough; neither side needs to trust the other, because readers verify
// segments themselves. The same roster version with different contents means
// two devices changed the roster while apart: that's reported, not merged.
func Replicate(local, peer Store) (Report, error) {
	return ReplicateSkipping(local, peer, func(string) bool { return false })
}

// ReplicateSkipping is Replicate, leaving out paths skip reports (segments and
// checkpoints already folded into an adopted checkpoint) in both directions.
func ReplicateSkipping(local, peer Store, skip func(path string) bool) (Report, error) {
	peer = Snapshot(peer)
	var rep Report
	n, err := copyMissing(local, peer, "roster", true, nil)
	rep.Sent += n
	if err != nil {
		return rep, err
	}
	n, err = copyMissing(peer, local, "roster", true, nil)
	rep.Received += n
	if err != nil {
		return rep, err
	}
	for _, top := range []string{"checkpoints", "logs"} {
		devs, err := union(local, peer, top)
		if err != nil {
			return rep, err
		}
		for _, d := range devs {
			n, err := copyMissing(local, peer, top+"/"+d, false, skip)
			rep.Sent += n
			if err != nil {
				return rep, err
			}
			n, err = copyMissing(peer, local, top+"/"+d, false, skip)
			rep.Received += n
			if err != nil {
				return rep, err
			}
		}
	}
	return rep, nil
}

// FetchCheckpoints copies the peer's roster versions and checkpoints that
// local lacks (one direction), so the caller can adopt them before deciding
// which segments still need exchanging.
func FetchCheckpoints(local, peer Store, skip func(path string) bool) (int, error) {
	got, err := copyMissing(peer, local, "roster", true, nil)
	if err != nil {
		return got, err
	}
	devs, err := peer.List("checkpoints")
	if err != nil {
		return got, err
	}
	for _, d := range devs {
		n, err := copyMissing(peer, local, "checkpoints/"+d, false, skip)
		got += n
		if err != nil {
			return got, err
		}
	}
	return got, nil
}

// snapshot is a peer's copy as it looked when each directory was first listed.
// Files are immutable and only ever added, so an earlier view is still a true
// one: whatever arrived since is picked up by the next sync.
type snapshot struct {
	Store
	lists   map[string][]string
	rosters map[string][]byte
}

// Snapshot wraps peer so that one sync asks it for each listing and roster
// version once, however many steps need it.
func Snapshot(peer Store) Store {
	if s, ok := peer.(*snapshot); ok {
		return s
	}
	return &snapshot{Store: peer, lists: map[string][]string{}, rosters: map[string][]byte{}}
}

func (s *snapshot) List(dir string) ([]string, error) {
	if names, ok := s.lists[dir]; ok {
		return names, nil
	}
	names, err := s.Store.List(dir)
	if err == nil {
		s.lists[dir] = names
	}
	return names, err
}

func (s *snapshot) Read(p string) ([]byte, error) {
	if data, ok := s.rosters[p]; ok {
		return data, nil
	}
	data, err := s.Store.Read(p)
	if err == nil && path.Dir(p) == "roster" {
		s.rosters[p] = data
	}
	return data, err
}

// Create adds a file. The listings it changes are asked for again if needed.
func (s *snapshot) Create(p string, data []byte) error {
	for d := path.Dir(p); d != "."; d = path.Dir(d) {
		delete(s.lists, d)
	}
	return s.Store.Create(p, data)
}

// ErrRosterFork: two different roster files claim the same version.
var ErrRosterFork = errors.New("roster forked: two devices changed it while apart")

func copyMissing(from, to Store, dir string, compare bool, skip func(string) bool) (int, error) {
	src, err := from.List(dir)
	if err != nil {
		return 0, err
	}
	dst, err := to.List(dir)
	if err != nil {
		return 0, err
	}
	have := map[string]bool{}
	for _, n := range dst {
		have[n] = true
	}
	if compare {
		// Only the newest version both have needs comparing. A fork stops the
		// copying right here, so nothing newer is ever shared across one: if
		// this version is the same on both sides, so are all before it.
		newest := ""
		for _, name := range src {
			if have[name] && name > newest {
				newest = name
			}
		}
		if newest != "" {
			if err := sameBytes(from, to, dir+"/"+newest); err != nil {
				return 0, err
			}
		}
	}
	copied := 0
	for _, name := range src {
		path := dir + "/" + name
		if have[name] || skip != nil && skip(path) {
			continue
		}
		data, err := from.Read(path)
		if err != nil {
			return copied, err
		}
		err = to.Create(path, data)
		if errors.Is(err, ErrExists) {
			// Raced with another sync; fine if it's the same file.
			if err := sameBytes(from, to, path); err != nil {
				return copied, err
			}
			continue
		}
		if err != nil {
			return copied, err
		}
		copied++
	}
	return copied, nil
}

func sameBytes(a, b Store, path string) error {
	x, err := a.Read(path)
	if err != nil {
		return err
	}
	y, err := b.Read(path)
	if err != nil {
		return err
	}
	if !bytes.Equal(x, y) {
		if len(path) > 7 && path[:7] == "roster/" {
			return fmt.Errorf("%w (%s)", ErrRosterFork, path)
		}
		return fmt.Errorf("%s differs between peers", path)
	}
	return nil
}

func union(a, b Store, dir string) ([]string, error) {
	x, err := a.List(dir)
	if err != nil {
		return nil, err
	}
	y, err := b.List(dir)
	if err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	var out []string
	for _, n := range append(x, y...) {
		if !seen[n] {
			seen[n] = true
			out = append(out, n)
		}
	}
	return out, nil
}
