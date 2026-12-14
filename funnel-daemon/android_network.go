package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strings"

	"tailscale.com/net/netmon"
)

// androidNetworkJSON is the snapshot the Android app reads from ConnectivityManager.
// The helper is compiled for GOOS=android, where Go's net.Interfaces() is denied for
// app UIDs (SELinux netlink route socket), so Tailscale's netmon must be fed this instead.
type androidNetworkJSON struct {
	Default    string `json:"default"`
	Interfaces []struct {
		Name      string   `json:"name"`
		Addresses []string `json:"addresses"`
	} `json:"interfaces"`
}

func parseAndroidNetwork(raw string) ([]netmon.Interface, string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil, "", errors.New("network interface snapshot missing from Android")
	}
	var snap androidNetworkJSON
	if err := json.Unmarshal([]byte(raw), &snap); err != nil {
		return nil, "", fmt.Errorf("invalid network interface snapshot: %v", err)
	}
	seen := make(map[string]bool)
	var list []netmon.Interface
	for _, in := range snap.Interfaces {
		name := strings.TrimSpace(in.Name)
		if name == "" || seen[name] {
			continue
		}
		var addrs []net.Addr
		for _, cidr := range in.Addresses {
			ip, ipNet, err := net.ParseCIDR(strings.TrimSpace(cidr))
			if err != nil || ip == nil || ipNet == nil {
				continue
			}
			if ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() {
				continue
			}
			ipNet.IP = ip
			addrs = append(addrs, ipNet)
		}
		if len(addrs) == 0 {
			continue
		}
		seen[name] = true
		list = append(list, netmon.Interface{
			Interface: &net.Interface{
				Index: len(list) + 1,
				MTU:   1500,
				Name:  name,
				Flags: net.FlagUp | net.FlagRunning | net.FlagMulticast,
			},
			AltAddrs: addrs,
		})
	}
	if len(list) == 0 {
		return nil, "", errors.New("network interface snapshot has no usable interfaces")
	}
	defaultIface := strings.TrimSpace(snap.Default)
	if defaultIface == "" || !seen[defaultIface] {
		defaultIface = list[0].Name
	}
	return list, defaultIface, nil
}
