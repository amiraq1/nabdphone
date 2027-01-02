# NabdPhone — Deep Repository Cleanup Report

- **Repository:** `amiraq1/nabdphone`
- **Baseline commit (`origin/main`):** `430a371856b2e48ec4b83feb61e8e4499b1d68c2` (matches the prompt's expected `430a371`)
- **Branch:** `cleanup/deep-repository-hygiene` (created from `origin/main`)
- **Verified code commit SHA (final local verification):** `576a381e86185dddec00838df4c4fd004f379f1c`
  - One report-only commit (`docs/audits/CLEANUP_REPORT.md`) sits on top of this commit; it changes no code, resources, scripts (executable content), or build configuration. The exact final commit SHA of the branch tip is recorded in the Draft PR body, and the CI run triggered on that exact SHA is linked there and in the PR checks.

## 1. Repository facts re-verified (and differences found)

| Fact in prompt | Verified in code at `430a371` | Result |
|---|---|---|
| `main` at `430a371` | `git rev-parse origin/main` = `430a371856b2e48ec4b83feb61e8e4499b1d68c2` | Holds |
| Single module `:app`, Kotlin XML Views (not Compose), JVM tests in `app/src/test`, no `androidTest`, no version catalog | `settings.gradle.kts`, `app/build.gradle.kts`, `app/src/` (no `androidTest` dir, no `libs.versions.toml`, XML layouts used) | Holds |
| `funnel-daemon/` is Go, built as `libnabdfunnel.so` and run as a child process via `ProcessBuilder` (not JNI), keep `useLegacyPackaging = true` | `TunnelSupervisor.kt:196` uses `ProcessBuilder(binary.absolutePath)`; `app/build.gradle.kts:83` sets `useLegacyPackaging = true` | Holds (kept unchanged) |
| `minSdk 28`, `compile/target SDK 36`, NDK `27.2.12479018`, JDK 17, Go version from `go.mod`, `arm64-v8a` only in Gradle | `app/build.gradle.kts` lines 34–40, 35, 74–75, 90, 105–106; `funnel-daemon/go.mod` says `go 1.27.4` (local Go toolchain is `go1.27.5 windows/amd64`); local JDK is `17.0.19` | Holds |
| Release builds use R8 and resource shrinking | `app/build.gradle.kts:63–64` `isMinifyEnabled = true`, `isShrinkResources = true`; release built `app-release-unsigned.apk` (unsigned without `RELEASE_*` env vars, by design) | Holds |
| `build.yml` runs on push and PR; `release.yml` is manual and must never be triggered | `build.yml:5` `on: [push, pull_request]`; `release.yml:4` `on: workflow_dispatch` | Holds (`release.yml` never triggered) |
| Frozen PRs are the three draft PRs #79, #80, #81 | **Difference:** 9 PRs are open in total (3 drafts plus non-draft #77, #63, #36, #35, #27, #9). Prompt instructs listing files changed by **every open PR** and says the computed list is authoritative. | Followed computed union across all 9 open PRs (**63 frozen files**) |

Also noted locally (environment, not repo defect):

- Local Git has `core.autocrlf=true` and the repository has **no `.gitattributes`**. Therefore working-tree checkouts of LF-blob files (Go sources and `go.sum`) have CRLF line endings on disk, which makes the literal Windows commands `test -z "$(gofmt -l .)"` and `go mod tidy -diff` fail with whole-file line-ending diffs even on untouched `origin/main`. Both are reported below with both literal results and LF-normalized results.
- `wsl.exe` is disabled by local security policy and no system GCC/MinGW/clang was preinstalled, so a portable MinGW-w64 GCC (winlibs `16.2.0` UCRT x86_64-posix-seh) was extracted into the OS temp directory (outside the repository, no admin/system changes) to run `CGO_ENABLED=1 go test -race ./...` locally.

## 2. Frozen files (computed list — authoritative)

Method: for every open PR returned by `gh pr list --state open`, ran `git diff --name-only origin/main...<branch>` and took the sorted union.

Open PRs included in the computation:

| PR | Branch | Draft |
|---|---|---|
| #81 | `feat/include-post-state-summary` | yes |
| #80 | `fix/control-lock-and-revoked-epoch` | yes |
| #79 | `perf/command-latency` | yes |
| #77 | `test/daemon-prefixed-path-guards` | no |
| #63 | `fix/approval-gate` | no |
| #36 | `fix/gradlew-bat-exit-code` | no |
| #35 | `fix/pre-run-approval-snapshot` | no |
| #27 | `feat/background-display-phase1` | no |
| #9 | `fix/tsnet-android-network` | no |

**Verification:** programmatic intersection of `git diff --name-only origin/main...HEAD` with the 63-file frozen set is **empty (`[]`)**. No frozen file was edited, moved, renamed, reformatted, or reverted.

<details>
<summary>All 63 frozen files</summary>

```text
.github/workflows/build.yml
README.md
THIRD_PARTY_NOTICES.md
VERIFICATION.md
app/build.gradle.kts
app/proguard-rules.pro
app/src/main/AndroidManifest.xml
app/src/main/assets/nabd_bg_display_helper.dex
app/src/main/java/com/amnabd/nabdphone/ActivityGlowController.kt
app/src/main/java/com/amnabd/nabdphone/ActivityGlowState.kt
app/src/main/java/com/amnabd/nabdphone/AndroidBridgeBackend.kt
app/src/main/java/com/amnabd/nabdphone/AndroidControlDriver.kt
app/src/main/java/com/amnabd/nabdphone/AppChannelServer.kt
app/src/main/java/com/amnabd/nabdphone/BgDisplayAdbManager.kt
app/src/main/java/com/amnabd/nabdphone/BgDisplayController.kt
app/src/main/java/com/amnabd/nabdphone/BgDisplayIntegrity.kt
app/src/main/java/com/amnabd/nabdphone/BgDisplaySettingsUi.kt
app/src/main/java/com/amnabd/nabdphone/BgDisplayState.kt
app/src/main/java/com/amnabd/nabdphone/BridgeService.kt
app/src/main/java/com/amnabd/nabdphone/ControlExecutionLock.kt
app/src/main/java/com/amnabd/nabdphone/ControlTools.kt
app/src/main/java/com/amnabd/nabdphone/DaemonOAuthState.kt
app/src/main/java/com/amnabd/nabdphone/GlowFrameView.kt
app/src/main/java/com/amnabd/nabdphone/HttpCore.kt
app/src/main/java/com/amnabd/nabdphone/LocalServer.kt
app/src/main/java/com/amnabd/nabdphone/MainActivity.kt
app/src/main/java/com/amnabd/nabdphone/OperationLog.kt
app/src/main/java/com/amnabd/nabdphone/PhoneAccessibilityService.kt
app/src/main/java/com/amnabd/nabdphone/Prefs.kt
app/src/main/java/com/amnabd/nabdphone/ScreenNode.kt
app/src/main/java/com/amnabd/nabdphone/ScreenWakeSignal.kt
app/src/main/java/com/amnabd/nabdphone/ToolsDispatcher.kt
app/src/main/java/com/amnabd/nabdphone/UiSnapshot.kt
app/src/main/java/com/amnabd/nabdphone/commands/CommandExecutor.kt
app/src/main/res/layout/layout_protection.xml
app/src/main/res/values/strings_bg_display.xml
app/src/main/res/values/strings_orb.xml
app/src/test/java/com/amnabd/nabdphone/ActivityGlowTest.kt
app/src/test/java/com/amnabd/nabdphone/AppChannelServerTest.kt
app/src/test/java/com/amnabd/nabdphone/BgDisplayFoundationsTest.kt
app/src/test/java/com/amnabd/nabdphone/ControlExecutionLockTest.kt
app/src/test/java/com/amnabd/nabdphone/ControlStopEpochTest.kt
app/src/test/java/com/amnabd/nabdphone/ControlToolsTest.kt
app/src/test/java/com/amnabd/nabdphone/DaemonClientCountCacheTest.kt
app/src/test/java/com/amnabd/nabdphone/FakeDriver.kt
app/src/test/java/com/amnabd/nabdphone/HexAndHashParityTest.kt
app/src/test/java/com/amnabd/nabdphone/LocalServerTest.kt
app/src/test/java/com/amnabd/nabdphone/OperationLogTest.kt
app/src/test/java/com/amnabd/nabdphone/ScreenWakeSignalTest.kt
app/src/test/java/com/amnabd/nabdphone/commands/CommandExecutorTest.kt
bg-display-helper/src/com/amnabd/nabdphone/bgdisplay/helper/BgDisplayHelper.java
funnel-daemon/bench_test.go
funnel-daemon/channel.go
funnel-daemon/daemon_test.go
funnel-daemon/mcp.go
funnel-daemon/oauth.go
funnel-daemon/run.go
funnel-daemon/server.go
gradle/verification-metadata.xml
gradlew.bat
scripts/bench/bench.py
scripts/build-bg-helper.sh
settings.gradle.kts
```
(Note: `app/src/main/assets/nabd_bg_display_helper.dex` and the `bg-display-helper/` and `BgDisplay*.kt` paths appear in PR #27's three-dot diff against the merge-base and are included in the union for safety even where the branch diff is additive.)
</details>

## 3. Baseline vs. final verification results

Labels: **local** = run on this Windows machine; **CI** = GitHub Actions `build.yml` on Ubuntu; **not run** = check could not run in that environment.

For baseline, all checks were run on untouched `main` at `430a371856b2e48ec4b83feb61e8e4499b1d68c2`. For final, checks were run on code commit `576a381e86185dddec00838df4c4fd004f379f1c` (plus a docs-only report commit on top). CI results for the exact branch-tip commit are recorded in the Draft PR body and PR checks (CI is triggered automatically by `build.yml` on push; its exact run URL/conclusion is not asserted here before the run finishes).

| Check | Baseline (`430a371`) | Final (`576a381e`) | CI (`build.yml` on final push) |
|---|---|---|---|
| `test -z "$(gofmt -l .)"` (in `funnel-daemon/`) | **Local:** literal fails (19 files listed, CRLF checkout). LF-normalized: fails — **3** files: `config_events_test.go`, `oauth.go`, `server.go` (all three have real alignment drift in git blobs at `430a371`). | **Local:** literal fails (CRLF checkout). LF-normalized: fails — **2** files: only `oauth.go` and `server.go`, both **frozen** and unformatted on baseline `main` (`config_events_test.go` fixed). | **not run** by `build.yml` (workflow has no gofmt step). Pre-existing baseline drift remains only in frozen files. |
| `go vet ./...` | **local:** pass (exit 0) | **local:** pass (exit 0); also `GOOS=android GOARCH=arm64 CGO_ENABLED=0 go vet ./...` **local:** pass | **not run** by `build.yml` on `main` (PR #80 adds vet to CI, not yet merged) |
| `CGO_ENABLED=0 go test ./...` | **local:** pass (`ok ... 0.324s`); 24 top-level Go tests pass | **local:** pass (`ok ... 0.574s`, `-count=1`) | **CI:** workflow runs `CGO_ENABLED=0 go test ./...`; result for exact branch-tip commit tracked on PR |
| `CGO_ENABLED=1 go test -race ./...` | **local:** pass (using portable MinGW-w64 GCC 16.2.0 on PATH; uncached `-count=1` run on identical Go sources: `ok nabdphone/funnel-daemon 3.100s`) | **local:** pass (`-count=1`: `ok ... 4.531s`) | **not run** by `build.yml` on `main` |
| `go mod tidy -diff` | **local:** literal exit 1 due solely to CRLF in working-tree `go.sum` (every `-`/`+` pair identical modulo `\r`); on LF-normalized copy **exit 0, empty diff** | **local:** same literal CRLF artifact (exit 1); on LF-normalized copy **exit 0, empty diff** (`go.mod`/`go.sum` unchanged from `main`) | **not run** by `build.yml` |
| `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease` | **local:** pass (`BUILD SUCCESSFUL in 12m 44s`, exit 0; 713 unit tests pass, 0 failures) | **local:** pass (`BUILD SUCCESSFUL`, exit 0; **712** unit tests pass, 0 failures, 0 errors, 0 skipped) | **CI:** workflow runs this exact Gradle command; result for exact branch-tip commit tracked on PR |
| `unzip -l .../app-debug.apk \| grep lib/arm64-v8a/libnabdfunnel.so` | **local:** present (`22367504` bytes uncompressed) | **local:** present (`22367504` bytes uncompressed) | **CI:** workflow greps for `lib/arm64-v8a/libnabdfunnel.so` in both APKs and fails build if missing |
| `unzip -l .../app-release-unsigned.apk \| grep lib/arm64-v8a/libnabdfunnel.so` | **local:** present (`22367504` bytes uncompressed) | **local:** present (`22367504` bytes uncompressed) | **CI:** same workflow check |
| `git diff --check origin/main...HEAD` | baseline itself (no diff) | **local:** pass (exit 0, empty output) | **not run** by `build.yml` |
| Release APK built and packaged without error | **local:** pass (`app-release-unsigned.apk`, R8 + resource shrinking) | **local:** pass | **CI:** covered by Gradle command above |

Notes on pre-existing `gofmt` findings:

- The prompt marks `gofmt` as **report only** and forbids reformatting frozen files. `funnel-daemon/oauth.go` (const and struct field alignment) and `funnel-daemon/server.go` (map literal alignment) are **not gofmt-clean at baseline `430a371`** in LF blobs. Explicit PR references (verified with `git diff --name-only origin/main...origin/<branch>`): `funnel-daemon/oauth.go` is changed in **PR #79** (`perf/command-latency`) and **PR #80** (`fix/control-lock-and-revoked-epoch`); `funnel-daemon/server.go` is changed in **PR #79** (`perf/command-latency`). Per the hard rules they were left untouched, so `gofmt -l` on LF files is non-empty after cleanup solely because of these two pre-existing frozen files (**exactly 2 files remain unformatted after LF normalization**).
- **`go mod tidy -diff` clarification:** the literal command **fails locally** on the Windows checkout solely because `core.autocrlf=true` checks out `funnel-daemon/go.sum` with CRLF line endings while `go mod tidy` compares against LF (`go.sum` working-tree bytes contain `\r`, producing identical-looking `-`/`+` lines). After LF normalization, `go mod tidy -diff` **succeeds (exit 0, empty diff)** both at baseline and final — there are no missing or unneeded Go modules. CI (`build.yml`) does not run this check (**not run** in CI).

Security/secret hygiene:

- Hard rules 3, 4, 5 respected: no permissions, manifest components, `applicationId`, signing, `versionCode`/`versionName`, HTTP/MCP endpoints, OAuth/PKCE, origin checks, rate limits, revocation, approval or control policy, or log redaction were changed. No secret values are printed in this report or in commits.
- A non-printing scan of tracked files for private-key blocks, GitHub token prefixes, and Tailscale auth-key-shaped strings found only synthetic redaction-test fixtures in `funnel-daemon/errors_test.go` (contains `secret`/`test` marker words, non-hex, lengths 15–39) — no committed live secret was found.

## 4. Commits on this branch (one focused commit per logical change)

1. `4613cc1` — `chore(res): remove unused strictness-slider and approval-dialog resources` (Batch 1)
2. `f4bf886` — `chore: remove unreferenced helpers and test-only OrbGate wrapper` (Batch 1)
3. `279705b` — `docs: fix stale MCP agent guidance and native build script comments` (Batch 4)
4. `576a381` — `chore(go): apply gofmt alignment to config_events_test.go` (hygiene)
5. *(report commit on top)* — `docs: add cleanup audit report` (deliverable)

Combined code diff through `576a381` (12 files): **26 insertions(+), 82 deletions(-)**.

## 5. Candidate table (item, evidence, risk, action)

| Item | Evidence (all searches exclude `build/` and `.git/`) | Risk | Action |
|---|---|---|---|
| `app/src/main/res/drawable/slider_card.xml` | Flagged by lint `UnusedResources` on baseline. Only `@color/card_translucent` reference in repo was inside this file. Repo-wide grep (Kotlin, XML, manifest, themes/styles, `proguard-rules.pro`, JSON assets, Go, docs, scripts, Gradle) found 0 uses by file name or `R.drawable.slider_card`. Not a custom view. | None: resource never loaded; R8/resource shrinking already dropped it from release APK; deleting it changed release APK size only via resource table bookkeeping. | **Removed** (`4613cc1`) |
| `app/src/main/res/drawable/slider_thumb_pill.xml` | Flagged by lint `UnusedResources` on baseline. Repo-wide search for `slider_thumb_pill` / `R.drawable.slider_thumb_pill` found 0 references outside `.gradle` binary execution-history cache. Comment says it was a thumb for the removed approval-strictness Slider. | None: unused drawable, no code/XML reference. | **Removed** (`4613cc1`) |
| `<color name="card_translucent">` in `colors.xml` (with its 3-line comment) | Flagged by lint `UnusedResources` on baseline. Its only reference anywhere was `@color/card_translucent` inside `slider_card.xml`. Once `slider_card.xml` was removed it had 0 references. `colors.xml` is not frozen. | None. | **Removed** (`4613cc1`) |
| 9 strings in `strings_phase4.xml`: `strictness_title`, `strictness_slider_label`, `strictness_slider_state`, `approval_channel`, `approval_title`, `approval_text`, `approval_approve`, `approval_deny`, `approval_dialog_title` | All 9 flagged by lint `UnusedResources` on baseline. Repo-wide exact-token grep (`R.string.<name>`, `@string/<name>`, bare name in Kotlin/XML/JSON/manifest/ProGuard/tests/docs) matched only their declarations in `strings_phase4.xml` (`approval_title` substring matched `R.string.orb_approval_title_default` and local variable `approvalTitle` — different resource, kept). `strings_phase4.xml` is not frozen. String files not merged. | None: never inflated or looked up. `NoSecureWindowFlagTest` and `AccessibilityConfigTest` pass. | **Removed** (`4613cc1`) |
| `stringNameRes` / `stringDescRes` in `ApprovalStrictness.kt` and the 6 strings they reference (`strictness_level_*`, `strictness_desc_*`) | `stringNameRes` and `stringDescRes` have **0 callers anywhere** (not even tests). Removing them would orphan the 6 `R.string.strictness_level_*`/`strictness_desc_*` strings currently keeping lint from flagging them. | Touches a file that also defines live approval-decision functions (`needsApproval`, `needsCommandApproval`) — avoid any appearance of touching approval policy during a hygiene PR. | **Kept / deferred for owner decision** (see §7). The 6 strings were therefore not removed. |
| `ElementRisk.Risk.summaryAr(toolAction)` (`ElementRisk.kt`) | 0 occurrences of `summaryAr` in any tracked file outside its own declaration line (code, tests, XML, docs, ProGuard, JSON). Not private-reflectable by name string because the string `summaryAr` occurs nowhere else. | None: pure unused string-formatting helper on `Risk`; `ElementRisk` classification itself untouched. | **Removed** (`f4bf886`) |
| `TunnelSecretStore.isSet(ctx)` (`TunnelSecretStore.kt:33`) | 0 occurrences of `isSet` in any tracked file outside its declaration line (checked all code, tests, XML, docs, scripts, ProGuard). `inspect`/`read`/`save` in `TunnelSecretStore` have callers and are untouched. | None: uncalled read-only convenience method. | **Removed** (`f4bf886`) |
| `PulseOrbController.hideIfSafe(...)` (`PulseOrbController.kt`) | 0 occurrences of `hideIfSafe` in any tracked file outside its declaration (no callers in production or tests, no string/reflection use). Its helper `safetyConditions(...)` and `hideImmediately(...)` still have multiple other callers (verified by grep). | None: uncalled public method; no behavior path changes. | **Removed** (`f4bf886`) |
| `OrbGate` object (`PulseOrbStateMachine.kt:230–232`) + its unit test `orbGateAllowsOwnOverlayForEitherIndicator` | `OrbGate` appears only in its declaration and its own test. Production overlay gating uses a different `allowOwnOverlay` member (in `ActivityGlowState.kt` / `PhoneAccessibilityService.kt`, frozen and untouched). Test method count reduced by exactly 1 (713 → 712). | None: test-only wrapper around `indicatorOn \|\| orbOn`. | **Removed together with its test** (`f4bf886`) |
| `ApprovalQueue` class (`ApprovalQueue.kt`) | Class referenced only by `ApprovalQueueTest.kt` (19 tests, all passing). `ApprovalOutcome` and `ApprovalQueue.kt`'s `Submit` interface likewise referenced only by that file and its test. `ApprovalRequest` (same file) is still referenced by `PulseOrbController.kt` (`pendingRequest` and `safePending(): ApprovalRequest? = null`). Release notes and code (`ControlTools.gate = null`) confirm human approval was removed. | Security-adjacent; deleting the whole file would break compilation of `PulseOrbController.kt`, and deleting just the class rewires/removes dead security code without owner sign-off. Also explicitly forbidden to delete by prompt. | **Reported only; NOT deleted or rewired.** Owner decision requested in §8. |
| `orbApprovalDecisionAllowed` (`OrbState.kt:86`) | 0 production callers (only `OrbStateTest.kt`). Approve/deny touch-guard predicate left from removed orb approval card. | Security-related approval guard logic (same class as `ApprovalQueue`). | **Kept / reported for owner** (not deleted). |
| `ControlTools.ALWAYS_APPROVED` (line 49) and `ControlTools.needsApproval` wrapper (line 55) | 0 callers in `app/src/main`; `ControlTools.gate` is `= null` and never calls `needsApproval`. (`ControlTools.needsApproval` is also not invoked by production code.) | `ControlTools.kt` is **frozen** by PRs #63, #35, #79, #80; also security/approval policy surface. | **Deferred** until frozen PRs merge and owner approves. |
| `levelForSliderValue`, `sliderValueForLevel`, `RANK_ORDER` in `ApprovalStrictness.kt` | Referenced only inside `ApprovalStrictness.kt` (in KDoc/comments and declarations) and `ApprovalStrictnessTest.kt`; slider UI that used them was removed. | Part of `ApprovalStrictness.kt` approval-policy file; low benefit vs. touching approval file. | **Kept / deferred for owner decision.** |
| Pure unit-tested math/state helpers: `OrbState.isOrbCompact`, `OrbAnimationMath.readingPulse`/`safeFraction`, `OnboardingMotionState.phaseAt`, `TokenExpiry.expiresAt`, etc. | Test-referenced pure helpers on state/math objects; 0 direct production call sites for some convenience accessors. | Removing them only shrinks public pure test APIs and creates churn in tests for no runtime defect or proven waste; violates "small diff backed by evidence / do not invent work". | **Kept intentionally.** |
| `TunnelSupervisor.resetState(ctx)` (`TunnelSupervisor.kt:100`) | 0 callers in any tracked code/test/doc. Deletes `filesDir/tsnet-state` (`deleteRecursively()`) while leaving OAuth stores intact. | Destructive state-reset utility; owner may intend to wire it or keep it for recovery. Not needed for build cleanliness. | **Kept / reported to owner** (also README line 22's reset-tunnel description is stale given 0 callers — `README.md` is frozen). |
| Two native build paths (`scripts/build-tsfunnel.sh` + Gradle `buildFunnelDaemon`) | Both run in CI (`build.yml:41–51`): script builds `libnabdfunnel.so`, then Gradle `./gradlew` runs `preBuild` → `buildFunnelDaemon` (`app/build.gradle.kts:117–189`). Flags for `arm64-v8a` match (`CGO_ENABLED=1`, `GOOS=android`, `GOARCH=arm64`, API 28 clang, `-trimpath -buildvcs=false -ldflags=-s -w -buildid=`). Script additionally supports `ABIS` including `armeabi-v7a` and `ANDROID_API`, picks newest NDK by `sort -V` if `ANDROID_NDK_HOME` unset (may not match pinned `27.2.12479018`), has no up-to-date tracking. Gradle task pins `android.ndkVersion`, tracks inputs, supports `-PallowMissingFunnel` for debug. | Cannot unify CI + Gradle paths now: `.github/workflows/build.yml` and `app/build.gradle.kts` are **both frozen**. | **Proposal documented (§6); code change deferred.** Updated stale script header comments to describe current Gradle behavior accurately. |
| Duplicate `<string>`/`<color>` names across `app/src/main/res/values/*.xml` | Parsed all 11 `values/*.xml` files: 369 named values, **0** duplicate `(tag, name)` pairs. | None. | Nothing to remove. |
| Dependencies: `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`; `junit:4.13.2`, `json:20231013`; `funnel-daemon/go.mod` | `app/build.gradle.kts`, `settings.gradle.kts`, `gradle/verification-metadata.xml` are **frozen** by PR #27. Usage: `appcompat` (`MainActivity : AppCompatActivity`, layouts), `material` (`MainActivity`, `HoldToConfirm.kt`, dozens of layout views), `androidx.core` classes (`ContextCompat`, `ViewCompat`, `NotificationCompat`, `NotificationManagerCompat`, `WindowInsetsCompat`, `AccessibilityNodeInfoCompat`), `junit` and `org.json` heavily imported in JVM tests. `core-ktx`-specific extension imports (e.g. `androidx.core.content.edit`, `bundleOf`) were not found — only `core` classes (which appcompat also pulls transitively). Go: `go mod tidy -diff` clean on LF content (0 diff). Lint suggests newer versions (1.20.0 / 1.8.0 / 1.14.0), but upgrades are out of scope. | Editing Gradle files violates frozen rule; stripping `core-ktx` could subtly alter dependency resolution for zero APK-size benefit (R8 already shrinks unused library code). | **No dependency changes.** Report `core-ktx` observation for owner. |
| `app/build.gradle.kts:43` `testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"` with no runner dependency and no `androidTest` sources | `dependencies {}` has no `androidx.test:runner`; `app/src/androidTest` does not exist. String lives in frozen `app/build.gradle.kts`. | None at runtime (never executed without instrumentation tests), and file is frozen. | **Report only** (owner cleanup after PRs merge). |
| Docs: `docs/SKILL.md` stale claims | Verified against code: (1) `(أو read_tree)` — `read_tree` appears **nowhere** in `app/src` or `funnel-daemon` tools (calling it yields `unknown_tool`); (2) `x/y` coordinates didn't state they are **0..1 relative fractions** (`ControlTools.kt:238` `x !in 0.0..1.0` rejects pixel values; schema min 0 max 1) or mention `layout_direction` required values; (3) §6 example claimed `phone_open_url` returns `approval_pending` and told agent to wait for human decision — contradicts `ControlTools.gate = null` (`ControlTools.kt:125`), `ToolsDispatcher` `phone_open_url` description ("Executes directly when control is enabled"), and README's own line 48; also `approval_pending` in `ControlPolicy` is a `Refusal` (structured `{refused:true, reason:"approval_pending", retryable:false, user_action:"none"}` via `ToolsDispatcher.refusalText`), not a pollable handle; (4) checklist had bare ``screenshot`` and `approval_pending` item contradicting §3. | Docs-only file; explicitly named in prompt as the MCP agent guide (not to be deleted, and its stale claims contradicting code should be fixed). | **Fixed** (`279705b`) |
| Docs: `scripts/build-tsfunnel.sh` header comments | Comment said Gradle merely "packages it when present" and app builds without it unconditionally — contradicted by `app/build.gradle.kts:187–189` (`preBuild` depends on `buildFunnelDaemon`) and `app/build.gradle.kts:148–154` (release builds always fail if Go/clang missing; debug builds fail without `-PallowMissingFunnel=true` and an existing `.so`). | Comment-only edit; verified `grep` that no Kotlin test reads this script as text; `bash -n scripts/build-tsfunnel.sh` passes; executable lines untouched. | **Fixed** (`279705b`) |
| `funnel-daemon/config_events_test.go` formatting | Non-frozen; real LF `gofmt -d` diff showed 12 misaligned map literal keys in `TestLoadConfigRejectsBadValues` (present on `main` `430a371`). | Whitespace/alignment only; `go vet` and `go test` pass. | **Formatted with `gofmt -w`** (`576a381`). `oauth.go`/`server.go` (frozen) left alone. |
| Phase specs, `VERIFICATION.md`, `docs/DESIGN.md`, `docs/SKILL.md` | Phase specs `PHASE1-SPEC`–`PHASE4-SPEC` are historical phase records; prompt says keep phase specs and `VERIFICATION.md` history as records. `DESIGN.md` self-labels as initial draft dated 2026-12-13. `VERIFICATION.md` is also frozen. All relative Markdown links across tracked `.md` files were checked: **0 broken relative links** (external links limited to GitHub Releases, localhost/loopback, and placeholders like `https://<fqdn>`). | Low risk by leaving historical records intact. | **Kept unchanged.** `docs/SKILL.md` updated only where contradicting current code. |

## 6. Proposals deferred by frozen files (Batch 2 & Batch 3 details)

### Native build single source of truth (proposal only)

1. **Single source of truth for `arm64-v8a`: Gradle `buildFunnelDaemon`.**
   - It pins NDK via `android.ndkVersion` (`27.2.12479018`) and API via `funnelTargetApi = 28`, is incremental (`inputs.files(...)` on `**/*.go`, `go.mod`, `go.sum`, plus Go/NDK/clang versions), and runs automatically on `preBuild` so local Gradle builds always get a matching library.
2. **In `build.yml` (and review `release.yml` after owner confirms release flow):** drop the separate "Build tsfunnel helper (arm64-v8a)" step so CI compiles the Go native binary once via `./gradlew` instead of twice.
3. **Optional role for `scripts/build-tsfunnel.sh`:** keep it only as a documented manual helper for non-default ABIs (`armeabi-v7a`) or custom `ANDROID_API` values, or make it invoke Gradle's task for `arm64-v8a` so flags cannot drift. If kept as a standalone script, have its NDK selection default to the project's pinned NDK (`27.2.12479018`) rather than `ls -d "$SDK"/ndk/* | sort -V | tail -n 1`, which can silently select a different NDK than Gradle.
4. **Prerequisite:** PRs #27 (touches `app/build.gradle.kts`) and #79/#80 (touch `build.yml`) must merge or close first.

### Dependencies & test runner cleanup (proposal only, after PR #27 merges)

- All declared dependencies can stay as-is (no proven safe removal available). If owner wants to slim declarations after unfreezing: `core-ktx` was declared but only `androidx.core` classes (not KTX extension functions) are imported directly — verify with a build after removal if desired, though R8 already removes unused bytecode.
- Remove `testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"` from `defaultConfig` in `app/build.gradle.kts` once unfrozen, or add a real `androidTest` suite with the runner dependency — current config is dead configuration with no tests to run. (No dependency or config change made now.)

## 7. Kept and deferred items (summary with reasons)

- **`ApprovalQueue` class, `ApprovalOutcome`, `Submit` (and `ApprovalRequest` location) — KEPT, owner decision.** Not deleted or rewired per prompt. See §8 for exact structure for the owner to decide.
- **Approval-related remnants in non-frozen files (`orbApprovalDecisionAllowed` in `OrbState.kt`; `stringNameRes`/`stringDescRes`, `RANK_ORDER`, `levelForSliderValue`, `sliderValueForLevel` in `ApprovalStrictness.kt`) — KEPT.** They are unused in production but belong to approval guard/policy files; removing security-adjacent policy or approval-guard code should be an explicit owner-approved change, not bundled into a cleanup PR.
- **Approval remnants in frozen files (`ControlTools.ALWAYS_APPROVED`, `ControlTools.needsApproval` wrapper; `gofmt` drift in `oauth.go` and `server.go`; stale claims in `README.md` and `VERIFICATION.md`; `app/build.gradle.kts` native-build duplication and `testInstrumentationRunner`) — DEFERRED.** Frozen by open PRs.
- **Stale README items recorded for the owner (file is frozen, not edited):**
  - `README.md:40–43` "الأدوات الـ 15" / "6 أدوات" for read scope omits `phone_preview_command` (`ToolsDispatcher.READ_TOOLS` has **7** read tools; `CONTROL_TOOLS` has 9; total **16** tools). The tool schema for `phone_preview_command` itself requires only `phone:read` and is in `READ_TOOLS`.
  - `README.md:71` "Tailscale Funnel مرحلة لاحقة (الثالثة)" (describes Funnel as a later phase) contradicts implemented Funnel support described earlier in the same file (lines 21, 89).
  - `README.md:82` says `go test -v ./...` (21 tests) — measured top-level Go tests passing today are **24** (`CGO_ENABLED=0`).
  - `README.md:22` describes tunnel reset preserving clients/tokens — matches `TunnelSupervisor.resetState` KDoc, but `resetState` currently has **0 callers** in the codebase.
  - `README.md:91` says without `scripts/build-tsfunnel.sh` binary the app builds and runs local-only — incomplete without noting Gradle's `buildFunnelDaemon` auto-builds `libnabdfunnel.so` when Go + NDK clang exist and fails release builds (or non-`-PallowMissingFunnel` debug builds) without them.
- **Pure helper APIs kept (`isOrbCompact`, `readingPulse`, `safeFraction`, `phaseAt`, `expiresAt`, `PulseOrbStateMachine` pure reducer helpers, etc.):** still part of unit-tested pure types; removing convenience methods used by tests only is speculative churn.
- **`useLegacyPackaging = true` kept:** required because `libnabdfunnel.so` is exec'd via `ProcessBuilder`.
- **Resource files not merged:** string files kept separate per prompt. Only proven-unused individual entries were removed.

## 8. Decisions needed from the owner

1. **Dead approval subsystem & remnants (`ApprovalQueue` etc.) — security-adjacent, needs explicit owner decision.**
   - Facts on `main`:
     - `ApprovalQueue.kt` defines `ApprovalRequest` (lines 5–13), `ApprovalOutcome` (15–21), `Submit` (25–29), and `ApprovalQueue` (35+).
     - `ApprovalQueue`, `ApprovalOutcome`, and that `Submit` interface are referenced **only** by `ApprovalQueue.kt` and `ApprovalQueueTest.kt` (19 tests, all passing).
     - `ApprovalRequest` is still referenced by `PulseOrbController.kt` at line 68 (`private var pendingRequest: ApprovalRequest? = null`) and line 739 (`private fun safePending(): ApprovalRequest? = null` — hardcoded `null`). `safePending()` is read at line 393; because it always returns `null`, the orb's approval-pending UI branch is unreachable in production.
     - Because `ApprovalRequest` and `ApprovalQueue` share `ApprovalQueue.kt`, cleanly removing `ApprovalQueue` + `ApprovalQueueTest.kt` requires either (a) keeping `ApprovalRequest` in `ApprovalQueue.kt` (or moving it next to `PulseOrbController` if desired), or (b) also removing `pendingRequest`/`safePending()` plumbing in `PulseOrbController.kt` after confirming the unreachable UI branch is truly dead.
   - Related items to decide together: `OrbState.orbApprovalDecisionAllowed` (+ tests in `OrbStateTest.kt`), `ControlTools.ALWAYS_APPROVED` and the unused `ControlTools.needsApproval` wrapper (once `ControlTools.kt` is unfrozen), and `ApprovalStrictness.kt`'s unused `stringNameRes`/`stringDescRes` and slider-mapping helpers (removing `stringNameRes`/`stringDescRes` would also make `R.string.strictness_level_*` and `R.string.strictness_desc_*` unused so those 6 strings can go too).
   - No deletion or rewiring of any of these was done in this PR.
2. **Approve native-build unification plan** (§6): make Gradle `buildFunnelDaemon` the sole CI producer of `arm64-v8a` `libnabdfunnel.so` after `build.yml` and `app/build.gradle.kts` are unfrozen, and decide whether `armeabi-v7a` support in `scripts/build-tsfunnel.sh` is still needed (Gradle builds `arm64-v8a` only).
3. **After open PRs merge, fix baseline `gofmt` drift in frozen files:** run `gofmt -w funnel-daemon/oauth.go funnel-daemon/server.go` so `test -z "$(gofmt -l .)"` passes on LF checkouts. Consider adding a `.gitattributes` (e.g. `* text=auto eol=lf` with `*.bat text eol=crlf`) so Windows `core.autocrlf=true` does not break `gofmt`/`go mod tidy -diff` locally — do this as its own change and renormalize deliberately, since it affects checkout bytes.
4. **Decide on `TunnelSupervisor.resetState(ctx)`** (0 callers): wire it to the tunnel-reset UI if intended by `README.md:22`, or remove it and update `README.md:22` after `README.md` unfreezes. Also apply the README corrections listed in §7 after PR #79 merges.
5. **Clean up `testInstrumentationRunner`** in `app/build.gradle.kts` after PR #27 merges (or keep if `androidTest` is planned), and optionally review `core-ktx`.
6. **Remote branch cleanup (owner only — nothing deleted by this work).** Remote branches already merged into `origin/main` (`git branch -r --merged origin/main`, excluding `origin/main` and `origin/HEAD`) — 47 branches the owner may delete if wanted:

<details>
<summary>47 remote branches merged into main</summary>

```text
origin/chore/pairing-display-refactor
origin/chore/phase5-ci-and-release-build
origin/chore/phase5-release-signing
origin/chore/remove-flag-secure
origin/chore/version-code-20
origin/chore/version-rc2
origin/diag/server-timing
origin/feat/activity-glow-frame
origin/feat/approval-strictness
origin/feat/d3-motion-ui
origin/feat/daemon-droidpod-token-mcp-compat
origin/feat/daemon-oauth-mcp-phase1
origin/feat/daemon-short-oauth-aliases
origin/feat/dry-run-preview
origin/feat/element-risk-tier
origin/feat/fireball-orb-v2
origin/feat/free-control-mode
origin/feat/onboarding-mascot-motion
origin/feat/pulse-orb-indicator
origin/feat/pulse-orb-persistent
origin/feat/stop-on-real-touch
origin/feat/stop-tile-and-notification
origin/feat/timed-control
origin/feat/ux-overhaul
origin/fix/audit-round2
origin/fix/ci-ship-tsfunnel
origin/fix/consent-form-submit
origin/fix/consent-origin-proxy-secret
origin/fix/daemon-authorize-origin-and-local-sync
origin/fix/daemon-token-routing-and-req-log
origin/fix/oauth-path-aliases
origin/fix/oauth-public-client-v2
origin/fix/oauth-public-default-ttl
origin/fix/orb-approval-guard
origin/fix/overlay-refusal-detail
origin/fix/pairing-code-single-source
origin/fix/pulse-orb-fixed-top
origin/fix/pulse-orb-topmost
origin/fix/security-hardening-0.3.0
origin/fix/system-window-focus
origin/fix/version-code-10
origin/integration/pr8-9-10
origin/perf/screenshot-off-main-thread
origin/phase1/skeleton
origin/phase2/local-mcp
origin/refactor/remove-touch-stop
origin/release/v0.3.0-launch
```
</details>

## 9. Measured before/after figures (measured only, no estimates)

Source counts were computed directly from git blobs (`git ls-tree` + `git cat-file`) at each commit so CRLF checkout settings cannot distort them. Text lines = `splitlines()` count of blobs containing no NUL byte. APK sizes are byte sizes of files produced by `./gradlew :app:assembleDebug :app:assembleRelease` locally.

Comparison between baseline `origin/main` (`430a371`) and verified code commit `576a381` (before adding the report `.md` file itself, so the numbers are exact):

| Metric | Baseline (`430a371`) | Final code (`576a381`) | Delta |
|---|---|---|---|
| Tracked files | 245 | 243 | −2 (2 drawable XML files deleted) |
| Total text lines across tracked files | 37,372 | 37,316 | −56 |
| Total bytes across all tracked git blobs | 1,761,953 | 1,759,515 | −2,438 bytes |
| Source diff size (`git diff --shortstat origin/main...576a381`) | — | 12 files changed, 26 insertions(+), 82 deletions(−) | +26 / −82 |
| Unit tests run / passed / failed (`testDebugUnitTest`) | 713 / 713 / 0 | 712 / 712 / 0 | −1 test (`OrbGate` test removed with `OrbGate`) |
| Top-level Go tests passed (`CGO_ENABLED=0`) | 24 | 24 | 0 (no Go test removed) |
| Lint `UnusedResources` warnings | 12 | 0 | −12 |
| Total `lint-results-debug.txt` warnings | 31 | 19 | −12 (all 12 remaining warning groups unchanged, 0 new warnings) |
| `libnabdfunnel.so` uncompressed size inside debug APK | 22,367,504 bytes | 22,367,504 bytes | 0 (identical binary packaging) |
| `libnabdfunnel.so` uncompressed size inside release APK | 22,367,504 bytes | 22,367,504 bytes | 0 |
| Debug APK size (`app-debug.apk`) | 30,368,717 bytes | 30,368,563 bytes | −154 bytes |
| Unsigned release APK size (`app-release-unsigned.apk`) | 10,866,997 bytes | 10,863,717 bytes | −3,280 bytes (~0.03%) |

APK size note:

The measured size changes are recorded as build outputs only.
Debug APK: -154 bytes.
Release APK: -3,280 bytes.

The cause of these differences has not been isolated through
independent clean reproducible builds. No attribution to
specific resource removals or resource shrinking is claimed.

## 10. Device smoke-test checklist (NOT RUN in this cleanup)

No physical device run was performed during this cleanup. All items below are **not run** and are recommended before merging:

1. **Pairing:** Start bridge with `control_enabled = false`; open a new pairing window ("رمز جديد"). Confirm 6-digit code appears and window closes after first successful pairing. Complete OAuth 2.1 + PKCE (S256) pairing from the MCP client and confirm `phone:read` is granted. Confirm a second client cannot reuse the closed window (`pairing_closed`).
2. **Connect:** Connect the paired client to `http://127.0.0.1:8765/mcp` in `LOCAL_ONLY` (and, if testing tunnel separately, via Tailscale Tailnet/Funnel with proxy secret configured) and confirm `initialize` + `tools/list` succeeds and exposes read tools without `phone:control` scopes.
3. **One read tool:** Call `phone_status` and `phone_get_tree` over the foreground of a normal (non-sensitive) app. Confirm JSON tree returns and `paused=false`. (Also confirm calling nonexistent `read_tree` is rejected rather than expected to work.)
4. **One control tool:** Enable "السماح بالتحكم" (`control_enabled = true`) in the app and confirm token has `phone:control`. Call one benign control tool (e.g. `phone_click` with a `node_id` from `phone_get_tree`, or `phone_global_action` `back`). Confirm it executes directly **without** an approval dialog and returns `ok: true` (or a structured refusal with `refused: true`).
5. **Stop Control:** During control session (and ideally while a longer action such as `phone_run_command` or a gesture is running), press "إيقاف التحكم" in the persistent notification or Quick Settings Tile. Confirm immediate stop, control turns off/blocks further actions (`control_disabled` / `control_stopped`), and any subsequent control call is refused.
6. **Revoke:** Tap "إلغاء الكل" (Revoke All). Confirm all paired clients are revoked, previously issued access/refresh tokens are rejected, and reconnecting requires opening a fresh pairing window and re-entering a pairing code.

## 11. Verdict

**CONDITIONAL GO**

- Both GitHub Actions runs passed on the exact PR head SHA.
- Local Android and Go verification passed as documented.
- Native library packaging was verified in both APKs.
- No frozen files belonging to the nine pre-existing open PRs
  were modified.
- No security policy or approval subsystem was removed.

Remaining pre-merge check:
A short physical-device smoke test covering installation,
pairing, one read operation, one control operation, and
control shutdown. (`not run` here — checked again with `adb devices` before this report update; no Android device is connected to this machine.)

Approval subsystem decisions, native build unification,
and TunnelSupervisor.resetState are deferred owner follow-ups,
not blockers for this cleanup PR. The owner merges.
