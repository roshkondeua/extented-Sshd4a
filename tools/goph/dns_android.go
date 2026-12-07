package main

import (
	"context"
	"net"
	"os"
	"time"
)

// Android has no /etc/resolv.conf, so Go's built-in resolver would ask 127.0.0.1:53 and
// every host NAME would fail to resolve (IP addresses are not affected).
// Added by the Sshd4a build (tools/goph/build.sh); goph itself is unchanged.
//
//	SSHD4A_DNS=ip[:port]   use this nameserver (default 1.1.1.1:53 when /etc/resolv.conf is missing)
func init() {
	ns := os.Getenv("SSHD4A_DNS")
	if ns == "" {
		if _, err := os.Stat("/etc/resolv.conf"); err == nil {
			return // a normal system: keep Go's default behaviour
		}
		ns = "1.1.1.1:53"
	}
	if _, _, err := net.SplitHostPort(ns); err != nil {
		ns = net.JoinHostPort(ns, "53")
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			d := net.Dialer{Timeout: 5 * time.Second}
			return d.DialContext(ctx, network, ns)
		},
	}
}
