# kotlinx.serialization: Keep @Serializable metadata and companion serializer methods for JSON codec
-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature
-keepclassmembers class * {
    *** Companion;
}
-keepclassmembers class * {
    *** serializer(...);
}

# Room: Preserve generated RoomDatabase implementations and DAO methods
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# SQLCipher: Preserve native net.zetetic database JNI classes required by libsqlcipher.so
-keep class net.zetetic.database.** { *; }
-keep class net.zetetic.sqlcipher.** { *; }

# Tink: Preserve Google Tink crypto primitives and protobuf definitions for key parsing
-keep class com.google.crypto.tink.** { *; }
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}

# WebRTC: Preserve org.webrtc native JNI bridge classes for Stream WebRTC
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Hilt: Preserve Dagger Hilt entry points, aggregated roots, and generated factory bindings
-keep class * implements dagger.hilt.internal.aggregatedroot.UnstableApi
-keep class dagger.hilt.android.internal.migration.HasCustomInject
-keepclassmembers class * {
    @dagger.hilt.android.EntryPoint <methods>;
}
