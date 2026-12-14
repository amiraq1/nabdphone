# Phase 3: remote access through Tailscale

Branch `phase3/tailscale-funnel`. Built on top of the Phase A hardening branch (`phase2/security-hardening-a`).

## Goals

1. Let a remote MCP client (for example the Muse agent) reach the phone's read-only MCP server over HTTPS, through the user's own Tailscale network (tailnet) or through Tailscale Funnel.
2. Close the Internet-facing gaps from the audit before any outside connection is possible: open registration (F-06), unbounded threads and slow clients (F-08), per-request JSON parsing, and spoofable forwarding headers.
3. Default to the smallest surface: `LOCAL_ONLY` mode and a closed pairing window.

## Architecture

```
MCP client (Muse)
   |  HTTPS (Tailscale Funnel or tailnet only)
   v
libnabdfunnel.so  (Go, tsnet reverse proxy; runs as a child process of BridgeService)
   |  HTTP on loopback + X-Nabd-Proxy-Auth + X-Forwarded-Host/Proto
   v
LocalServer 127.0.0.1:8765  ->  HttpRouter  ->  OAuth store / MCP / read tools
```

- `funnel-daemon/` is original code using only `tailscale.com/tsnet` and the Go standard library. It does TLS termination through tsnet, forwards to `NABD_UPSTREAM` (must be `127.0.0.1:<port>`), strips every client-supplied forwarding header (`X-Nabd-Proxy-Auth`, `Forwarded`, `X-Forwarded-*`, `X-Real-Ip`, `True-Client-Ip`), then sets its own.
- `TunnelSupervisor` (Kotlin) starts and stops the helper, restarts it with exponential backoff (2 s doubling to 60 s, reset after 2 min of healthy running), never restarts after a fatal error (`bad_config`, `auth_failed`, `binary_missing`, `mode_mismatch`), and closes the helper's stdin to stop it.
- `TunnelStateMachine` (pure Kotlin) parses the helper's JSON lines and re-validates every value it uses: the name must match `*.ts.net`, the login URL must be `https` on `tailscale.com`, unknown error codes become `internal`.

### Modes

| Mode | Helper listener | Reachable from |
|---|---|---|
| `LOCAL_ONLY` (default) | none, helper not started | this phone only |
| `TAILNET` | `ListenTLS(":443")` | devices on the user's tailnet |
| `FUNNEL` | `ListenFunnel(":443")` | the public Internet |

The helper is started only when the bridge service is running, the local server is bound, the app is not paused and the mode is not `LOCAL_ONLY`. Pause, a mode change back to local, and stopping the bridge all stop it at once.

### Pairing window (closes F-06 at the root)

`PairingWindowController` (deadline in SharedPreferences, committed synchronously). Closed by default. The user opens it with "فتح نافذة الاقتران (10 دقائق)", which also generates a fresh pairing code. It closes on expiry, after the first successful pairing, on Pause, on Revoke All and by hand.

While closed, `POST /oauth/register` and `GET/POST /oauth/authorize` return `403 {"error":"pairing_closed"}`. These keep working for already paired clients: `/mcp`, `/oauth/token` (including `refresh_token`), `/oauth/revoke`, `/.well-known/*`.

Also: registrations that never complete one authorization-code exchange are deleted after 15 minutes, and `/oauth/register` allows 5 requests per minute (`429` with `Retry-After`).

### Trust boundary between the helper and the router

- `BridgeService` start generates 32 random bytes (`ProxySecret`), kept in memory only, passed to the helper through its environment, never persisted or logged. A new one is generated on every helper start.
- `HttpRouter` treats a request as proxied if it carries `X-Nabd-Proxy-Auth`, `Forwarded`, `X-Real-IP` or any `X-Forwarded-*`. It then requires a matching secret (SHA-256 of both values compared with `MessageDigest.isEqual`), a ready tunnel, `X-Forwarded-Host` equal to the verified `*.ts.net` name and `X-Forwarded-Proto: https`. Anything else gets `403`. A local app therefore cannot spoof the public name.
- For a trusted request: `issuer`, `authorization_endpoint`, `token_endpoint`, `registration_endpoint`, `revocation_endpoint`, `resource` and `resource_metadata` use `https://<fqdn>`; the only accepted `Origin` is `https://<fqdn>`; the loopback `Host` check is replaced by the forwarded-host check. A direct local request keeps the loopback names and loopback origins.
- `401` from `/mcp` carries `WWW-Authenticate: Bearer realm="nabdphone", resource_metadata="<base>/.well-known/oauth-protected-resource"` (MCP 2025-06-18, RFC 9728). A bad token adds `error="invalid_token"`. `initialize` negotiates `2025-06-18`, and the server instructions tell the model to treat screen content as untrusted.

### Resource limits

- `LocalServer`: 8 worker threads and a queue of 16; when both are full the connection gets `503` with `Retry-After: 1`. One overall 10 s deadline for receiving a request (per-read timeouts cannot stop one byte per second). Connections are closed after 60 s whatever happens, which also frees workers stuck on a client that never reads.
- `CachedOAuthStore`: one process-wide instance, JSON parsed once, all operations under one lock, each mutation written with `commit()` (the framework writes a temp file and renames it). If a write fails, the cache is dropped, so disk stays the source of truth and an unsaved rotation or token simply stops working.

### Storage and secrets

- Tailscale state lives in `filesDir/tsnet-state` (excluded from backup by `allowBackup=false` and `data_extraction_rules.xml`).
- Interactive login is the default: the helper emits `auth_required` with the URL and the app shows a button. An optional auth key is wrapped by the Android Keystore (`TunnelSecretStore`, same AES-GCM scheme as the pairing code), never written in plain text and never printed. The helper's events contain only a fixed set of fields.
- `extractNativeLibs="true"` is set so Android unpacks `libnabdfunnel.so` into the native library directory, the only app-owned location from which a binary may be executed on current Android versions.

## Threat model for Internet exposure

| Threat | Control |
|---|---|
| Anyone on the Internet registers clients or reaches the consent page | Pairing window closed by default; 5 registrations/min; unfinished registrations deleted after 15 min; 6-digit code valid 10 min, single use, 5 tries per 5 min lock |
| Guessing the pairing code | Only possible during an open window; the code burns on first success; lockout; Funnel adds Tailscale's TLS and abuse handling in front |
| Stolen access token | 1 hour access tokens, rotating refresh tokens with reuse detection, Revoke All, Pause |
| Forged `X-Forwarded-*` from a local app | Per-run secret, constant-time compare, rejection of all proxy headers without it |
| Browser-based attack | `Origin` must equal the public https name (or loopback when local); `Sec-Fetch-Site: cross-site` refused on state-changing paths; strict content types; no CORS headers |
| Resource exhaustion | Bounded pool and queue, total request deadline, body and chunk limits, 60 s connection cap |
| Indirect prompt injection from screen content | Unchanged from earlier phases: sensitive-app guard, own-app block, window policy for screenshots; server instructions warn the model |
| Compromised Tailscale account or tailnet ACLs | Out of scope for the app; use tailnet ACLs, keep Funnel off unless needed |

Residual risk: with Funnel the MCP server is reachable by anyone on the Internet once a client holds a valid token, and the data is a live view of the screen. Prefer `TAILNET`. Read tools only; there are no control actions in this phase.

## Connecting Muse (or any MCP client) step by step

1. Install the build that includes `libnabdfunnel.so` (see `scripts/build-tsfunnel.sh`).
2. In NabdPhone: enable the accessibility service, start the bridge.
3. In "الوصول عن بُعد (Tailscale)": choose `شبكة Tailnet الخاصة` (recommended) or `إنترنت عام (Funnel)`. Set a device name (`a-z`, `0-9`, `-`). Funnel also needs HTTPS and Funnel enabled for the node in the Tailscale admin console.
4. Press "تسجيل الدخول إلى Tailscale" when it appears, finish login in the browser. The status becomes "النفق جاهز" and shows `https://<name>.<tailnet>.ts.net/mcp`.
5. Press "فتح نافذة الاقتران (10 دقائق)". The pairing code appears with the time left.
6. In Muse, add a remote MCP server with the URL above. Muse reads `WWW-Authenticate`, fetches `/.well-known/oauth-protected-resource`, registers itself (works only inside the window), and opens the consent page in a browser.
7. On the consent page enter the pairing code from the phone and approve. The window closes by itself. Muse now holds a token pair.
8. Test with `phone_status`, then `phone_get_tree`.
9. Pause stops the tunnel and refuses reads at once. "إلغاء كل الأجهزة" (Revoke All) deletes every client and token and invalidates the pairing code.

Redirect URIs must be `https` or loopback `http`; a client that uses a custom scheme (`app://`) is not accepted by this server.

## Out of scope

Control actions (phase 4), release signing (phase 5), per-client scopes, mutual TLS, and any tailnet ACL management.
