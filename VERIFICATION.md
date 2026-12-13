# Verification - consent "approve" button did nothing in Chrome Android

Root cause: the consent page was served with `Content-Security-Policy: ... form-action 'self'`. Chromium applies `form-action` to the redirect that answers the form POST. The server handled the POST and answered `302` to the client's callback (`http://127.0.0.1:<other port>/...`), a different origin from the page, and the browser blocked it silently (console only). Fix: the consent page (and its wrong-code re-render) allows `form-action 'self' <origin of the already validated redirect_uri>`. Error pages are unchanged.

Ruled out: a blocked server. `LocalServer` starts one thread per connection; `LocalServerConnectionTest` runs the production accept loop with idle pre-connections and a half-sent request open, and the POST is still answered with the 302. Markup is correct (`type="submit"`, `method="post"`, `action="/oauth/authorize"`).

- Browser repro (Microsoft Edge 159.0.4402.55 (Chromium), headless, CDP, `nabdphone-audit/repro/consent-csp-edge.mjs`, mock server with the same headers and markup): with `form-action 'self'` the server receives the POST, the callback receives nothing, console: `Sending form data ... violates ... "form-action 'self'". The request has been blocked.` With the origin added, the callback receives the request.
- Regression tests: 6 in `HttpRouterTest`, 3 in `LocalServerConnectionTest`. With the fix disabled, 4 of them fail.
- Gate `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: BUILD SUCCESSFUL, 104 JVM tests, 0 failures, lint 0 errors / 10 warnings (same as main).
- Not verified: Chrome on a real Android device.

---
# Verification - pairing code rejected on the consent page

Reported on a real device (main `8a5b356`): the code shown in the UI and copied with the Copy button was refused as wrong, and Arabic-Indic digits were refused too.

## Root cause

1. **Proven (JVM):** `PairingStore.generateCode()` used `"%06d".format(n)`, which follows the phone's locale. On this JDK, `String.format(Locale.forLanguageTag("ar-IQ"), "%06d", 227647)` returns U+0662 U+0662 U+0667 U+0666 U+0664 U+0667 (`٢٢٧٦٤٧`), and `ar`, `ar-SA` give the same; `fa-IR` gives U+06F2... On an Arabic phone the stored and displayed code was therefore made of Arabic-Indic digits.
2. **By code reading:** `checkPairingCode` compared the submitted text to the stored text byte for byte (`trim()` only). Any difference in digit script (a keyboard or browser converting to Latin digits, someone typing the digits they see on a Latin keyboard) or any invisible character added when pasting (direction marks, non-breaking space) made the code "wrong". Latin digits were also refused because the stored code was Arabic-Indic.
3. **Checked and ruled out by reading, not by device test:** a split between the displayed code and the verifier. Both read the same SharedPreferences key and the same Keystore alias, in one process, with no cached copy in `BridgeService`/`LocalServer` (`AndroidBridgeBackend` reads the preference on each call, `apply()` updates the in-memory preferences at once). A stale code after rotation is not supported by the code.
4. **Not reproduced:** the exact failure of a pasted code was not reproduced on a device. It is covered by the fix whichever way the paste changed the text (digit script or invisible marks).

## Fix

- `PairingCodes` is now the only owner of the code: `rotate()` (one atomic write of the Keystore-sealed value), `current()` (what the UI shows and the Copy button copies), `matches()` (what the verifier uses). It keeps no copy and reads the store on every call. The activity and the service share one instance (`AndroidPairingCodes`); writes use `commit()`.
- Codes are generated with `Locale.ROOT` (always ASCII).
- `PairingDigits.normalize` maps Arabic-Indic (U+0660-0669), Eastern Arabic/Persian (U+06F0-06F9) and full-width digits to ASCII and drops whitespace, zero-width characters, direction marks and isolates, on both the typed value and the stored one. Codes already stored with Arabic digits keep working and are displayed as ASCII from now on.
- No readable code (never generated, or Keystore could not decrypt) now returns a distinct `PairingCheck.Unavailable` with a clear message, and does not count toward the lockout. Before, it looked like a wrong code.
- Rotation failure shows a message instead of showing a code that was not stored.

## Gate (2026-12-13)

`./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` passed: 95 JVM tests across 16 suites, 0 failures (78 before); lint 0 errors, 10 warnings (11 before).

Regression tests: `PairingCodesTest` (rotate: new code passes, old fails; UI and service instances share one source with no stale copy; ASCII generation under ar-IQ, ar-SA, ar, fa-IR, ur-PK; Arabic-Indic `٢٢٧٦٤٧`, Eastern Arabic, full-width, mixed scripts; pasted whitespace and direction marks; legacy Arabic-digit stored code; wrong codes still fail; unavailable) and `HttpRouterTest` (a percent-encoded UTF-8 form POST in each script is accepted; a wrong Arabic code is refused; unavailable code gives a helpful page).

## Not verified

- On a device: the real Keystore, the real browser/keyboard behaviour that changed the pasted text, and the Copy button after the change.
- Whether the user's phone locale really produced Arabic digits in the stored code (strongly implied by the report and by the JVM result, not observed).

---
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
