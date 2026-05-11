# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.

# Preserve annotations & metadata used by reflection-driven libs (Hilt, Serialization, Compose).
-keepattributes *Annotation*
-keepattributes InnerClasses
-keepattributes Signature
-keepattributes EnclosingMethod
-keepattributes RuntimeVisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations
-keepattributes RuntimeVisibleTypeAnnotations

# ---------- kotlinx.serialization ----------
# https://github.com/Kotlin/kotlinx.serialization#android
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep generated $$serializer companions for every @Serializable class.
-keepclasseswithmembers class **$$serializer {
    *;
}
-keepclassmembers class ** {
    *** Companion;
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Application's @Serializable navigation destinations — registered via SerializersModule polymorphic block.
-keep class com.debanshu777.popp.navigation.** { *; }

# ---------- Hilt / Dagger ----------
# Hilt's Gradle plugin contributes most rules; keep its runtime + entry points defensively.
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.* { *; }
-keep @dagger.hilt.android.HiltAndroidApp class * { *; }
-keep @dagger.hilt.android.AndroidEntryPoint class * { *; }
-keepclasseswithmembernames class * {
    @javax.inject.* <methods>;
    @javax.inject.* <fields>;
    @javax.inject.* <init>(...);
}

# ---------- Navigation 3 (alpha) ----------
-keep class androidx.navigation3.** { *; }
-dontwarn androidx.navigation3.**

# ---------- CameraX ----------
# CameraX is largely R8-safe, but reflection-driven extension classes can be stripped.
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# ---------- Compose / Material3 ----------
# BOM-managed libs ship rules; this is a defensive catch-all for tooling-only attributes.
-dontwarn androidx.compose.**

# Strip Log.v/d/i in release.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
