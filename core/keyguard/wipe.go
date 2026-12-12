package keyguard

// Wipe zeroes buffers that held key material. Go may have copied them (the
// parsed keys live in the heap), so this is best effort; the processes that
// hold keys are short-lived and exit right after.
func Wipe(bs ...[]byte) {
	for _, b := range bs {
		wipe(b)
	}
}

func wipe(b []byte) {
	for i := range b {
		b[i] = 0
	}
}
