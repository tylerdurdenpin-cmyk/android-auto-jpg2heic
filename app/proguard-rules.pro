# ProGuard / R8 rules для release-сборки с минификацией

# === Hilt / Dagger ===
-keep class dagger.hilt.** { *; }
-dontwarn dagger.hilt.**
-keep class com.lxp.photocompressor.** { *; }
-keep class * extends androidx.work.ListenableWorker { <init>(...); }
-keep class * extends androidx.work.Worker { <init>(...); }

# === Room ===
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**
-keep @androidx.room.Entity class *
-keepclassmembers class * { @androidx.room.* *; }

# === HeifWriter (использует рефлексию для EncoderPreference) ===
-keep class androidx.heifwriter.** { *; }
-dontwarn androidx.heifwriter.**

# === ExifInterface ===
-keep class androidx.exifinterface.media.** { *; }
-dontwarn androidx.exifinterface.media.**

# === Kotlin coroutines ===
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }

# === WorkManager ===
-keep class androidx.work.** { *; }
-dontwarn androidx.work.**

# === Compose (BOM управляет версиями, но R8 может ругаться) ===
-dontwarn androidx.compose.**

# === DataStore ===
-keep class androidx.datastore.** { *; }
-dontwarn androidx.datastore.**

# === AndroidX core ===
-dontwarn android.support.**
-dontwarn androidx.**

# === Наш код: не трогать публичные API моделей ===
-keep class com.lxp.photocompressor.data.db.** { *; }
-keep class com.lxp.photocompressor.data.prefs.** { *; }
-keep class com.lxp.photocompressor.media.** { *; }
-keep class com.lxp.photocompressor.work.** { *; }