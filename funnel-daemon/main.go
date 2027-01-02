// Command nabdfunnel is the Tailscale OAuth + MCP server for NabdPhone. It terminates TLS on
// tsnet (NABD_TS_MODE=tailnet or NABD_TS_MODE=funnel), serves OAuth 2.1 + discovery + MCP
// directly, and talks to the Android app over an authenticated, HMAC-sealed loopback channel.
//
// Protocol with the Android supervisor:
//   - configuration comes from environment variables (see config.go);
//   - state is reported as JSON lines on stdout (see events.go): starting, auth_required, ready,
//     stopped, error;
//   - stdin carries JSON commands (e.g. {"cmd":"revoke_all"}) and EOF is the clean stop signal.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"log"
	"os"
	"os/signal"
	"syscall"
)

type stdinCmd struct {
	Cmd string `json:"cmd"`
}

func main() {
	em := newEmitter(os.Stdout)
	cfg, err := loadConfig(os.Getenv)
	if err != nil {
		em.failure(codeBadConfig, "invalid helper configuration")
		os.Exit(2)
	}

	configureDNS(os.Getenv)
	configurePlatform()

	store := newOAuthStore(cfg.OAuthStateFile, nil)
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()

	// Closing stdin is the supervisor's polite stop request; JSON lines trigger immediate commands.
	go func() {
		scanner := bufio.NewScanner(os.Stdin)
		for scanner.Scan() {
			var cmd stdinCmd
			if json.Unmarshal(scanner.Bytes(), &cmd) == nil && cmd.Cmd == "revoke_all" {
				if err := store.RevokeAll(); err != nil {
					log.Printf("daemon_revoke_all_failed err=%v", err)
					em.failure(codeInternal, "failed to persist oauth revocation")
				}
			}
		}
		cancel()
	}()

	if code := run(ctx, cfg, em, store); code != "" {
		os.Exit(1) // an error event was already sent; no "stopped" so it is not mistaken for a clean stop
	}
	em.stopped()
}
