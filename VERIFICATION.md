# Verification - removal of the secure-window flag

Owner decision, explicit order: the screen-capture protection on the pairing UI (``FLAG_SECURE``) is removed permanently.

- Removed the only usage, in `MainActivity.onCreate`. No other activity, dialog or consent screen set it (the consent page is served over HTTP to a browser and never had it).
- **Consequence:** the 6-digit pairing code and the client list are captured by screenshots, screen recordings, casting and the recents thumbnail. **Rotate the code after sharing a screenshot** (on current main a code does not expire and is not single-use, so a photographed code stays valid until it is replaced; the Phase A hardening branch adds a 10-minute lifetime and single use).
- The flag never stopped the accessibility tree or `AccessibilityService.takeScreenshot`, so the read path is unchanged.
- Guard: `NoSecureWindowFlagTest` scans `app/src/main` for the flag and fails the build if it returns, so it cannot come back silently. Reintroducing it on purpose means changing that test and these notes in the same commit.
- Local gate (2026-12-13): `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` passed. 78 JVM tests across 15 suites (76 before, plus 2 guard tests), 0 failures; lint 0 errors, 11 warnings (unchanged); debug APK built. Not run on a device: the change only removes a window flag, and what the screenshot now shows was not checked on hardware.

---
# Verification — Phase 2 (local MCP)

Date: 2026-12-13. Branch `phase2/local-mcp`, reconciled onto `main` (`d128037`, published Phase 1).

## Local gate

`./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` — **passed** (JDK 17, Gradle 8.9, Android SDK 36).

- 76 JVM tests across 14 suites, 0 failures/errors.
- Lint: 0 errors, 11 warnings (dependency updates, API-30 screenshot attribute on minSdk 28, backup-rule advisory, package-visibility hint for `queryIntentActivities`, two hardcoded strings, two `SetTextI18n`, one unused string).
- `assembleDebug` produces `app/build/outputs/apk/debug/app-debug.apk` — a debug build, not a signed release.
- Phase 2 v1 did not compile. Fixes recorded in branch history: nested Kotlin KDoc comments in LocalServer/McpProtocol, `ByteArrayOutputStream.size()`, Keystore `BLOCK_MODE_GCM` + `ENCRYPTION_PADDING_NONE`, and `getString()` for button labels.

## Implemented (logic covered by JVM tests)

- Loopback-only `ServerSocket` on 127.0.0.1:8765; bounded parser (64 KB headers, 1 MB body), one request per connection.
- MCP JSON-RPC over `POST /mcp`: initialize/ping/tools list/tools call; notifications return 202. Bearer auth is required; the four read-only tools go through ReadPolicy (pause/guard/unknown foreground fail closed).
- OAuth subset: discovery, dynamic client registration, consent page + pairing code, authorization code + PKCE S256, token/refresh rotation with reuse detection, revocation, revoke-all. Scope is `phone:read` only.
- Security hardening in this delivery:
  - client secrets are enforced when the client was issued one (only clients registered without a secret are public);
  - redirect URIs are restricted to https or http on loopback (`127.0.0.1`, `localhost`, `::1`);
  - `Host` allowlist (DNS-rebinding guard);
  - consent/error pages send `X-Frame-Options: DENY` and CSP `frame-ancestors 'none'`;
  - the hashed OAuth store is pruned before writes (expired records, revoked access tokens, used codes), capped at 64 clients and 4 MB, and is never overwritten with an oversized blob;
  - the foreground service uses the SPECIAL_USE type only on API 34+, with the untyped overload below;
  - `POST_NOTIFICATIONS` is requested on API 33+.
- Pairing: 6-digit SecureRandom code, AES-GCM wrapped by Android Keystore, constant-time comparison, 5 failures / 5-minute lockout persisted across restarts; no secure-window flag on the activity (removed at the owner's order, see below); operation log capped at 200 entries with no screen content.

## Not verified

- Running on a device/emulator; accessibility-service and screenshot integration; real MCP client interoperability; visual/accessibility testing; OEM-specific behavior; independent adversarial review.
- The Keystore pairing path is implemented but has never executed on hardware.
- Tailscale Funnel (Phase 3) and the control indicator (Phase 4) are out of scope.
- CI is the GitHub Actions workflow on push: a compile/lint/test gate, not a device test.

## Phase 1 (published on `main`)

- 20 JVM tests, 0 failures; lint 0 errors / 5 warnings; debug APK built. Sensitive-app guard defaults ON, pause OFF; password text redacted; read policy fails closed; no INTERNET permission at that time.
- Not performed then (and still not): device/emulator runs, accessibility/screenshot integration tests, visual/accessibility testing, adversarial review.
