# Quell Browser — Conservative R8 shrinking rules
# Shrinks dead code from AndroidX, Media3, GMS, Guava, Kotlin stdlib without obfuscating
# stack traces or breaking JNI/reflection/WebAuthn/GeckoView/Media3 contracts.

-dontobfuscate
-allowaccessmodification
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable

# Keep all Quell Browser classes & JNI entry points intact
-keep class org.quell.browser.** { *; }

# Keep GeckoView, Gecko core JNI, ZygotePreload, Media3 HLS player, and WebAuthn/FIDO2
-keep class org.mozilla.gecko.process.** { *; }
-keep class org.mozilla.gecko.media.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-keep class com.google.android.gms.fido.** { *; }
-keep class com.google.android.gms.common.GoogleApiAvailabilityLight { *; }
-keep class com.google.android.gms.common.api.GoogleApiActivity { *; }
-keep class com.google.android.gms.tasks.Task { *; }
-keep class androidx.media3.exoplayer.hls.** { *; }

# Suppress harmless missing-class warnings for optional compile-time/desktop annotations
-dontwarn org.mozilla.**
-dontwarn com.google.android.gms.**
-dontwarn androidx.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn org.yaml.snakeyaml.**
-dontwarn com.google.common.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn sun.misc.Unsafe
-dontwarn java.lang.invoke.StringConcatFactory
