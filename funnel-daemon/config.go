package main

import (
	"errors"
	"net"
	"regexp"
	"strconv"
)

// config is read once from the environment set by the Android supervisor.
// Secrets (ChannelSecret, AuthKey) are never printed, logged or echoed in events.
type config struct {
	Mode           string // "tailnet" or "funnel"
	Hostname       string
	StateDir       string
	AppChannel     string // 127.0.0.1:<port> for the authenticated local app channel
	ChannelSecret  string // per-run HMAC-SHA256 secret for the local channel
	OAuthStateFile string // optional path for persisted OAuth clients/tokens (SHA-256 hashes only)
	AuthKey        string // optional
}

var hostnameRe = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)

var errBadConfig = errors.New("bad config")

func loadConfig(getenv func(string) string) (config, error) {
	c := config{
		Mode:           getenv("NABD_TS_MODE"),
		Hostname:       getenv("NABD_TS_HOSTNAME"),
		StateDir:       getenv("NABD_TS_STATE_DIR"),
		AppChannel:     getenv("NABD_APP_CHANNEL"),
		ChannelSecret:  getenv("NABD_CHANNEL_SECRET"),
		OAuthStateFile: getenv("NABD_OAUTH_STATE_FILE"),
		AuthKey:        getenv("NABD_TS_AUTHKEY"),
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
	host, port, err := net.SplitHostPort(c.AppChannel)
	if err != nil || host != "127.0.0.1" {
		return config{}, errBadConfig // local channel is strictly loopback
	}
	if p, err := strconv.Atoi(port); err != nil || p < 1 || p > 65535 {
		return config{}, errBadConfig
	}
	if len(c.ChannelSecret) < 32 {
		return config{}, errBadConfig
	}
	return c, nil
}
