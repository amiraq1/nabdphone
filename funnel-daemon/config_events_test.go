package main

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"
)

const testSecret = "0123456789abcdef0123456789abcdef"

func env(m map[string]string) func(string) string {
	return func(k string) string { return m[k] }
}

func validEnv() map[string]string {
	return map[string]string{
		"NABD_TS_MODE":        "funnel",
		"NABD_TS_HOSTNAME":    "nabdphone",
		"NABD_TS_STATE_DIR":   "/data/user/0/app/files/tsnet-state",
		"NABD_APP_CHANNEL":    "127.0.0.1:45678",
		"NABD_CHANNEL_SECRET": testSecret,
	}
}

func TestLoadConfigAcceptsAValidEnvironment(t *testing.T) {
	c, err := loadConfig(env(validEnv()))
	if err != nil {
		t.Fatal(err)
	}
	if c.Mode != "funnel" || c.Hostname != "nabdphone" || c.AppChannel != "127.0.0.1:45678" || c.AuthKey != "" {
		t.Errorf("unexpected config: %+v", c)
	}
}

func TestLoadConfigRejectsBadValues(t *testing.T) {
	cases := map[string]func(map[string]string){
		"mode local":         func(m map[string]string) { m["NABD_TS_MODE"] = "local" },
		"mode empty":         func(m map[string]string) { delete(m, "NABD_TS_MODE") },
		"hostname uppercase": func(m map[string]string) { m["NABD_TS_HOSTNAME"] = "Nabd" },
		"hostname dot":       func(m map[string]string) { m["NABD_TS_HOSTNAME"] = "a.b" },
		"hostname hyphen":    func(m map[string]string) { m["NABD_TS_HOSTNAME"] = "-a" },
		"hostname empty":     func(m map[string]string) { m["NABD_TS_HOSTNAME"] = "" },
		"no state dir":       func(m map[string]string) { delete(m, "NABD_TS_STATE_DIR") },
		"channel remote":     func(m map[string]string) { m["NABD_APP_CHANNEL"] = "10.0.0.5:8765" },
		"channel hostname":   func(m map[string]string) { m["NABD_APP_CHANNEL"] = "localhost:8765" },
		"channel port 0":     func(m map[string]string) { m["NABD_APP_CHANNEL"] = "127.0.0.1:0" },
		"channel port big":   func(m map[string]string) { m["NABD_APP_CHANNEL"] = "127.0.0.1:70000" },
		"channel no port":    func(m map[string]string) { m["NABD_APP_CHANNEL"] = "127.0.0.1" },
		"short secret":       func(m map[string]string) { m["NABD_CHANNEL_SECRET"] = "short" },
	}
	for name, mutate := range cases {
		m := validEnv()
		mutate(m)
		if _, err := loadConfig(env(m)); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestEventsAreOneJSONObjectPerLine(t *testing.T) {
	var buf bytes.Buffer
	em := newEmitter(&buf)
	em.starting()
	em.authRequired("https://login.tailscale.com/a/abc")
	em.ready("phone.tail1234.ts.net", "funnel")
	em.failure(codeNetwork, "")
	em.stopped()

	lines := strings.Split(strings.TrimSpace(buf.String()), "\n")
	if len(lines) != 5 {
		t.Fatalf("got %d lines: %q", len(lines), buf.String())
	}
	want := []string{"starting", "auth_required", "ready", "error", "stopped"}
	for i, l := range lines {
		var ev map[string]string
		if err := json.Unmarshal([]byte(l), &ev); err != nil {
			t.Fatalf("line %d not JSON: %v", i, err)
		}
		if ev["event"] != want[i] {
			t.Errorf("line %d event = %q", i, ev["event"])
		}
	}
	if !strings.Contains(lines[2], `"fqdn":"phone.tail1234.ts.net"`) || !strings.Contains(lines[2], `"mode":"funnel"`) {
		t.Errorf("ready line: %s", lines[2])
	}
	if !strings.Contains(lines[3], `"code":"network"`) {
		t.Errorf("error line: %s", lines[3])
	}
}

func TestEventsNeverContainSecrets(t *testing.T) {
	var buf bytes.Buffer
	em := newEmitter(&buf)
	cfg, _ := loadConfig(env(validEnv()))
	em.starting()
	em.ready("phone.tail1234.ts.net", cfg.Mode)
	em.failure(classify(errTest("tskey-auth-SECRET unauthorized"), true), safeDetail(errTest("tskey-auth-SECRET unauthorized"), "tskey-auth-SECRET", testSecret))
	out := buf.String()
	if strings.Contains(out, testSecret) || strings.Contains(out, "tskey") || strings.Contains(out, "SECRET") {
		t.Errorf("secret in output: %q", out)
	}
	if !strings.Contains(out, `"code":"auth_failed"`) {
		t.Errorf("auth failure not classified: %q", out)
	}
}

type errTest string

func (e errTest) Error() string { return string(e) }
