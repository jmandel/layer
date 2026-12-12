package keyguard

import "golang.org/x/sys/unix"

// Harden is called by every process that will hold the device key: it turns
// off core dumps and marks the process non-dumpable, which also stops other
// processes of the same user from ptrace-attaching to it or reading
// /proc/<pid>/mem (root still can).
func Harden() error {
	if err := unix.Setrlimit(unix.RLIMIT_CORE, &unix.Rlimit{}); err != nil {
		return err
	}
	return unix.Prctl(unix.PR_SET_DUMPABLE, 0, 0, 0, 0)
}

// Lock keeps a buffer out of swap (best effort; the limit on locked memory
// may refuse it, and woodear has no swap anyway).
func Lock(b []byte) {
	if len(b) > 0 {
		unix.Mlock(b)
	}
}
