# NabdPhone — D3 Motion UI Spec

Status: ready to implement. UI/motion only. No behavior, security, pairing,
control, tunnel, or protocol change is authorized by this spec.

## 0. Ground rules

- Base: `main` at `e172d14` (verify before branching; stop and report if the
  base differs). Branch: `feat/d3-motion-ui`. Open a PR for owner approval.
  Do not merge.
- If PR #8/#9 (Funnel) merge first, rebase onto the new main and say so in
  the PR. Do not stack on an unmerged PR branch.
- Stack is Views + Material3 (no Compose). Do not migrate to Compose.
- No new dependencies. No `androidx.dynamicanimation`. Implement the small
  spring integrator in-repo (section 2) on framework APIs only
  (`Choreographer` or `ValueAnimator` frame callbacks).
- Animation is a projection of existing state, never a source of truth.
  Existing refresh functions (`refreshBridgeUi`, `refreshPairingUi`,
  `refreshTunnelUi`, `refreshClients`, `showPendingApproval`) keep deciding
  what is true; motion code only animates between values they set.
- Fail closed, unchanged: approval decisions, timeouts, pairing expiry and
  single-use, sensitive-clipboard flag, guard, pause, revoke, and
  `FLAG_SECURE` absence must behave exactly as on base. If an animation
  cannot run, the UI must land instantly on the correct final state.
- Respect reduced motion: if `Settings.Global.ANIMATOR_DURATION_SCALE == 0`
  (or animator duration scale is 0), skip all springs and set final values
  immediately. TalkBack users must lose no action (section 5).
- RTL first. The layout is `layoutDirection=rtl`; every animation must be
  correct in RTL and with font scale 1.3. Touch targets stay >= 48dp.
- Brand tokens stay NabdPhone's, not D3's dark/blue theme:
  paper `#F3EDE0`, card `#FFFCF6`, ink `#2F4F3F`, accent amber `#C88A2B`,
  muted `#506057`, stroke `#D9D2C4`. Amber is the single hero accent.
  No purple, no glow, no gradients.

## 1. Files in scope

Allowed to change:

- `app/src/main/java/com/amnabd/nabdphone/MainActivity.kt` (wiring only)
- `app/src/main/java/com/amnabd/nabdphone/ControlIndicator.kt` (entrance only)
- `app/src/main/res/layout/activity_main.xml`
- `app/src/main/res/values/colors.xml`, `themes.xml`
- `app/src/main/res/values/strings_motion.xml` (new, motion-only strings)
- `app/src/main/java/com/amnabd/nabdphone/motion/Motion.kt` (new)
- `app/src/main/java/com/amnabd/nabdphone/motion/HoldToConfirm.kt` (new, pure logic + view helper)
- `app/src/test/java/com/amnabd/nabdphone/MotionTest.kt` (new)
- `app/src/test/java/com/amnabd/nabdphone/HoldToConfirmTest.kt` (new)
- `docs/D3-MOTION-UI-SPEC.md` (this file, committed as-is)

Forbidden to change (any diff here fails review): everything else, in
particular `ControlPolicy.kt`, `ApprovalGate.kt`, `ApprovalQueue.kt`,
`Pairing*.kt`, `OAuth*.kt`, `Tunnel*.kt`, `LocalServer.kt`, `Http*.kt`,
`SensitiveApps.kt`, `Prefs.kt`, `AndroidManifest.xml`, `app/build.gradle.kts`,
CI workflows, and all existing tests.

## 2. Motion foundation — `motion/Motion.kt`

Port the D3 Motion Pro spring model (pure math, inspected source):

- Presets (stiffness k, damping c, mass 1) and Android damping ratio
  `zeta = c / (2*sqrt(k))`, documented in code:
  - `follow` 900/50, zeta 0.83 — pointer/drag tracking
  - `settle` 280/22, zeta 0.66 — landing on a value, one subtle overshoot
  - `soft`   260/24, zeta 0.74 — large surfaces, layout morphs
  - `lead`   620/36, zeta 0.72 — leading edge of a stretch
  - `trail`  190/19, zeta 0.69 — trailing edge of a stretch
  - `pop`    520/16, zeta 0.35 — icon/badge pop on selection
  - `fade`   420/32, zeta 0.78 — crossfades
- `SpringValue(initial, preset)`: semi-implicit Euler with sub-stepping at
  120 Hz exactly like the reference (`steps = ceil(dt / (1/120))`),
  `setTarget`, `snap`, `isSettled(eps=0.001)`. Pure Kotlin, no Android
  imports, so it is unit-testable on the JVM.
  - Fix the reference bug: presets are immutable; `setTarget` with an
    override preset must copy values, never mutate the shared preset.
- `SpringAnimator`: drives one or more `SpringValue`s from frame callbacks,
  calls `onUpdate` per frame, stops itself when all values settle, and has
  an idempotent `cancel()`. Ownership: `MainActivity` creates animators in
  `onCreate`/on demand, cancels every one in `onPause`, and snaps views to
  their targets on cancel so no view is left mid-state. No animator may
  outlive the activity or hold a view reference after `onDestroy`.
- `Motion.reducedMotion(context): Boolean` — the single gate every recipe
  checks first.
- Crossfade rule (D3 `xswap`): never hard-swap text/icon at a threshold;
  layer old and new and crossfade alpha (with optional 4dp blur where the
  platform allows; alpha alone is acceptable). No `Math.random`, no
  wall-clock-dependent visual state.

Concentric radii (D3 rule `inner = max(4, outer - padding)`):

- Cards: corner radius 28dp, inner padding 16dp, inner elements radius 12dp.
- Buttons stay pill-shaped (Material default) inside cards.
- Status pill (section 3.1) is fully rounded.

## 3. Recipes mapped to existing views

### 3.1 Status island (Morph Island) — new view `statusPill`

- A pill under the app title showing one derived state, crossfading and
  spring-morphing its width (`soft`) between states. Text and dot color:
  - accessibility off -> "إمكانية الوصول متوقفة", amber dot
  - bridge stopped -> "الجسر متوقف", muted dot
  - bridge running -> "متصل الآن", green dot `#2E7D5B`
  - paused -> "متوقف مؤقتاً", amber dot
  - approval pending -> "بانتظار موافقتك", amber dot, gentle `pop` on entry
- State derivation reads the same sources the refresh functions already use
  (accessibility enabled, `LocalServer.running`, `Prefs.pauseOn`,
  `ApprovalGate.queue.pending()`). It must not introduce a new state store.
  Priority when several hold: approval pending > paused > accessibility
  off > bridge state. Document the priority in code and test it as a pure
  function `statusPillState(...)` in `Motion.kt` (inputs as booleans).
- `accessibilityLiveRegion="polite"` on the pill text; width animation must
  not clip text at font scale 1.3 (measure target width from the laid-out
  text, animate between measured widths).

### 3.2 Copy buttons (Copy recipe) — `copyMcpUrl`, `copyPairingCode`, `copySetupPrompt`, `copyTunnelUrl`

- On tap: existing clipboard behavior runs unchanged first (including the
  sensitive flag for the pairing code). Then the button label crossfades to
  "تم النسخ ✓" with a `pop` scale (0.96 -> 1), and reverts after 1600 ms.
- Rapid re-taps restart the 1600 ms timer; leaving the screen cancels the
  revert timer. The Toast may stay or go, but say which in the PR; do not
  show both a toast and an in-button confirmation for the same tap.
- If clipboard copy throws, no success state may be shown.

### 3.3 Pairing code digits (Odometer recipe) — `pairingCode`

- Replace the single `TextView` with six digit cells (LTR row, tabular
  figures, same 36sp bold ink). On a new valid code (rotate / first show),
  each digit rolls in with translateY + alpha, staggered 35 ms per digit,
  `settle` preset. On expiry/hidden state, cells show "•" with a `fade`
  crossfade, no roll.
- The code value, expiry countdown text, and single-use semantics are
  untouched. The digits must never be written to logcat or the operation
  log. Screen readers read the code as one unit: set a single
  `contentDescription` on the row and mark cells not important for
  accessibility.

### 3.4 Bridge toggle (Loading -> Success) — `toggleBridge`, `togglePause`

- Press feedback: scale 0.98 on press, `pop` back on release.
- Label changes crossfade (`fade`) instead of hard-swapping, driven only by
  the real state in `refreshBridgeUi`. Never show a success state before the
  underlying state actually changed; if start fails, the existing error
  text path wins and no success animation plays.

### 3.5 Hold-to-confirm (Hold recipe) — `revokeAllButton`

- Replace the tap-opens-dialog flow with: press and hold 1000 ms while a
  progress ring/bar fills around/under the button (amber -> red `#9B2226`
  in the last 200 ms). Release early: progress springs back (`settle`),
  nothing is revoked. Complete: run the exact existing revoke path once,
  then the existing toast. Completion must fire at most once per hold.
- Pure logic in `HoldToConfirm.kt`: a small state machine
  (Idle -> Holding(progress) -> Completed | Cancelled) with time injected,
  unit-tested without Android views.
- Accessibility: TalkBack / switch access must still be able to revoke.
  Provide a custom accessibility action (or long-press) that opens the
  existing confirmation dialog with the same positive/negative semantics.
  The dialog code path stays for that route.
- Haptics: one short tick at hold start and at completion
  (`HapticFeedbackConstants`), none during progress.

### 3.6 Approval dialog entrance — `showPendingApproval`

- Dialog window enters with scale 0.96 -> 1 (`soft`) + alpha fade.
  Approve/deny buttons get press `pop` only.
- Hard limits: animation must not delay button availability, must not
  extend or shorten any approval timeout, must not change which button is
  default/focused, and dismissal/decision code paths are byte-identical in
  behavior. If the request expires mid-entrance, the dialog dismisses
  exactly as on base.

### 3.7 Clients list + operation log

- Client rows fade/slide in with 45 ms stagger, capped at the first 8 rows;
  later rows appear instantly. Re-refresh must not re-animate unchanged
  rows (animate only when the client id set changes).
- `opsLog`: no animation. Log readability wins.

### 3.8 Control indicator entrance — `ControlIndicator.kt`

- The overlay bar slides/fades in (`soft`, translateY -16dp -> 0) and the
  label crossfades when the tool name changes. Pause button behavior,
  4 s auto-hide, window type/flags, and best-effort failure handling are
  unchanged. The bar must be fully visible and tappable within 150 ms of
  `show()` even if animation is interrupted. No looping/pulsing animation
  on the indicator; it is a safety surface, not decoration.

### Explicitly not in scope

Magnetic button (no pointer on touch), jelly slider (no slider in the app),
goo menu, cursor refine, MP4 export hook, dark theme, Compose migration,
new screens, icon/launcher changes.

## 4. Tests that must exist when it returns

Unit tests (JVM, production code through real interfaces, no copied logic):

- `MotionTest`: every preset settles to target within 2 s of simulated
  120 Hz steps; `pop` overshoots, `follow` does not overshoot beyond 1%;
  override preset does not mutate the shared preset; `snap` zeroes velocity;
  `statusPillState` priority table (all input combinations).
- `HoldToConfirmTest`: early release cancels and never completes; full hold
  completes exactly once; re-press after cancel starts from zero; progress
  is monotonic while holding.
- Existing suite must pass unmodified. No existing test may be edited.

Gates (raw output in the PR, same commit):

```bash
./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

CI "Android verification" green on the PR commit. Muse re-runs and reads
the full diff before delivery; a green claim without raw output is rejected.

## 5. Device checklist (owner runs, results reported before merge)

1. Status pill morphs through: accessibility off -> on, bridge start/stop,
   pause/resume, approval pending.
2. Copy each of the four copy buttons; label confirms and reverts; pairing
   code copy still hides from clipboard preview.
3. Rotate pairing code: digits roll; let it expire: cells fade to dots;
   countdown text unchanged.
4. Revoke All: early release cancels (clients intact); full hold revokes
   once; TalkBack route still revokes via dialog.
5. Approval dialog: approve and deny both work during entrance animation;
   timeout behavior unchanged.
6. Control indicator appears promptly, Pause works, auto-hide unchanged.
7. Animator duration scale = 0 (developer options): everything lands
   instantly in correct final states, all actions still work.
8. Font scale 1.3 + RTL: no clipped pill text, no overlapping rows.
9. Rotate / background the app mid-animation: no stuck half-states, no crash.

## 6. Delivery report required from opencode

- Base commit and head commit, branch name, PR link, files changed.
- Raw gate output (tests, lint, assemble) for the head commit.
- Which recipes landed, which were dropped and why.
- Explicit statement: no forbidden file changed; no behavior/security
  semantics changed; what remains unproven until device testing.
