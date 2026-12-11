package core

import (
	"errors"

	"golang.org/x/sys/unix"
)

var errNoRenameNoReplace = errors.New("renameat2 RENAME_NOREPLACE unsupported")

func renameNoReplace(from, to string) error {
	err := unix.Renameat2(unix.AT_FDCWD, from, unix.AT_FDCWD, to, unix.RENAME_NOREPLACE)
	switch {
	case err == nil:
		return nil
	case errors.Is(err, unix.EEXIST):
		return errors.Join(err, errExist)
	case errors.Is(err, unix.ENOSYS), errors.Is(err, unix.EINVAL):
		return errNoRenameNoReplace
	}
	return err
}
