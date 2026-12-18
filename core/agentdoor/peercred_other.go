//go:build !linux

package agentdoor

import (
	"errors"
	"net"
)

func peerUID(*net.UnixConn) (int, error) {
	return -1, errors.New("SO_PEERCRED only supported on linux")
}
