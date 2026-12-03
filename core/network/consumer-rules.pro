# OkHttp ProGuard Rules
# Documentation: https://square.github.io/okhttp/features/proguard/

# Prevent warnings for optional platform TLS/SSL providers and internal platform classes referenced by OkHttp.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
