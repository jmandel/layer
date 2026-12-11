//go:build tools

// Keeps golang.org/x/mobile in go.mod for `gomobile bind` (see android/build-core.sh).
package mobile

import _ "golang.org/x/mobile/bind"
