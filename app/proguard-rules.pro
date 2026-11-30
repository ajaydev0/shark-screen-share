# ---- Screen Share R8 / ProGuard rules ----

# App components are instantiated by the system by name (manifest / accessibility XML).
# R8 keeps manifest-referenced classes, but keep them explicitly to be safe.
-keep class com.shark.screenshare.MainActivity { *; }
-keep class com.shark.screenshare.ScreenCaptureService { *; }
-keep class com.shark.screenshare.RemoteControlService { *; }

# OkHttp / Okio ship their own consumer rules; silence warnings for their optional deps.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep line numbers for readable crash reports, but hide original source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
