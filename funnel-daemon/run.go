package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

// run starts tsnet, waits until the node is up, then serves the proxy until ctx ends.
// It reports progress through em and returns an error code ("" for a clean stop).
// Error text from tsnet is never forwarded: it could contain keys or URLs.
func run(ctx context.Context, cfg config, em *emitter) string {
	em.starting()

	srv := &tsnet.Server{
		Hostname: cfg.Hostname,
		Dir:      cfg.StateDir,
		AuthKey:  cfg.AuthKey,
		Logf:     func(string, ...any) {},
		UserLogf: func(string, ...any) {},
	}
	defer srv.Close()

	if err := srv.Start(); err != nil {
		em.failure(classify(err, cfg.AuthKey != ""))
		return codeInternal
	}
	lc, err := srv.LocalClient()
	if err != nil {
		em.failure(codeInternal)
		return codeInternal
	}

	// Interactive login: report the browser URL once per distinct value.
	watchCtx, stopWatch := context.WithCancel(ctx)
	defer stopWatch()
	go func() {
		w, err := lc.WatchIPNBus(watchCtx, ipn.NotifyInitialState)
		if err != nil {
			return
		}
		defer w.Close()
		last := ""
		for {
			n, err := w.Next()
			if err != nil {
				return
			}
			if n.BrowseToURL != nil && *n.BrowseToURL != last {
				last = *n.BrowseToURL
				em.authRequired(last)
			}
		}
	}()

	st, err := srv.Up(ctx)
	if err != nil {
		if ctx.Err() != nil {
			return "" // asked to stop while logging in
		}
		em.failure(classify(err, cfg.AuthKey != ""))
		return codeNetwork
	}
	stopWatch()
	if st == nil || st.Self == nil || st.Self.DNSName == "" {
		em.failure(codeInternal)
		return codeInternal
	}
	fqdn := strings.TrimSuffix(strings.ToLower(st.Self.DNSName), ".")

	var ln net.Listener
	switch cfg.Mode {
	case "funnel":
		ln, err = srv.ListenFunnel("tcp", ":443")
	default:
		ln, err = srv.ListenTLS("tcp", ":443")
	}
	if err != nil {
		em.failure(codeListenFailed)
		return codeListenFailed
	}
	defer ln.Close()

	upstream, err := url.Parse("http://" + cfg.Upstream)
	if err != nil {
		em.failure(codeBadConfig)
		return codeBadConfig
	}
	httpSrv := &http.Server{
		Handler:           newProxy(upstream, cfg.Secret, fqdn),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	serveErr := make(chan error, 1)
	go func() { serveErr <- httpSrv.Serve(ln) }()

	em.ready(fqdn, cfg.Mode)

	select {
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(shutdownCtx)
		return ""
	case err := <-serveErr:
		if errors.Is(err, http.ErrServerClosed) {
			return ""
		}
		em.failure(codeNetwork)
		return codeNetwork
	}
}

// classify maps a tsnet error to a coarse code without exposing its text.
func classify(err error, hadAuthKey bool) string {
	msg := strings.ToLower(err.Error())
	if hadAuthKey && (strings.Contains(msg, "auth key") || strings.Contains(msg, "authkey") ||
		strings.Contains(msg, "unauthorized") || strings.Contains(msg, "invalid key")) {
		return codeAuthFailed
	}
	return codeNetwork
}
