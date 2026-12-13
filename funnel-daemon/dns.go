package main

import (
	"context"
	"net"
	"net/netip"
	"os"
	"strings"
	"time"
)

// Android has no /etc/resolv.conf, and Go's pure resolver then falls back to 127.0.0.1:53 and
// [::1]:53, where nothing listens. The Android app therefore passes the active network's DNS
// servers in NABD_DNS_SERVERS (comma separated IPs, from ConnectivityManager.getLinkProperties).
// The helper routes lookups through them. Without them, and without a usable resolv.conf, it falls
// back to well-known public resolvers so the tunnel can still reach the control plane.

const maxDNSServers = 4

// fallbackDNS is used only when neither NABD_DNS_SERVERS nor /etc/resolv.conf is available.
var fallbackDNS = []string{"1.1.1.1", "8.8.8.8"}

// parseDNSServers returns the valid, de-duplicated IP literals from a comma/space separated list.
// Anything that is not a plain IP (host names, ports, zones) is dropped so a bad value can never
// make the resolver depend on resolving a name first.
func parseDNSServers(list string) []string {
	var out []string
	seen := map[string]bool{}
	for _, f := range strings.FieldsFunc(list, func(r rune) bool { return r == ',' || r == ' ' || r == ';' }) {
		ip, err := netip.ParseAddr(f)
		if err != nil || ip.Zone() != "" || ip.IsUnspecified() || ip.IsMulticast() {
			continue
		}
		s := ip.Unmap().String()
		if seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
		if len(out) == maxDNSServers {
			break
		}
	}
	return out
}

// chooseDNSServers decides which servers to use. hasResolvConf reports whether the system file exists.
// It returns nil when the default Go resolver should be left alone.
func chooseDNSServers(envList string, hasResolvConf bool) []string {
	if s := parseDNSServers(envList); len(s) > 0 {
		return s
	}
	if hasResolvConf {
		return nil
	}
	return append([]string(nil), fallbackDNS...)
}

// newResolver builds a pure-Go resolver that dials the given servers in order.
func newResolver(servers []string, dial func(ctx context.Context, network, addr string) (net.Conn, error)) *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			var lastErr error
			for _, s := range servers {
				c, err := dial(ctx, network, net.JoinHostPort(s, "53"))
				if err == nil {
					return c, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

func configureDNS(getenv func(string) string) {
	_, err := os.Stat("/etc/resolv.conf")
	servers := chooseDNSServers(getenv("NABD_DNS_SERVERS"), err == nil)
	if len(servers) == 0 {
		return
	}
	d := net.Dialer{Timeout: 5 * time.Second}
	net.DefaultResolver = newResolver(servers, d.DialContext)
}
