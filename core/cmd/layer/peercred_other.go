//go:build !linux

package main

import (
	"errors"
	"net"
)

func peerUID(c *net.UnixConn) (int, error) { return -1, errors.New("SO_PEERCRED is Linux-only") }
