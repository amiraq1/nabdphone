# NabdPhone R8 / ProGuard rules (minimal, justified per line)
#
# Verified surfaces (no blanket -keep on com.amnabd.nabdphone.**):
# - No JSON reflection (all org.json calls are manual key lookups/puts).
# - No JNI methods (libnabdfunnel.so is executed as a child process from nativeLibraryDir).
# - commands/ asset maps are parsed manually from assets/maps/*.json via org.json.

# Manifest-declared Android components instantiated by the framework via reflection:
-keep public class com.amnabd.nabdphone.MainActivity { void <init>(); }
-keep public class com.amnabd.nabdphone.BridgeService { void <init>(); }
-keep public class com.amnabd.nabdphone.PhoneAccessibilityService { void <init>(); }
-keep public class com.amnabd.nabdphone.NotificationBridgeService { void <init>(); }
-keep public class com.amnabd.nabdphone.BootReceiver { void <init>(); }
-keep public class com.amnabd.nabdphone.ApprovalReceiver { void <init>(); }

# Preserve line numbers for crash diagnostics without exposing local source paths:
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Phase 1 background display: libadb-android + Conscrypt JNI/reflection targets:
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn io.github.muntashirakon.adb.**
