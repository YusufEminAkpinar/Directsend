# DirectSend Proguard Keep Rules

# Keep ZXing QR Code Scanner
-keep class com.google.zxing.** { *; }

# Keep Apache Commons Compress (TAR processing)
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.objectweb.asm.**
-dontwarn org.tukaani.xz.**

# Keep Google Play Billing Library
-keep class com.android.billingclient.** { *; }

# Keep Google Mobile Ads / AdMob
-keep class com.google.android.gms.ads.** { *; }

# Keep AndroidX Startup
-keep class androidx.startup.** { *; }
-keep class * implements androidx.startup.Initializer { *; }

# Keep WorkManager & Room Database (used transitively by AdMob)
-keep class androidx.work.** { *; }
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class androidx.work.impl.WorkDatabase { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }