# NabdPhone (Phase 1 skeleton)

Android app exposing phone (later MCP). Phase 1: skeleton + accessibility read path only.

## Build
- JDK 17, Android SDK (compileSdk 36)
- `./gradlew :app:assembleDebug`
- Unit tests: `./gradlew :app:testDebugUnitTest`

## Pulse identity
- Warm paper bg: #F3EDE0
- Dark ink-green: #2F4F3F
- Amber accent: #C88A2B

## Not in this phase
No network server, no MCP, no control actions, no internet permission.

## Security
allowBackup=false; sensitive guard ON by default; pause OFF by default; password node text and contentDescription redacted.