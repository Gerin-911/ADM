# SQLCipher and Room rule: Keep net.zetetic native database classes and Room database implementations
-keep class net.zetetic.database.** { *; }
-keep class * extends androidx.room.RoomDatabase
