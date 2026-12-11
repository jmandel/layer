//go:build !linux

package core

import "errors"

var errNoRenameNoReplace = errors.New("renameat2 RENAME_NOREPLACE unsupported")

func renameNoReplace(from, to string) error { return errNoRenameNoReplace }
