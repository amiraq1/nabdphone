# NabdPhone - R8 rules (release)
#
# No blanket -keep on com.amnabd.nabdphone.**
# - Manifest components: kept by AAPT2-generated rules.
# - JSON: org.json with manual key access (incl. assets/maps/*.json).
# - Native: no JNI; libnabdfunnel.so runs as a child process.
#
# Revisit if you add: reflection, JNI, reflective serialization,
# or @JavascriptInterface.

# Keep line numbers so release crashes can be traced.
-keepattributes SourceFile,LineNumberTable

# Hide original source file names; retrace restores them via mapping.txt.
-renamesourcefileattribute SourceFile
