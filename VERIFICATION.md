# Verification — Phase 2 (local MCP)

Phase 2 implemented per docs/PHASE2-SPEC.md on branch phase2/local-mcp.

**NOT BUILT in this environment** (no JDK 17 / Android SDK available locally; `./gradlew` not run per task constraints).
CI is the compile gate: `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
Until CI passes, all Phase 2 code is UNVERIFIED — including whether it compiles and whether the new UI resolves (layout IDs, string refs, material styles).

Implemented (logic + JVM tests; UI wired in MainActivity + activity_main.xml, Arabic RTL, FLAG_SECURE on window):
- PKCE S256 verification (Pkce.kt + PkceTest), token SHA-256 hashing (TokenHash),
  token expiry (TokenExpiry), scope refusal incl. phone:control -> invalid_scope (Scope),
  pairing rate limiter lockout 5 failures / 5 min (PairingRateLimiter),
  JSON-RPC 2.0 parse/error shapes (JsonRpc), ReadPolicy integration for
  phone_get_tree/phone_screenshot fail-closed (ToolsDispatcher).
- BridgeService foreground service (specialUse, START_STICKY, Pause action),
  loopback-only ServerSocket stub on 127.0.0.1:8765, BootReceiver gated on
  user opt-in (default OFF), Keystore-wrapped pairing code, capped operation log
  (no screen content).
- MainActivity UI:
  - bridge status card: running/stopped, loopback MCP URL (127.0.0.1:8765/mcp),
    paired clients count, start/stop, Pause/Resume, start-on-boot toggle.
  - pairing code card: show/copy/rotate (Keystore-wrapped code; never plaintext in prefs).
  - MCP URL card: Copy / Share of http://127.0.0.1:8765/mcp.
  - Copy setup prompt: Arabic instructions that keep secrets out of chat
    (register manually only if needed, enter secrets only on the secure phone
    consent page, reply «تم»).
  - Access & Protection: sensitive-guard toggle, pause toggle, connected clients
    list + Revoke All dialog (PersistentOAuthStore.revokeAll() invalidates every
    client/token immediately), control-indicator toggle (stored only; the
    indicator itself is Phase 4).
  - Operation log view (tool/client/result/timestamp only, capped).

**Unproven / remaining:**
- CI build/lint/test results pending (gradle not run locally; no instrumented UI test).
- Running on a device/emulator, real MCP client interop, Tailscale Funnel (Phase 3),
  control indicator (Phase 4).
- Full MCP Streamable HTTP handlers (initialize/tools/list/tools/call) — server is a stub.
- OAuth 2.1 subset endpoints (discovery, DCR, authorize consent, token+PKCE, refresh rotation) — not implemented end-to-end.

---

# Verification — Phase 1 improved

Date: 2026-12-13. Built with JDK 17, Gradle 8.9 and Android SDK 36.

- `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: **passed**. 20 JVM tests, 0 failures or errors. Lint: 0 errors, 5 warnings (API 30 screenshot attribute on API 28–29, newer dependencies available, and a legacy backup-rule advisory). Kotlin reports deprecated `AccessibilityNodeInfo.recycle` calls, retained for older Android releases.
- The merged debug manifest has no `android.permission.INTERNET`; backup is disabled and Android 12+ extraction rules exclude app data from cloud backup and device transfer. AndroidX adds an app-specific signature-protected dynamic-receiver permission. (Note: `android.permission.INTERNET` was added in Phase 2, justified in the manifest comments, for the loopback-only 127.0.0.1:8765 server.)
- The debug APK's signature was verified; it is a development build, not a release build signed with the owner's key.
- **Not performed:** running on an Android device/emulator, accessibility-service and screenshot integration tests, visual/accessibility testing, adversarial security review, and verification on OEM-specific Android versions. The sensitive-app list is incomplete; screenshots may include sensitive content. Read the limitations in README before testing.
- No remote push or publishing was performed.
