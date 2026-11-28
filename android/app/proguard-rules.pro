-keep class com.fev.cev.nativecore.NativeCore { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fev.cev.data.**$$serializer { *; }
-keepclassmembers class com.fev.cev.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.fev.cev.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
