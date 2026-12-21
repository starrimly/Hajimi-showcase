# Hajimi Release R8 / ProGuard Hardening Rules

# Strip debug/verbose/info logs completely in Release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Preserve Kotlin metadata & kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep,includedescriptorclasses class com.starrim.andriodhajimi.**$$serializer { *; }
-keepclassmembers class com.starrim.andriodhajimi.** {
    *** Companion;
}
-keepclasseswithmembers class com.starrim.andriodhajimi.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Room & SQLCipher native JNI hooks
-keep class net.zetetic.database.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn net.zetetic.database.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# WorkManager Workers & Glance AppWidget ActionCallbacks
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * implements androidx.glance.appwidget.action.ActionCallback {
    public <init>();
}
-keep class com.starrim.andriodhajimi.QuotaGlanceWidgetReceiver { *; }
-keep class com.starrim.andriodhajimi.QuotaGlanceWidget { *; }

# Keep AndroidX Security Crypto / Tink keyset protos
-keep class com.google.crypto.tink.shaded.protobuf.** { *; }
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
