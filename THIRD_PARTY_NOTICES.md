# Third-Party Notices — NabdPhone

This document records third-party dependencies bundled in NabdPhone public builds,
including copyleft notices and source-availability / relinking provisions.

---

## 1. `libadb-android` (pinned: `3.1.1`)
- **Coordinates:** `com.github.MuntashirAkon:libadb-android:3.1.1` (JitPack)
- **Upstream:** https://github.com/MuntashirAkon/libadb-android
- **License:** Dual-licensed under **GNU General Public License v3.0 or later (GPL-3.0-or-later)** OR **Apache License, Version 2.0 (Apache-2.0)** (Java library).
- **Selected terms:** Apache-2.0 for the `libadb-android` Java layer; see Section 2 for the bundled native SPAKE2 component.

## 2. `libspake2.so` / `spake2-android` (pinned: `2.2.1`, transitive of `libadb-android:3.1.1`)
- **Coordinates:** `com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1` (JitPack)
- **Component:** Native shared library `libspake2.so` (JNI-linked for Android 11+ Wireless debugging SPAKE2 pairing).
- **License:** **GNU Lesser General Public License v3.0 (LGPL-3.0)**.
- **Source availability & relinking provision (LGPL-3.0):**
  - Corresponding source code for `libspake2.so` / `spake2-java` and the NabdPhone build scripts are made available alongside every public release at the NabdPhone repository (`https://github.com/amiraq1/nabdphone`) and via upstream `libadb-android` / `spake2-java` tags.
  - Because `libspake2.so` is packaged as a dynamically loaded JNI shared library (`useLegacyPackaging = true` / uncompressed native `.so` in the APK), users can inspect, rebuild, and replace `libspake2.so` in the APK and re-sign with their own key in accordance with LGPL-3.0 Section 4.

## 3. `conscrypt-android` (pinned: `2.5.3`)
- **Coordinates:** `org.conscrypt:conscrypt-android:2.5.3` (Maven Central)
- **Upstream:** https://github.com/google/conscrypt
- **License:** **Apache License, Version 2.0 (Apache-2.0)**.
- **Role:** Provides `org.conscrypt.Conscrypt.exportKeyingMaterial` and TLS 1.3 client authentication with `AndroidKeyStore` keys on Android 16+.
