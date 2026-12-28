package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

const testSecret = "0123456789abcdef0123456789abcdef0123456789"

// upstreamRecorder captures what the loopback server would have received.
type upstreamRecorder struct {
	header http.Header
	host   string
	path   string
	query  string
	body   string
}

func newUpstream(t *testing.T) (*httptest.Server, *upstreamRecorder) {
	t.Helper()
	rec := &upstreamRecorder{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		rec.header = r.Header.Clone()
		rec.host = r.Host
		rec.path = r.URL.Path
		rec.query = r.URL.RawQuery
		rec.body = string(b)
		w.Header().Set("X-Upstream", "yes")
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte("ok"))
	}))
	t.Cleanup(srv.Close)
	return srv, rec
}

func proxyFor(t *testing.T, upstream *httptest.Server) http.Handler {
	t.Helper()
	u, err := url.Parse(upstream.URL)
	if err != nil {
		t.Fatal(err)
	}
	return newProxy(u, testSecret, "phone.tail1234.ts.net.")
}

func TestProxyInjectsTrustedHeaders(t *testing.T) {
	up, rec := newUpstream(t)
	h := proxyFor(t, up)

	req := httptest.NewRequest("POST", "https://phone.tail1234.ts.net/mcp?x=1", strings.NewReader(`{"a":1}`))
	req.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)

	if w.Code != http.StatusCreated || w.Body.String() != "ok" || w.Header().Get("X-Upstream") != "yes" {
		t.Fatalf("response not passed through: %d %q", w.Code, w.Body.String())
	}
	if got := rec.header.Get("X-Nabd-Proxy-Auth"); got != testSecret {
		t.Errorf("proxy secret = %q", got)
	}
	if got := rec.header.Get("X-Forwarded-Proto"); got != "https" {
		t.Errorf("proto = %q", got)
	}
	if got := rec.header.Get("X-Forwarded-Host"); got != "phone.tail1234.ts.net" {
		t.Errorf("forwarded host = %q (trailing dot must be removed)", got)
	}
	if rec.path != "/mcp" || rec.query != "x=1" || rec.body != `{"a":1}` {
		t.Errorf("request not preserved: %s?%s %q", rec.path, rec.query, rec.body)
	}
	if rec.header.Get("Content-Type") != "application/json" {
		t.Errorf("content type lost")
	}
}

func TestProxyStripsForgedHeadersFromTheClient(t *testing.T) {
	up, rec := newUpstream(t)
	h := proxyFor(t, up)

	req := httptest.NewRequest("GET", "https://phone.tail1234.ts.net/.well-known/oauth-protected-resource", nil)
	req.Header.Set("X-Nabd-Proxy-Auth", "attacker-guess")
	req.Header.Set("X-Forwarded-Host", "evil.example")
	req.Header.Set("X-Forwarded-Proto", "http")
	req.Header.Set("X-Forwarded-For", "6.6.6.6")
	req.Header.Set("X-Forwarded-Port", "1")
	req.Header.Set("Forwarded", "for=6.6.6.6;host=evil.example;proto=http")
	req.Header.Set("X-Real-Ip", "6.6.6.6")
	req.Header.Set("True-Client-Ip", "6.6.6.6")
	h.ServeHTTP(httptest.NewRecorder(), req)

	if got := rec.header.Get("X-Nabd-Proxy-Auth"); got != testSecret {
		t.Errorf("client-supplied proxy auth survived: %q", got)
	}
	if got := rec.header.Get("X-Forwarded-Host"); got != "phone.tail1234.ts.net" {
		t.Errorf("forged forwarded host survived: %q", got)
	}
	if got := rec.header.Get("X-Forwarded-Proto"); got != "https" {
		t.Errorf("forged proto survived: %q", got)
	}
	for _, name := range []string{"Forwarded", "X-Forwarded-Port", "X-Real-Ip", "True-Client-Ip"} {
		if v := rec.header.Get(name); v != "" {
			t.Errorf("%s was forwarded: %q", name, v)
		}
	}
	// X-Forwarded-For is added by ReverseProxy only from the real peer address, never from the client.
	if v := rec.header.Get("X-Forwarded-For"); strings.Contains(v, "6.6.6.6") {
		t.Errorf("forged X-Forwarded-For survived: %q", v)
	}
}

func TestProxyRewritesHostToTheLoopbackUpstream(t *testing.T) {
	up, rec := newUpstream(t)
	h := proxyFor(t, up)
	req := httptest.NewRequest("GET", "https://phone.tail1234.ts.net/", nil)
	req.Host = "phone.tail1234.ts.net"
	h.ServeHTTP(httptest.NewRecorder(), req)
	u, _ := url.Parse(up.URL)
	if rec.host != u.Host {
		t.Errorf("upstream saw Host %q, want %q", rec.host, u.Host)
	}
}

func TestProxyHidesUpstreamFailureDetails(t *testing.T) {
	up, _ := newUpstream(t)
	u, _ := url.Parse(up.URL)
	up.Close() // nothing is listening any more
	h := newProxy(u, testSecret, "phone.tail1234.ts.net")

	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", "https://phone.tail1234.ts.net/mcp", nil))

	if w.Code != http.StatusBadGateway {
		t.Fatalf("status = %d", w.Code)
	}
	body := w.Body.String()
	if strings.Contains(body, u.Host) || strings.Contains(body, "connect") || strings.Contains(body, testSecret) {
		t.Errorf("error body leaks details: %q", body)
	}
}

func TestProxyAppendsUpstreamTimingOnlyWhenAppSentIt(t *testing.T) {
	// App sent timing (authenticated): proxy appends its upstream duration.
	timed := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Server-Timing", "queue;dur=0, parse;dur=1, route;dur=2, total;dur=3")
		_, _ = w.Write([]byte("ok"))
	}))
	t.Cleanup(timed.Close)
	w := httptest.NewRecorder()
	proxyFor(t, timed).ServeHTTP(w, httptest.NewRequest("GET", "https://phone.tail1234.ts.net/", nil))
	got := w.Header().Get("Server-Timing")
	if !strings.HasPrefix(got, "queue;dur=0") || !strings.Contains(got, ", upstream;dur=") {
		t.Errorf("Server-Timing = %q, want app split plus upstream;dur=<ms>", got)
	}

	// App sent none (unauthenticated, public Funnel): proxy must not create it.
	up, _ := newUpstream(t)
	w2 := httptest.NewRecorder()
	proxyFor(t, up).ServeHTTP(w2, httptest.NewRequest("GET", "https://phone.tail1234.ts.net/", nil))
	if got := w2.Header().Get("Server-Timing"); got != "" {
		t.Errorf("Server-Timing = %q, want absent for unauthenticated response", got)
	}
}
