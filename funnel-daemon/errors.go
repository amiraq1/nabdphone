package main

import (
	"net/url"
	"regexp"
	"strings"
	"unicode/utf8"
)

const maxDetailBytes = 300

var (
	tsKeyPattern    = regexp.MustCompile(`(?i)tskey-[a-z0-9_-]+`)
	bearerPattern   = regexp.MustCompile(`(?i)\b(bearer|authorization:)\s+[^\s,;]+`)
	secretKVPattern = regexp.MustCompile(`(?i)\b(auth[_ -]?key|authkey|token|secret|password|passwd|client_secret)=([^\s&,;]+)`)
	urlPattern      = regexp.MustCompile(`(?i)https?://[^\s"'<>]+`)
)

// classify maps a tsnet startup or login error to a code without exposing its text.
func classify(err error, hadAuthKey bool) string {
	if err == nil {
		return codeInternal
	}
	msg := strings.ToLower(err.Error())
	if hadAuthKey && isAuthFailure(msg) {
		return codeAuthFailed
	}
	if isNetworkSetupFailure(msg) {
		return codeNetworkSetup
	}
	return codeNetwork
}

func isAuthFailure(msg string) bool {
	for _, marker := range []string{
		"auth key", "authkey", "unauthorized", "invalid key", "key expired", "expired key",
	} {
		if strings.Contains(msg, marker) {
			return true
		}
	}
	return false
}

// isNetworkSetupFailure matches the Android app-UID failure mode where Go's netlink
// interface lookup is denied before Tailscale can reach the control plane.
func isNetworkSetupFailure(msg string) bool {
	return strings.Contains(msg, "netlink") ||
		strings.Contains(msg, "net.interfaces") ||
		strings.Contains(msg, "route ip+net") ||
		strings.Contains(msg, "interface getter")
}

// classifyListen maps a ListenFunnel / ListenTLS failure to an actionable code.
func classifyListen(err error) string {
	if err == nil {
		return codeInternal
	}
	msg := strings.ToLower(err.Error())
	if strings.Contains(msg, "https must be enabled") ||
		strings.Contains(msg, "enable magicdns") ||
		strings.Contains(msg, "https in the admin") {
		return codeHTTPSDisabled
	}
	if strings.Contains(msg, "funnel") &&
		(strings.Contains(msg, "not available") || strings.Contains(msg, "not set") ||
			strings.Contains(msg, "not enabled") || strings.Contains(msg, "disabled") ||
			strings.Contains(msg, "not allowed")) {
		return codeFunnelDisabled
	}
	return codeListenFailed
}

// safeDetail renders an error for the UI/log with every known secret and token redacted.
func safeDetail(err error, secrets ...string) string {
	if err == nil {
		return ""
	}
	return sanitizeDetail(err.Error(), secrets...)
}

func sanitizeDetail(raw string, secrets ...string) string {
	s := raw
	for _, secret := range secrets {
		if len(secret) >= 4 {
			s = strings.ReplaceAll(s, secret, "[redacted]")
		}
	}
	s = tsKeyPattern.ReplaceAllString(s, "[redacted]")
	s = bearerPattern.ReplaceAllStringFunc(s, func(m string) string {
		if i := strings.IndexAny(m, " \t"); i >= 0 {
			return m[:i] + " [redacted]"
		}
		return "[redacted]"
	})
	s = secretKVPattern.ReplaceAllString(s, "$1=[redacted]")
	s = urlPattern.ReplaceAllStringFunc(s, redactURL)
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f || r == 0x85 || r == 0x2028 || r == 0x2029 {
			return ' '
		}
		return r
	}, s)
	s = strings.Join(strings.Fields(s), " ")
	if len(s) > maxDetailBytes {
		var b strings.Builder
		for _, r := range s {
			if b.Len()+utf8.RuneLen(r) > maxDetailBytes-3 {
				break
			}
			b.WriteRune(r)
		}
		s = b.String() + "..."
	}
	return s
}

// redactURL keeps only the scheme and host so credentials, paths and query strings cannot leak.
func redactURL(raw string) string {
	const trailing = ".,;:!?)]}\"'"
	trimmed := strings.TrimRight(raw, trailing)
	suffix := raw[len(trimmed):]
	u, err := url.Parse(trimmed)
	if err != nil || u.Scheme == "" || u.Host == "" {
		return "[url]" + suffix
	}
	return u.Scheme + "://" + u.Host + "/[redacted]" + suffix
}
