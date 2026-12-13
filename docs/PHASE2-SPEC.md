# Phase 2 spec — local MCP server, pairing, read tools, status UI

Branch: phase2/local-mcp (base: a241014, improved Phase 1 adopted by owner)
Transport: Tailscale Funnel is Phase 3. This phase binds LOOPBACK ONLY.

## Deliverables
1. Foreground service `BridgeService` (specialUse type with subtype property), persistent notification
   with Pause action, starts/stops local server, survives via START_STICKY, boot receiver restarts it
   only if user enabled "start on boot" (default OFF).
2. Local HTTP server on 127.0.0.1 only (NanoHTTPD or plain ServerSocket — justify; no cleartext beyond loopback):
   - MCP Streamable HTTP endpoint POST /mcp: initialize, tools/list, tools/call (JSON-RPC 2.0).
   - Read tools only: phone_status, phone_get_tree, phone_screenshot, phone_list_apps.
     phone_get_tree/phone_screenshot MUST go through ReadPolicy (pause/guard/unknown foreground fail closed).
   - OAuth 2.1 authorization server subset: /.well-known/oauth-authorization-server,
     /oauth/register (dynamic client registration), /oauth/authorize (consent page showing requested
     scopes phone:read and pairing-code entry), /oauth/token (authorization_code + PKCE S256,
     refresh_token rotation). Access tokens short-lived, stored hashed (SHA-256) in app-private storage.
   - Scopes: phone:read only in this phase; requesting phone:control is refused with invalid_scope.
   - Revoke All: invalidates every client/token immediately. Pause: tools/call refused while paused.
3. Secrets in Android Keystore: pairing code and token-signing/encryption keys wrapped by Keystore AES-GCM;
   no secrets in plain SharedPreferences. Pairing code: 6 digits SecureRandom, rotatable, rate-limited
   consent attempts (lockout after 5 failures for 5 minutes). (The secure-window flag on the pairing UI was removed later at the owner's order.)
4. MainActivity UI (Arabic RTL, pulse identity), matching owner-requested layout:
   - Live status card: server state, loopback address, paired clients count, Pause/Resume button.
   - Pairing code card: large code, Copy, New (rotate).
   - MCP URL card: shows loopback URL now, structured to show Funnel URL in Phase 3; Copy/Share.
   - Copy setup prompt button: Arabic instructions that keep secrets out of chat
     (register manually only if needed, enter secrets only on secure page, reply «تم»).
   - Access & Protection: connected clients list + Revoke All, sensitive-guard toggle,
     control-indicator toggle (stored only; indicator itself is Phase 4).
5. Operation log: local append-only log of tool calls (tool, client id, result, timestamp; NO screen content),
   viewable in UI, capped size.
6. Unit tests (JVM): PKCE verification, token hash/expiry, scope refusal, pairing rate limit logic,
   ReadPolicy integration for tools, JSON-RPC parsing errors. No test-only auth bypass anywhere.
7. CI unchanged gate: testDebugUnitTest + lintDebug + assembleDebug; update VERIFICATION.md honestly
   (what was run, what remains unproven: device, Funnel, real MCP client).

## Hard rules
- Bind 127.0.0.1 only; INTERNET permission may be added ONLY if required for loopback server on Android
  (document why); no external network calls in this phase.
- Fail closed everywhere: unknown foreground, bad token, wrong scope, paused, revoked => refusal.
- Original code only; no DroidPod code. Commit on phase2/local-mcp, clean tree, no push.
