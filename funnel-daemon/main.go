// Command nabdfunnel is the Tailscale transport for NabdPhone. It is a small HTTPS reverse proxy
// built on tsnet: it listens on the tailnet (NABD_TS_MODE=tailnet) or through Tailscale Funnel
// (NABD_TS_MODE=funnel) and forwards to the loopback MCP server, adding a per-run secret header.
//
// Protocol with the Android supervisor:
//   - configuration comes from environment variables (see config.go);
//   - state is reported as JSON lines on stdout (see events.go): starting, auth_required, ready,
//     stopped, error;
//   - the process stops cleanly on SIGINT/SIGTERM or when stdin is closed.
package main

import (
	"context"
	"io"
	"os"
	"os/signal"
	"syscall"
)

func main() {
	em := newEmitter(os.Stdout)
	cfg, err := loadConfig(os.Getenv)
	if err != nil {
		em.failure(codeBadConfig, "invalid helper configuration")
		os.Exit(2)
	}

	configureDNS(os.Getenv)
	configurePlatform()

	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	// Closing stdin is the supervisor's polite stop request.
	go func() {
		_, _ = io.Copy(io.Discard, os.Stdin)
		cancel()
	}()

	if code := run(ctx, cfg, em); code != "" {
		os.Exit(1) // an error event was already sent; no "stopped" so it is not mistaken for a clean stop
	}
	em.stopped()
}
