package core

import (
	"errors"
	"os"
	"path/filepath"
	"sort"
)

// Store is the dumb shared storage. It only lists, reads and creates files;
// it never overwrites, so devices can't clobber each other and the store needs
// no locking. Everything stored is either public (roster) or encrypted+signed.
type Store interface {
	List(dir string) ([]string, error) // sorted names; empty if dir is missing
	Read(path string) ([]byte, error)
	Create(path string, data []byte) error // ErrExists if path exists
}

var ErrExists = errors.New("already exists")

// errExist makes a renameat2 EEXIST match os.ErrExist.
var errExist = os.ErrExist

// DirStore is a Store on a local directory (tests, or the store host itself).
type DirStore struct{ Root string }

func (s DirStore) List(dir string) ([]string, error) {
	ents, err := os.ReadDir(filepath.Join(s.Root, dir))
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var names []string
	for _, e := range ents {
		if e.Name()[0] != '.' {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	return names, nil
}

func (s DirStore) Read(path string) ([]byte, error) {
	return os.ReadFile(filepath.Join(s.Root, path))
}

// Create writes to a temp file and moves it into place without replacing an
// existing file (renameat2 RENAME_NOREPLACE; hard link where that's
// unavailable), so the file appears atomically and is never overwritten.
// Android forbids hard links in app storage, hence rename first.
func (s DirStore) Create(path string, data []byte) error {
	full := filepath.Join(s.Root, path)
	if err := os.MkdirAll(filepath.Dir(full), 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(full), ".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	tmp.Close()
	err = renameNoReplace(tmp.Name(), full)
	if errors.Is(err, errNoRenameNoReplace) {
		err = os.Link(tmp.Name(), full)
	}
	if errors.Is(err, os.ErrExist) {
		return ErrExists
	}
	return err
}

// Remove deletes a file from this copy (compaction prunes covered segments).
func (s DirStore) Remove(path string) error {
	err := os.Remove(filepath.Join(s.Root, path))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}
