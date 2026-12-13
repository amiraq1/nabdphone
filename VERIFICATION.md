# Verification - Phase A security hardening

Date: 2026-12-13. Branch `phase2/security-hardening-a`, from `main` at `8a5b356`.

## Local gate

`./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` - **passed** (JDK 17, Gradle 8.9, Android SDK 36).

- 128 JVM tests across 20 suites, 0 failures/errors (was 76 / 14).
- Lint: 0 errors, 11 warnings (unchanged set: dependency updates, API-30 screenshot attribute on minSdk 28, backup-rule advisory, package-visibility hint, two hardcoded strings, two `SetTextI18n`, one unused string). The two intentional `commit()` calls are annotated `@SuppressLint("ApplySharedPref")`.
- `assembleDebug` produces a debug APK, not a signed release.

## What changed (audit finding -> fix)

| Finding | Fix | Evidence (tests) |
|---|---|---|
| F-01 chunked OOM | Size checked before any chunk data is read; size line, chunk count and trailers bounded; bad sizes -> 400, oversize -> 413; `handleClient` catches `Throwable` | HttpChunkLimitsTest, LocalServerTest |
| F-02 pairing code | 10 min TTL, burned on first success, deleted by Revoke All, UI shows state and time left, clipboard marked sensitive (API 33+) | PairingSessionTest, HttpRouterTest |
| F-03 own app | `com.amnabd.nabdphone` in `SensitiveApps`; `ReadPolicy` returns `self_app` even with the guard off | SelfAppPolicyTest |
| F-04 screenshot windows | `WindowPolicy` checks every window before and after capture | WindowPolicyTest |
| F-05 Origin/Content-Type | Origin, Sec-Fetch-Site and media-type checks, no CORS headers | HttpRouterTest |
| F-07 server state | `running` derives from the bound socket; bind failure -> Arabic error notification and service stops | LocalServerTest |
| F-15 redirect port | Explicit port must be 1..65535 | RedirectUriPortTest |
| F-18 CSP | Consent page `form-action 'self' <validated redirect origin>` | HttpRouterTest |

## Behavior changes to know about

- Browser-based MCP clients served from another origin (for example a web inspector) are now refused by the Origin check. Native clients send no Origin and are unaffected.
- `/mcp` and `/oauth/register` require `Content-Type: application/json`; `/oauth/token`, `/oauth/revoke` and `POST /oauth/authorize` require `application/x-www-form-urlencoded`. Anything else gets 415.
- An existing installation has a pairing code without an issue time. It is treated as expired; generate a new code once.
- Revoke All now also deletes the pairing code.

## Not verified

- Everything on a real device or emulator: accessibility service, `getWindows()` types and packages, screenshot, notification, foreground service start on API 34-36, Keystore wrapping, clipboard flag.
- `WindowPolicy` is fail-closed: a `TYPE_SYSTEM` window with an unreadable package is treated as an overlay. This may refuse screenshots more often than needed on some devices. The shade-open rule (`system_ui_active`) assumes SystemUI's focused window means the shade is open.
- Chrome's handling of `form-action` on the post-approval 302 (the F-18 change) was not run in a browser.
- `BridgeService` now binds on a worker thread and updates the notification on the main thread; not exercised on a device.
- Not addressed in this phase (Phase B/C): F-06, F-08 to F-14, F-16, F-17, F-19, F-20.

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
- Pairing: 6-digit SecureRandom code, AES-GCM wrapped by Android Keystore, constant-time comparison, 5 failures / 5-minute lockout persisted across restarts; `FLAG_SECURE` on the activity; operation log capped at 200 entries with no screen content.

## Not verified

- Running on a device/emulator; accessibility-service and screenshot integration; real MCP client interoperability; visual/accessibility testing; OEM-specific behavior; independent adversarial review.
- The Keystore pairing path is implemented but has never executed on hardware.
- Tailscale Funnel (Phase 3) and the control indicator (Phase 4) are out of scope.
- CI is the GitHub Actions workflow on push: a compile/lint/test gate, not a device test.

## Phase 1 (published on `main`)

- 20 JVM tests, 0 failures; lint 0 errors / 5 warnings; debug APK built. Sensitive-app guard defaults ON, pause OFF; password text redacted; read policy fails closed; no INTERNET permission at that time.
- Not performed then (and still not): device/emulator runs, accessibility/screenshot integration tests, visual/accessibility testing, adversarial review.
