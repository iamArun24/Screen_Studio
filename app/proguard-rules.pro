# Studio Camera R8 / ProGuard rules

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.studio.camera.**$$serializer { *; }
-keepclassmembers class com.studio.camera.** {
    *** Companion;
}
-keepclasseswithmembers class com.studio.camera.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep protocol & capability data models
-keep class com.studio.camera.transport.** { *; }
-keep class com.studio.camera.camera.** { *; }
-keep class com.studio.camera.storage.** { *; }

# CameraX & Camera2 interop
-keep class androidx.camera.** { *; }

# ZXing
-keep class com.google.zxing.** { *; }
