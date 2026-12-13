# Phase 1 spec — skeleton + accessibility read path

Branch: phase1/skeleton (base: main 35d1699)
Working name: NabdPhone, package: com.amnabd.nabdphone
Transport decision: Tailscale Funnel (later phase). This phase: NO network server, NO MCP, NO control actions.

## Deliverables
1. Gradle Android project (Kotlin, minSdk 28, targetSdk 36, compileSdk 36), single module `app`.
   - Use versions that resolve from mavenCentral/google. No exotic dependencies.
   - gradle wrapper included if possible; otherwise document required Gradle version.
2. MainActivity: Arabic-first RTL UI (Compose or Views — prefer Views+Material3 to keep deps light; justify choice in README).
   - Shows: app name, accessibility service status (enabled/disabled), button opening accessibility settings,
     sensitive-guard toggle persisted in SharedPreferences, pause toggle persisted.
   - Pulse identity: warm paper background, dark ink-green, amber accent (hex values in README).
3. PhoneAccessibilityService:
   - accessibility_service_config.xml: canRetrieveWindowContent, canTakeScreenshot, canPerformGestures=false for now.
   - ScreenTree: serialize active window node tree to JSON (class, text, contentDescription, bounds, clickable, editable, focused, password flag). Password node text MUST be redacted.
   - Screenshot: takeScreenshot API -> JPEG base64 with max width param.
   - SensitiveApps guard: default package list (password managers, authenticators, wallets/banking) + user-editable additions stored in prefs; when foreground package is sensitive and guard on, tree/screenshot return a structured refusal, never content.
4. Unit tests (JVM, no device): guard matching (exact + prefix), password redaction in tree serialization (pure function over a node model), pause/guard pref defaults (guard ON, pause OFF by default).
5. README: build instructions, architecture, what is NOT in this phase, security notes.
6. GitHub Actions workflow: build debug APK + run unit tests on push/PR (ubuntu, JDK 17, android-actions/setup-android or equivalent).

## Hard rules
- Fail closed: guard on by default; sensitive foreground => refusal; password text never serialized.
- No INTERNET permission in this phase. No cleartext. allowBackup=false.
- No copied code from DroidPod; write original code. Generic Android APIs only.
- Commit on phase1/skeleton with clear messages. Do not push (no credentials).

## Verification gate (Muse, after return)
- Read full diff; run unit tests if toolchain allows locally, else rely on CI workflow correctness + static review, stated honestly.
- Check manifest permissions and guard defaults in code.
