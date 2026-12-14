package main

import (
	"net"
	"strings"
	"testing"
)

func TestClassifyMapsTsnetErrors(t *testing.T) {
	cases := []struct {
		name       string
		err        string
		hadAuthKey bool
		want       string
	}{
		{"auth key rejected", "tsnet: auth key invalid", true, codeAuthFailed},
		{"unauthorized", "backend: unauthorized", true, codeAuthFailed},
		{"expired key", "backend: auth key expired", true, codeAuthFailed},
		{"auth text without key configured", "auth key invalid", false, codeNetwork},
		{"netlink denied", "route ip+net: netlinkrib: permission denied", true, codeNetworkSetup},
		{"net.Interfaces denied", "net.Interfaces: permission denied", true, codeNetworkSetup},
		{"generic dial failure", "dial tcp 1.2.3.4:443: i/o timeout", true, codeNetwork},
		{"nil error", "", false, codeInternal},
	}
	for _, tc := range cases {
		var err error
		if tc.name != "nil error" {
			err = errTest(tc.err)
		}
		if got := classify(err, tc.hadAuthKey); got != tc.want {
			t.Errorf("%s: classify = %q, want %q", tc.name, got, tc.want)
		}
	}
}

func TestClassifyListenMapsFunnelAndHTTPS(t *testing.T) {
	cases := map[string]string{
		"Funnel not available; HTTPS must be enabled. See https://tailscale.com/s/https": codeHTTPSDisabled,
		"tsnet: you must enable MagicDNS in the DNS page of the admin panel":             codeHTTPSDisabled,
		"Funnel not available; \"funnel\" node attribute not set.":                       codeFunnelDisabled,
		"port 443 is not allowed for funnel":                                             codeFunnelDisabled,
		"listen tcp :443: listen tcp :443: cannot assign requested address":              codeListenFailed,
	}
	for msg, want := range cases {
		if got := classifyListen(errTest(msg)); got != want {
			t.Errorf("classifyListen(%q) = %q, want %q", msg, got, want)
		}
	}
}

func TestSafeDetailRedactsSecretsAndURLs(t *testing.T) {
	const authKey = "tskey-auth-k1234567890CNTRL-SECRETVALUE"
	const proxySecret = "proxy-secret-abcdefghijklmnopqrstuvwxyz012345"
	raw := "Post \"https://controlplane.tailscale.com/a/b?token=topsecret#frag\": " +
		"authkey=" + authKey + " Bearer tok_999 proxy " + proxySecret + " tskey-auth-OTHERKEY"
	got := safeDetail(errTest(raw), authKey, proxySecret)
	for _, bad := range []string{authKey, proxySecret, "topsecret", "tok_999", "OTHERKEY", "tskey"} {
		if strings.Contains(got, bad) {
			t.Errorf("detail leaked %q: %s", bad, got)
		}
	}
	if !strings.Contains(got, "https://controlplane.tailscale.com/[redacted]") {
		t.Errorf("detail lost the host: %s", got)
	}
	if !strings.Contains(got, "Post") {
		t.Errorf("detail lost the useful error text: %s", got)
	}
}

func TestSanitizeDetailIsOneBoundedLine(t *testing.T) {
	got := sanitizeDetail("line1\nline2\r\n\x00" + strings.Repeat("a", 500))
	if strings.ContainsAny(got, "\n\r\x00") {
		t.Errorf("control characters remain: %q", got)
	}
	if len(got) > maxDetailBytes {
		t.Errorf("detail length %d exceeds %d", len(got), maxDetailBytes)
	}
	if !strings.HasSuffix(got, "...") {
		t.Errorf("long detail was not truncated: %q", got)
	}
}

func TestParseAndroidNetwork(t *testing.T) {
	raw := `{"default":"rmnet0","interfaces":[{"name":"rmnet0","addresses":["10.20.30.40/24","fe80::1/64"]},{"name":"wlan0","addresses":["192.168.1.7/24"]}]}`
	list, def, err := parseAndroidNetwork(raw)
	if err != nil {
		t.Fatal(err)
	}
	if def != "rmnet0" {
		t.Errorf("default interface = %q, want rmnet0", def)
	}
	if len(list) != 2 {
		t.Fatalf("got %d interfaces, want 2", len(list))
	}
	if list[0].Name != "rmnet0" || len(list[0].AltAddrs) != 1 {
		t.Errorf("rmnet0 = %+v", list[0])
	}
	if !list[0].IsUp() {
		t.Error("synthetic interface must be up")
	}
	ipNet, ok := list[0].AltAddrs[0].(*net.IPNet)
	if !ok {
		t.Fatalf("address type = %T", list[0].AltAddrs[0])
	}
	if ipNet.IP.String() != "10.20.30.40" {
		t.Errorf("host IP = %q", ipNet.IP.String())
	}
	if ones, _ := ipNet.Mask.Size(); ones != 24 {
		t.Errorf("prefix length = %d", ones)
	}
}

func TestParseAndroidNetworkRejectsMissingOrEmpty(t *testing.T) {
	for _, raw := range []string{
		"",
		"not json",
		`{"interfaces":[]}`,
		`{"interfaces":[{"name":"wlan0","addresses":["127.0.0.1/8","not-a-cidr"]}]}`,
	} {
		if _, _, err := parseAndroidNetwork(raw); err == nil {
			t.Errorf("parseAndroidNetwork(%q) accepted", raw)
		}
	}
}

func TestLoadConfigReadsAuthKey(t *testing.T) {
	m := validEnv()
	m["NABD_TS_AUTHKEY"] = "tskey-auth-test"
	c, err := loadConfig(env(m))
	if err != nil {
		t.Fatal(err)
	}
	if c.AuthKey != "tskey-auth-test" {
		t.Errorf("auth key not read from env")
	}
}
