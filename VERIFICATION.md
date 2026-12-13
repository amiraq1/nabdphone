# Verification — Phase 1 improved

Date: 2026-12-13. Built with JDK 17, Gradle 8.9 and Android SDK 36.

- `./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`: **passed**. 20 JVM tests, 0 failures or errors. Lint: 0 errors, 5 warnings (API 30 screenshot attribute on API 28–29, newer dependencies available, and a legacy backup-rule advisory). Kotlin reports deprecated `AccessibilityNodeInfo.recycle` calls, retained for older Android releases.
- The merged debug manifest has no `android.permission.INTERNET`; backup is disabled and Android 12+ extraction rules exclude app data from cloud backup and device transfer. AndroidX adds an app-specific signature-protected dynamic-receiver permission.
- The debug APK's signature was verified; it is a development build, not a release build signed with the owner's key.
- **Not performed:** running on an Android device/emulator, accessibility-service and screenshot integration tests, visual/accessibility testing, adversarial security review, and verification on OEM-specific Android versions. The sensitive-app list is incomplete; screenshots may include sensitive content. Read the limitations in README before testing.
- No remote push or publishing was performed.
