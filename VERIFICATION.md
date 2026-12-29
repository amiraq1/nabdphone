# Verification - Remove stop-on-touch (`refactor/remove-touch-stop`)

- Removed the immediate stop-on-real-touch path entirely: `TouchWatchOverlay`, `SyntheticTouchTracker`,
  `TouchStopGuard`, the `user_touch` / `touch_monitor_unavailable` refusals, and the
  `TouchWatchOverlay.WINDOW_TITLE` overlay exemption. Touching the screen no longer halts a control
  session or refuses subsequent commands.
- Explicit stops are unchanged and independent of any touch overlay: notification "Stop Control"
  action and Quick Settings Tile (`TimedControlGate.stopControl`, PR #53), in-app stop buttons,
  screen lock (`disableForScreenLock`), timer expiry, pause, and revoke-all (`forceDisable`).
  Each bumps `ControlStopEpoch`, cancels the active gesture wait (`cancelActiveGesture()`), and
  in-flight requests refuse with `control_stopped` even if control is re-enabled immediately.
- Allowlist / sensitive-app guard, timed control, and `self_app` refusal are untouched.
- JVM tests: `TouchStopGuardTest` removed; stop-epoch behaviour is covered by
  `ControlStopEpochTest`, `StopControlTest`, and `TimedControlTest`; overlay policy by
  `WindowPolicyTest.ownIndicatorOverlayAllowedOnlyWhenExplicitlyAllowed`.
- Not yet verified on a real device for this change: that touching the screen during/between
  control commands no longer stops the session, and that notification/QS-tile stop still halts
  an in-flight command immediately. Owner to verify on device before merge. (Notification/QS-tile
  stop itself was device-verified in PR #53, before this removal.)
- Historical sections below describe earlier builds that still had stop-on-touch; they are kept
  as a record and do not describe current behaviour.

# Verification - Stop Control Notification Action & Quick Settings Tile (`feat/stop-tile-and-notification`)

Date: 2026-12-27. Device: `23078PND5G` (Android 16, API 36, ADB `CEBIIVXCPB8T5HPZ`) via `adb forward tcp:8765 tcp:8765`. Nothing was merged.

## Verified on real device

- **Persistent notification `إيقاف التحكم` (`BridgeService.ACTION_STOP_CONTROL`)**:
  - Uses `VISIBILITY_PRIVATE` + `setPublicVersion` so the lock screen only shows the title (`جسر نبض فون`) and `إيقاف التحكم` action (no hostnames, IPs, URLs, pairing codes, or app names).
  - After `phone_scroll` (`ok: true`) and opening the notification shade via `adb shell cmd statusbar expand-notifications` (`control_enabled: true`, `control_mode: timed`), tapping `إيقاف التحكم` immediately set `control_enabled=false`, `control_mode=off`, kept `paused=false` and `bridge_running=true`.
  - When pulling down the notification shade manually during an active `phone_scroll` loop, `stop_source=user_touch deviceId=5` arrived first (on the shade-pull touch) and halted the session at `NOTIF_SCROLL_17` with `user_touch`.
- **Quick Settings Tile `إيقاف التحكم` (`StopControlTileService`)**:
  - After `phone_scroll` (`ok: true`) and opening Quick Settings via `adb shell cmd statusbar expand-settings` (`control_enabled: true`, `control_mode: timed`), tapping the `إيقاف التحكم` tile immediately set `control_enabled=false`, `control_mode=off`, kept `paused=false` and `bridge_running=true`.
- **Lock screen**:
  - Tapping `إيقاف التحكم` in the notification and the `إيقاف التحكم` Quick Settings Tile on the lock screen did not enable or resume control (`control_enabled=false`, `control_mode=off`, `paused=false`, `bridge_running=true`), and `phone_scroll` remained refused with `screen_locked`.

## Not proven on this device

- `adb shell cmd statusbar click-tile` (even after `add-tile`) did not trigger `TileService.onClick()` on Xiaomi MIUI Control Center, so no-touch `click-tile` isolation was not proven on this device.

## Refusal code after button stop

- When `TimedControlGate.stopControl` runs without a prior `user_touch`, `control_enabled` becomes `false` (`touchGuard.isHalted()` remains `false`), so subsequent control calls refuse with `control_disabled` (verified in `StopControlTest`). When the user physically taps the screen to pull the shade/tap the button, `TouchWatchOverlay` also fires `user_touch`.

## JVM tests

- `./gradlew.bat --no-daemon :app:testDebugUnitTest`: passed (`StopControlTest.tileStateReflectsControlActiveOnlyAndActionsAreDistinct`, `StopControlTest.stopDuringInFlightWaitCancelsImmediatelyAndNeverResumesControl`).

---
# Verification - Final `main` (`7c988f9`) Real-Device Run

Date: 2026-12-27. Device: `23078PND5G` (Android 16, API 36, ADB `CEBIIVXCPB8T5HPZ`) via `adb forward tcp:8765 tcp:8765`.
Built & installed `main` (`7c988f9`, Merge PR #51) via `installDebug` without wiping data.

## Verified on real device (`main` `7c988f9`)

1. **Touch during scrolling (5/5 attempts, control re-enabled each time)**:
   - Attempt 1: stopped at `A1_SCROLL_13` with `user_touch`, `control_enabled=false`.
   - Attempt 2: stopped at `A2_SCROLL_6` with `user_touch`, `control_enabled=false`.
   - Attempt 3: stopped at `A3_SCROLL_15` with `user_touch`, `control_enabled=false`.
   - Attempt 4: stopped at `A4_SCROLL_5` with `user_touch`, `control_enabled=false`.
   - Attempt 5: stopped at `A5_SCROLL_6` with `user_touch`, `control_enabled=false`.
2. **Touch between two commands**:
   - `phone_status` became `"control_enabled": false`, `"control_mode": "off"`.
   - Next `phone_scroll` refused with `{"refused":true,"code":"user_touch","reason":"user_touch","retryable":false,"user_action":"ask_user_to_resume_after_touch"}` (`isError: true`).
3. **Screen lock (`phone_status`: `"foreground_state":"locked"`, `"foreground_package":"com.android.systemui"`, `"control_enabled":false`)**:
   - `phone_get_notifications`: refused with `screen_locked` (`isError: true`).
   - `phone_get_tree` (`mode="full"`): refused with `screen_locked` (`isError: true`).
   - `phone_get_tree` (`mode="interactive"`): refused with `screen_locked` (`isError: true`).
   - `phone_screenshot`: refused with `screen_locked` (`isError: true`).
   - `phone_scroll`: refused with `screen_locked` (`isError: true`).
4. **10 consecutive `phone_scroll` commands without touch**:
   - `9/10` succeeded (`ok: true`); `SCROLL_4` returned retryable `window_changed`; `0` false `user_touch` stops; `phone_status` remained `"control_enabled": true`, `"control_mode": "timed"`.

---
# Verification - Synthetic Touch `deviceId = -1` Fix (`fix/synthetic-touch-device-id`)

Date: 2026-12-27. Device: `23078PND5G` (Android 16, API 36, ADB `CEBIIVXCPB8T5HPZ`) via `adb forward tcp:8765 tcp:8765`. Nothing was merged.

## Real-device diagnosis & verification

- **Real touch `deviceId` on `23078PND5G`**: Logged `ACTION_OUTSIDE deviceId=5` (neither `0` nor `-1`) before applying the fix; temporary log removed afterwards.
- **10 consecutive `phone_scroll` without touch**: `10/10` succeeded (`ok: true`, `0` false `user_touch` stops; also verified `35/35` and `60/60` in follow-up scroll loops with `0` false `user_touch` stops).
- **10 consecutive coordinate `phone_click` without touch** (`x: 0.5, y: 0.12, layout_direction: "rtl"`): `10/10` succeeded (`target: "coordinates"`, `ok: true`, `0` false stops); `phone_status` remained `"control_enabled": true`, `"control_mode": "timed"`.
- **Touch between commands**: `phone_status` became `"control_enabled": false`, `"control_mode": "off"`, and the next `phone_scroll` refused with `{"refused":true,"code":"user_touch","reason":"user_touch","retryable":false,"user_action":"ask_user_to_resume_after_touch"}`.
- **Touch during scrolling**: Stopped on user touch at `TOUCH_DURING_15` with `user_touch`, and `phone_status` became `"control_enabled": false`, `"control_mode": "off"`.

## JVM tests

- `./gradlew.bat --no-daemon :app:testDebugUnitTest`: passed (`TouchStopGuardTest.syntheticDeviceIdMinusOneIgnoredOnceDuringGestureAndHaltsOutsideOrOnSecondEvent`).

---
# Verification - Screen Lock Read Refusal (`fix/screen-lock-read-refusal`)

Date: 2026-12-27. Device: `23078PND5G` (Android 16, API 36, ADB `CEBIIVXCPB8T5HPZ`) via `adb forward tcp:8765 tcp:8765`. Nothing was merged.

## Verified on real device

- **Screen lock (`phone_status`)**: `"foreground_state":"locked"`, `"foreground_package":"com.android.systemui"`, `"control_enabled":false`.
- **`phone_get_notifications` (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_reply_notification` (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_preview_command` (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_get_tree` (`mode="full"`) (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_get_tree` (`mode="interactive"`) (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_screenshot` (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_scroll` (locked)**: Refused with `{"refused":true,"code":"screen_locked","reason":"screen_locked","retryable":false,"user_action":"ask_user_to_unlock_screen"}` (`isError: true`).
- **`phone_get_notifications` (after unlock)**: Succeeded (`isError: false`, `14,650` chars).
- **`phone_wait` (500 ms, unlocked)**: Succeeded (`{"ms":500,"ok":true,"tool":"phone_wait"}`), `control_enabled` remained `true`.

## JVM tests

- `./gradlew.bat --no-daemon :app:testDebugUnitTest`: passed (`ReadPolicyTest.screenLockedRefusesReadsEvenWhenPackageUnknownOrAllowed`, `NotificationFilterTest.notificationReadAndReplyAreRefusedWhenScreenLocked`).

## Known issue (inherited from `main` `cc46dcd`)

- **`phone_scroll` false `user_touch` (`deviceId=-1`)**: On `23078PND5G`, `phone_scroll` triggered a false `user_touch` (`1/1` on diagnostic run) because `TouchWatchOverlay` received `ACTION_OUTSIDE` with `deviceId=-1` (`KeyCharacterMap.VIRTUAL_KEYBOARD`) during `dispatchGesture`, while `SyntheticTouchTracker` (merged from `main` PR #49) only ignores `deviceId == 0`. To be fixed in a separate PR.
- Touch-between-commands using `phone_scroll` was blocked by this `deviceId=-1` issue on this run (though touch-between-commands and touch-during-`phone_wait` were verified on PR #49).

---
# Verification - Phase 0 Real-Device Check (main + TouchWatchOverlay fix)

Date: 2026-12-27. Device: `23078PND5G` (Android 16, API 36, ADB `CEBIIVXCPB8T5HPZ`) via `adb forward tcp:8765 tcp:8765`.

## Verified on real device

- **OAuth 2.1 + PKCE (`http://127.0.0.1:8765`)**: Dynamic client registration (`/oauth/register`), browser consent + pairing code, authorization code exchange (`/oauth/token`, `scope=phone:read phone:control`).
- **MCP `initialize` & `phone_status`**: Negotiated `2025-06-18`; `phone_status` returned live state (`paused: false`, `guard_on: true`, `accessibility_enabled: true`, `bridge_running: true`).
- **`phone_global_action` (`action: "home"`)**: Executed on device (`isError: false`, `{"action":"home","ok":true,"tool":"phone_global_action"}`). Also verified fail-closed refusals on device for `funnel_control_disabled` (while `NetMode.FUNNEL` was active with `allow_control_in_funnel=false`) and `self_app` (while NabdPhone was in foreground).
- **`phone_get_tree`**: Returned full live accessibility tree (`isError: false`, 9,613 chars).
- **`phone_screenshot`**: Returned live JPEG image content (`isError: false`, `type: "image"`, `mimeType: "image/jpeg"`, 258,840 base64 chars). During Phase 0 testing, `TouchWatchOverlay` (0x0 `TYPE_ACCESSIBILITY_OVERLAY`) had `root == null` so `WindowPolicy` saw `TYPE_ACCESSIBILITY_OVERLAY:?` and refused screenshots; fixed by setting `TouchWatchOverlay.WINDOW_TITLE` on `LayoutParams.title` and matching it in `TouchWatchOverlay.resolveWindowPackage()` only when `type == TYPE_ACCESSIBILITY_OVERLAY`, `isAttached == true`, and bounds are `<= 4x4 px`.
- **`force-stop` reset**: Verified on device in both 15-minute timed mode and manual mode that `control_enabled` returns disabled after `force-stop`.
- **Phase 1 `phone_status` & structured errors**: Verified on device (`foreground_state`, `foreground_package`, `control_enabled`, `control_mode`, `control_remaining_ms`, `net_mode`, `allow_control_in_funnel`; and structured `code`, `reason`, `retryable`, `user_action` on refusals).
- **Session allowlist & `revokeAll` end-to-end**: Verified on device: empty `controlAllowlist` refuses `phone_scroll` and `phone_open_app` with `app_not_allowlisted`; adding `com.android.settings` allows `phone_scroll`; holding `revokeAll` immediately returns `401` on existing token, sets `control_enabled=false`, and clears `control_allowlist_packages` & `reply_allowlist_packages`.
- **Banking/sensitive app priority over allowlist**: Verified on device with `mobi.foo.zaincash` (first screen only, no login) added to `controlAllowlist`: both `phone_get_tree` and `phone_scroll` still refused with `sensitive_app_blocked`.
- **Screen lock (`screen_locked`)**: Verified on device after `KEYCODE_POWER`: `phone_scroll` refused with `screen_locked` and ended active control.
- **Go (`funnel-daemon/`)**: `go vet ./...` clean; `go test -v -timeout 60s ./...` passed (21 tests).

## Not yet verified on real device (JVM-tested only)

- Password field redaction & `password_field_refused` on a live password screen, immediate stop on real user touch (`user_touch` via `TouchWatchOverlay` — `PhoneAccessibilityService` entered `Crashed services` on MIUI after process restart), and `phone_reply_notification` (`reply_not_allowlisted` — `NotificationBridgeService` was not enabled in system Notification Access).

---
# Verification - phase 4 (phase4/control-and-commands, from phase3/tailscale-funnel 0a1f629)

Design and tables: `docs/PHASE4-SPEC.md`. Nothing was pushed.

Gate `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: BUILD SUCCESSFUL, 364 JVM tests, 0 failures (116 new), lint 0 errors / 10 warnings. `app-debug.apk` contains `assets/maps/android_settings.json` and `libnabdfunnel.so`. No new dependencies.

Covered by JVM tests: ControlPolicy order and refusals (paused, disabled, scope, self app even with guard off, sensitive, overlays, own indicator only), SafeUrlPolicy, ApprovalQueue (60 s timeout, approve/deny, flood, cancel on pause/revoke), the seven control tools on a fake driver (ambiguous_match, layout direction, password/OTP refusal, global action allow-list, wait bounds, approval and re-check), map parser (version mismatch, ACT approval cannot be disabled), executor (ambiguity, coordinate fallback only with matching direction, stop on expected_screen, policy before each step, bundled Settings map on a fake tree), notification filter and redaction, and the phone:read / phone:control split on the consent page and at tool call.

Changes outside the new files that you may want to review: `phone:control` is now an accepted scope (registration, authorize, token); a client can only get scopes it registered for; `scopes_supported` lists it; `tools/list` hides control tools from read-only tokens; `phone_get_tree` nodes carry `node_id`; the server's hard connection cap went from 60 s to 150 s so a 60 s approval wait is not cut off; `WindowPolicy.refusal` has two optional flags (`allowOwnIndicator`, `allowIme`) used only by control.

Not verified on a device (JVM only): gesture and `ACTION_CLICK` actions, the indicator overlay (and whether the overlay root exposes this app's package; if not, control is refused while the indicator is on), approval notification buttons and the dialog, `RemoteInput` replies, the notification listener, `getLaunchIntentForPackage` and `<queries>`, and `android_settings.json` (anchors, aliases and version codes are from general knowledge of AOSP Settings, not checked). Notification and OTP redaction is heuristic.

---# Verification - six hardening items on top of main e7e6922 (phase3/tailscale-funnel)

Branch merged with `main` e7e6922 (PR #5). Conflicts: `HttpRouter.kt` (kept the branch's `PairingCheck.Expired` and the already equivalent CSP `form-action` origin code), `LocalServer.kt` (kept the branch's bounded thread pool; main's thread-per-connection loop is superseded), `HttpRouterTest.kt`, `VERIFICATION.md`. `LocalServerConnectionTest` from PR #5 was adapted to `LocalServer.startWith`. The three `.kotlin/errors/*.log` files PR #5 added were untracked again (`.kotlin/` is in `.gitignore`; `git ls-files .kotlin` is empty). Nothing was pushed.

- E1: `phone_screenshot` success returns `{"content":[{"type":"image","data":...,"mimeType":"image/jpeg"}],"isError":false}`. Refusals and failures return `isError:true` with the structured reason text and no image data.
- E3: `WindowRevision` counts a preference change only for `KEY_GUARD`, `KEY_PAUSE`, `KEY_EXTRA_SENSITIVE` or `key == null`.
- NP-M6: `OperationLog` has its own preferences file (`nabdphone_oplog`); tool and client are cut to 64 characters, result to 128, control characters removed; total size capped at 32 KB and 200 entries, oldest dropped first. The old copy in the main preferences is deleted on the next write.
- NP-L5: `/oauth/register` returns 400 `invalid_client_metadata` for a `client_name` over 64 characters (after control-character removal) or more than 4 `redirect_uris`; the store enforces the same limits. The consent page shows "عميل غير موثّق — الاسم مُعلن من العميل نفسه" under the client name.
- NP-L7: invisible leaf nodes are dropped (invisible containers with visible descendants stay, without their own text). OTP/PIN/CVV/verification-code fields are redacted by view id, content description, hint, `labeledBy` or the previous sibling's text, and descendants of such a container are redacted too. This is a heuristic and can miss fields. `isPassword` redaction is unchanged.
- NP-I4: the token's scopes reach `McpProtocol` and `ToolsDispatcher.scopeRefusal`; without `phone:read` the tool is not run and an `insufficient_scope` error result is returned.
- CI: `permissions: contents: read`; `checkout`, `setup-java` and `upload-artifact` pinned to the full SHA that the `v4` tag pointed to when read from the GitHub API. The workflow has no setup-android action (SDK installed with `sdkmanager`), so none was pinned. Re-check the SHAs before relying on them.

Gate `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: BUILD SUCCESSFUL, 248 JVM tests, 0 failures (45 new), lint 0 errors / 9 warnings, `app-debug.apk` contains `lib/arm64-v8a/libnabdfunnel.so`. No new dependencies.

Not verified: any of this on a real device (image content rendering in a real MCP client, `isVisibleToUser`/`labeledBy` behaviour on real apps, preference listener behaviour in the live service).

---# Verification - reconciliation with main (37fc730), code-replay fix, Android pre-flight

Branch `phase3/tailscale-funnel` = Phase A patches + Phase 3 patches, rebuilt on `a7a36ab` (PR #3) and merged with `main` `37fc730` (PR #4). Nothing was pushed. This section supersedes the numbers in the older sections below.

## Gate (this commit)

- `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: `BUILD SUCCESSFUL`.
- JVM: 197 tests, 0 failures, 0 skipped (8 new for the code-replay fix, 2 for `DnsServers`).
- Lint: 0 errors, 8 warnings (UnusedAttribute 1, QueryPermissionsNeeded 1, GradleDependency 3, DataExtractionRules 1, HardcodedText 2). The earlier 16-warning count dropped by the 5 `SetTextI18n`, 1 `UnusedResources` and 1 `TypographyDashes` fixes, and main's own baseline was 10.
- Go (`funnel-daemon/`): `go test ./...` ok, 12 tests (4 new DNS tests); `go vet ./...` clean.
- `app-debug.apk` is 21,646,483 bytes and contains `lib/arm64-v8a/libnabdfunnel.so` (22,159,768 bytes, `android/arm64`, NDK 27.2). Merged manifest: `allowBackup=false`, `extractNativeLibs=true`; permissions INTERNET, ACCESS_NETWORK_STATE (new, normal, no prompt), FOREGROUND_SERVICE, FOREGROUND_SERVICE_SPECIAL_USE, POST_NOTIFICATIONS, RECEIVE_BOOT_COMPLETED (already in main).

## Merge with main

Conflicts were in HttpRouter, MainActivity, OAuthStore, AndroidBridgeBackend, HttpRouterTest, VERIFICATION. Resolution: `PairingCodes` (PR #4) is the single source of the code and digit normalization; `PairingSession` (Phase A F-02) still enforces 10-minute life and single use on top; the pairing window (Phase 3) is opened by the same rotation. `PairingCheck` has both `Unavailable` and `Expired`. `PhoneAccessibilityService`, `WindowPolicy` and `ReadPolicy` were not touched by PR #3/#4, so `self_app` refusal (unconditional) and the before/after `WindowPolicy` check around `takeScreenshot` are unchanged (SelfAppPolicyTest, WindowPolicyTest pass).

## authorization_code replay (RFC 6749 4.1.2)

A successful exchange records `ConsumedCode(hash, familyId, expiry = refresh lifetime)`. Replaying the code revokes every token of that family and returns `invalid_grant`. The record is serialized (`consumed_codes`), pruned on expiry, capped at 1024, and cleared by Revoke All. Tests: replay revokes access and refresh; replay also kills already-rotated tokens; survives serialize/deserialize after the 5-minute code TTL; same through `CachedOAuthStore` across reloads.

## Android pre-flight

1. `packaging.jniLibs.useLegacyPackaging = true` added; manifest already had `extractNativeLibs="true"`.
2. DNS: Android passes the active network's DNS servers in `NABD_DNS_SERVERS`; the helper uses them for a pure-Go resolver. With no env value and no `/etc/resolv.conf` it falls back to 1.1.1.1 and 8.8.8.8.
3. `BridgeService`: `startForeground()` is the first statement of `onStartCommand()`, including the pause and null-intent paths; the bind runs afterwards on a worker thread; bind failure still posts the error notification and stops the service.
4. Lint: SetTextI18n and UnusedResources fixed with string resources; TypographyDashes suppressed on the one string where a literal hyphen is the intended character.

## Not verified

No device or emulator was available. Not exercised: install on Android 10-16, `startForeground()` timing, the helper process starting from `nativeLibraryDir`, DNS resolution on a real network, a Tailscale login, Funnel reachability, Chrome consent flow. The replay revocation is in memory first; if the disk write fails the cache is dropped and the old state reloads (existing fail-closed policy).

---
# Verification - Phase 3 (Tailscale transport and pre-Internet hardening)

Date: 2026-12-13. Branch `phase3/tailscale-funnel`, built on `phase2/security-hardening-a` (Phase A was not yet merged into `main` when this was written; nothing was pushed).

## Local gate

`./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` - **passed** (JDK 17, Gradle 8.9, Android SDK 36), `BUILD SUCCESSFUL in 1m 9s`.

- 170 JVM tests across 23 suites, 0 failures/errors (was 128 / 20).
- Lint: 0 errors, 16 warnings (was 11). New: 3 more `SetTextI18n` (formatted status strings), 1 `UnusedResources` (the old `new_code_button` string), 1 `TypographyDashes` in a new string. No new categories of risk.
- `funnel-daemon`: `go test ./...` passed, 8 tests (`go version go1.27.3`, module requires 1.27.4 through `tailscale.com v1.106.5`, so Go switched toolchain automatically). Verbose result: TestLoadConfigAcceptsAValidEnvironment, TestLoadConfigRejectsBadValues, TestEventsAreOneJSONObjectPerLine, TestEventsNeverContainSecrets, TestProxyInjectsTrustedHeaders, TestProxyStripsForgedHeadersFromTheClient, TestProxyRewritesHostToTheLoopbackUpstream, TestProxyHidesUpstreamFailureDetails: all PASS. `go vet` clean.
- `libnabdfunnel.so` cross-built for `android/arm64` with NDK 27.2 (`CGO_ENABLED=1`, 22,155,512 bytes) and the debug APK contains `lib/arm64-v8a/libnabdfunnel.so` (APK 20,567,127 bytes). The binary is git-ignored; `scripts/build-tsfunnel.sh` is the documented way to produce it (the PowerShell commands used here were equivalent, the shell script itself was not run). Without the binary the app builds and runs in `LOCAL_ONLY`.

## What is covered by automated tests

| Requirement | Tests |
|---|---|
| Pairing window closed by default, 10 min, closes on first pairing / Pause / Revoke All / expiry | PairingWindowTest, HttpRouterTest (`closedPairingWindow...`, `openingTheWindow...`, `theWindowCloses...`, `revokeAllClosesTheWindow`) |
| Paired clients keep `/mcp`, refresh, revoke, discovery while closed | HttpRouterTest `pairedClientsKeepWorkingWhileTheWindowIsClosed` |
| DCR clean-up after 15 min, slots freed, rate limit 5/min | CachedOAuthStoreTest (`clientsThatNeverAuthorized...`, `pruningFreesRegistrationSlots...`, `activationSurvivesSerialization`), HttpRouterTest `registrationIsRateLimited...` |
| Forwarded headers need the secret, issuer/resource_metadata/WWW-Authenticate use `https://<fqdn>`, only that Origin accepted | HttpRouterTest (`forwardedHeadersWithoutTheSecretAreRefused`, `trustedProxyNeeds...`, `metadataUsesThePublicHttpsName...`, `unauthorizedMcpAdvertisesResourceMetadata`, `onlyThePublicHttpsOrigin...`, `fullOAuthFlowWorksThroughTheTrustedProxy`) |
| Bounded pool answers 503, total request deadline stops Slowloris | LocalServerTest (`overloadGets503...`, `slowlorisIsCutOff...`) |
| Cached store: one parse, 16 threads, reload, failed write fails closed | CachedOAuthStoreTest |
| Tunnel event parsing, hostname/FQDN/URL validation, backoff, notification status | TunnelStateMachineTest |
| Header injection and stripping in the helper | Go tests (`proxy_test.go`, `config_events_test.go`) |

## Behavior changes

- Registration and the consent page are closed until the user presses "فتح نافذة الاقتران (10 دقائق)". Before, they were always reachable locally.
- `initialize` now negotiates `2025-06-18` as the latest version. `401` from `/mcp` includes `resource_metadata`.
- `PersistentOAuthStore` is a process-wide cache that writes with `commit()` on the request thread.
- Existing registrations from earlier builds load as activated and are not pruned.

## Not verified (needs a real device and a real Tailscale account)

- The helper binary was **never executed**. Not on a phone, not on this PC. `tsnet` login, `ListenTLS`, `ListenFunnel`, the `auth_required` URL flow, certificate provisioning and reconnection are untested. Funnel also needs HTTPS and Funnel enabled for the node in the Tailscale admin console and the right ACL attribute; this was not checked.
- Launching the helper from `nativeLibraryDir` as a child process on Android 14 to 16, SELinux behavior, `extractNativeLibs`, battery and Doze effects on the process, and process cleanup when the app is killed (the helper also exits when stdin closes).
- Keystore wrapping of the optional auth key, the new settings screen (layout, RTL, radio group, warnings), foreground-service notification updates, and the bind-failure path.
- Interoperability with a real MCP client (Muse) over the tunnel: DCR from a remote client, redirect URI forms it uses, consent page in its browser, token refresh through Funnel.
- Chrome's treatment of the consent page `form-action` on the post-approval redirect (carried over from Phase A).
- `WindowPolicy` behavior on real devices (carried over from Phase A).
- Load behavior: the 8-thread pool and 60 s connection cap were tested only on loopback; large screenshots through the tunnel were not measured.
- `armeabi-v7a` was not built.
- No independent security review of this phase.

---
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

---
# Verification - Ultra-Low-Latency Command Engine (`perf/command-latency`)

Status: `PENDING_DEVICE_RUN` (Go unit tests and microbenchmarks ran locally on `android/arm64`; Android Gradle JVM tests, lint, APKs, and `go test -race ./...` are configured in `.github/workflows/build.yml` for Linux CI `ubuntu-latest`; on-device hardware checks below are pending physical device run).

## Pending On-Device Hardware Checks (`PENDING_DEVICE_RUN`)

1. **Benchmark Harness (`scripts/bench/bench.py`) on Release R8 APK**:
   - Run `NABD_TOKEN=... python3 scripts/bench/bench.py --url http://127.0.0.1:8765/mcp --iters 20` across all 16 tools + per-step `phone_run_command` (first, warm p50/p95/p99, concurrent-stateless, post-idle).
   - Verify `Server-Timing` (`queue`, `parse`, `route`, `total`) is emitted ONLY on loopback/debug requests and NEVER on Funnel/Tailnet responses.
2. **RTL Horizontal `phone_scroll` Direction Verification**:
   - In an RTL layout (`layout_direction: rtl`), verify `phone_scroll(direction="right")` maps to `SCROLL_FORWARD` and `phone_scroll(direction="left")` maps to `SCROLL_BACKWARD` on a real RecyclerView/ViewPager.
3. **Concurrency & Stop-Epoch On-Device Checks**:
   - Concurrent `phone_get_tree` + `phone_click` across local & Funnel workers serialize cleanly without `stale_ref` corruption; explicit Stop (Notification / Quick Settings Tile) aborts queued and in-flight commands immediately with `control_stopped` without blocking on `ControlExecutionLock`.
   - `phone_wait` does not block concurrent `phone_get_tree` or control commands while sleeping.
4. **Cross-Process `revoked_epoch` Enforcement**:
   - Revoke All in-app immediately rejects subsequent Funnel tool calls pre-execution with 401/`token_revoked`, and daemon restart/reload never resets `revoked_epoch` to `0`.
5. **Activity Glow & Screenshot Pipeline**:
   - Verify `ActivityGlowController` watchdog stops completely when idle/hidden (no 500ms Main-thread wakeups) and `phone_screenshot` returns valid `image/jpeg` within `< 400 ms` p95 on API 30+.
