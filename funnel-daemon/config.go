package main

import (
	"errors"
	"net"
	"regexp"
	"strconv"
)

// config is read once from the environment set by the Android supervisor.
// Secrets (Secret, AuthKey) are never printed, logged or echoed in events.
type config struct {
	Mode     string // "tailnet" or "funnel"
	Hostname string
	StateDir string
	Upstream string // 127.0.0.1:<port>
	Secret   string // per-run proxy secret, injected as X-Nabd-Proxy-Auth
	AuthKey  string // optional
}

var hostnameRe = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)

var errBadConfig = errors.New("bad config")

func loadConfig(getenv func(string) string) (config, error) {
	c := config{
		Mode:     getenv("NABD_TS_MODE"),
		Hostname: getenv("NABD_TS_HOSTNAME"),
		StateDir: getenv("NABD_TS_STATE_DIR"),
		Upstream: getenv("NABD_UPSTREAM"),
		Secret:   getenv("NABD_PROXY_SECRET"),
		AuthKey:  getenv("NABD_TS_AUTHKEY"),
	}
	if c.Mode != "tailnet" && c.Mode != "funnel" {
		return config{}, errBadConfig
	}
	if !hostnameRe.MatchString(c.Hostname) {
		return config{}, errBadConfig
	}
	if c.StateDir == "" {
		return config{}, errBadConfig
	}
	host, port, err := net.SplitHostPort(c.Upstream)
	if err != nil || host != "127.0.0.1" {
		return config{}, errBadConfig // the helper only ever forwards to loopback
	}
	if p, err := strconv.Atoi(port); err != nil || p < 1 || p > 65535 {
		return config{}, errBadConfig
	}
	if len(c.Secret) < 32 {
		return config{}, errBadConfig
	}
	return c, nil
}
