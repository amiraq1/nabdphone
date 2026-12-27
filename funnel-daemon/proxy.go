package main

import (
	"context"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strconv"
	"strings"
	"time"
)

type timingKey struct{}

// Headers a client could use to impersonate the proxy or lie about the origin of a request.
// They are removed from every inbound request before the trusted ones are added.
var untrustedHeaders = []string{
	"X-Nabd-Proxy-Auth",
	"Forwarded",
	"X-Forwarded-For",
	"X-Forwarded-Host",
	"X-Forwarded-Proto",
	"X-Forwarded-Port",
	"X-Forwarded-Server",
	"X-Real-Ip",
	"True-Client-Ip",
	"X-Original-Host",
}

// newProxy forwards HTTPS requests that arrived through Tailscale to the loopback server.
// fqdn is the verified MagicDNS name of this node; it is what the router accepts as X-Forwarded-Host.
func newProxy(upstream *url.URL, secret, fqdn string) http.Handler {
	fqdn = strings.ToLower(strings.TrimSuffix(fqdn, "."))
	rp := &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(upstream)
			for _, h := range untrustedHeaders {
				r.Out.Header.Del(h)
			}
			// Loopback Host: the upstream's own Host allow-list stays satisfied.
			r.Out.Host = upstream.Host
			r.Out.Header.Set("X-Nabd-Proxy-Auth", secret)
			r.Out.Header.Set("X-Forwarded-Proto", "https")
			r.Out.Header.Set("X-Forwarded-Host", fqdn)
		},
		// Latency diagnosis: how long the loopback upstream took, appended to the
		// upstream's own Server-Timing (parse/route) so one header splits proxy vs app.
		ModifyResponse: func(resp *http.Response) error {
			// Only extend timing the app already chose to send (authenticated
			// requests). Never create the header for unauthenticated responses:
			// Funnel is public and timing is not for everyone.
			if existing := resp.Header.Get("Server-Timing"); existing != "" {
				if start, ok := resp.Request.Context().Value(timingKey{}).(time.Time); ok {
					dur := strconv.FormatInt(time.Since(start).Milliseconds(), 10)
					resp.Header.Set("Server-Timing", existing+", upstream;dur="+dur)
				}
			}
			return nil
		},
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) {
			// No upstream address or error text is sent back to the internet.
			http.Error(w, "bad gateway", http.StatusBadGateway)
		},
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ctx := context.WithValue(r.Context(), timingKey{}, time.Now())
		rp.ServeHTTP(w, r.WithContext(ctx))
	})
}
