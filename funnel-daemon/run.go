package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"strings"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

// run starts tsnet, waits until the node is up, then serves OAuth + discovery + MCP directly until ctx ends.
// It reports progress through em and returns an error code ("" for a clean stop).
// Error details are passed through safeDetail to redact auth keys and channel secrets before emission.
func run(ctx context.Context, cfg config, em *emitter, store *oauthStore) string {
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
		em.failure(classify(err, cfg.AuthKey != ""), safeDetail(err, cfg.AuthKey, cfg.ChannelSecret))
		return codeInternal
	}
	lc, err := srv.LocalClient()
	if err != nil {
		em.failure(codeInternal, safeDetail(err, cfg.AuthKey, cfg.ChannelSecret))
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
		em.failure(classify(err, cfg.AuthKey != ""), safeDetail(err, cfg.AuthKey, cfg.ChannelSecret))
		return codeNetwork
	}
	stopWatch()
	if st == nil || st.Self == nil || st.Self.DNSName == "" {
		em.failure(codeInternal, "tailscale status has no node name")
		return codeInternal
	}
	fqdn := strings.TrimSuffix(strings.ToLower(st.Self.DNSName), ".")

	ln, ok := listenWithRetry(ctx, cfg, srv, em)
	if !ok {
		return ""
	}
	defer ln.Close()

	bridge := newChannelClient(cfg.AppChannel, cfg.ChannelSecret, store.SyncRevokedEpoch)
	bridge.epochFn = store.RevokedEpoch
	if appSt, err := bridge.GetState(ctx); err == nil {
		store.SyncRevokedEpoch(appSt.RevokedEpoch)
	}

	dSrv := newDaemonServer(fqdn, store, bridge, time.Now)
	httpSrv := &http.Server{
		Handler:           dSrv,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	httpSrv.RegisterOnShutdown(dSrv.closeStreams)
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
		em.failure(codeNetwork, safeDetail(err, cfg.AuthKey, cfg.ChannelSecret))
		return codeNetwork
	}
}

// listenWithRetry keeps the tsnet node up while Funnel/HTTPS is not enabled in the
// admin console (or while the cert is being provisioned), so fixing the setting does
// not require tearing down and re-registering the node every few seconds.
func listenWithRetry(ctx context.Context, cfg config, srv *tsnet.Server, em *emitter) (net.Listener, bool) {
	var policy listenRetryPolicy
	for {
		var ln net.Listener
		var err error
		if cfg.Mode == "funnel" {
			ln, err = srv.ListenFunnel("tcp", ":443")
		} else {
			ln, err = srv.ListenTLS("tcp", ":443")
		}
		if err == nil {
			policy.onSuccess()
			return ln, true
		}
		if ctx.Err() != nil {
			return nil, false
		}
		code := classifyListen(err)
		detail := safeDetail(err, cfg.AuthKey, cfg.ChannelSecret)
		emit, delay := policy.onFailure(code, detail)
		if emit {
			em.failure(code, detail)
		}
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil, false
		case <-timer.C:
		}
	}
}
