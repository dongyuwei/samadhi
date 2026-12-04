# Minification is disabled for now (matches brook/dsvpn). These rules keep the
# Shizuku UserService contract intact if R8 is ever turned on: Shizuku loads the
# service class by name from our APK and talks to it through generated AIDL stubs.

-keep class io.github.dongyuwei.samadhi.shizuku.PrivilegedService { *; }
-keep class io.github.dongyuwei.samadhi.shizuku.IPrivileged { *; }
-keep class io.github.dongyuwei.samadhi.shizuku.IPrivileged$* { *; }

-keepattributes *Annotation*, InnerClasses, Signature

# kotlinx.serialization
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class io.github.dongyuwei.samadhi.**$$serializer { *; }
-keepclassmembers class io.github.dongyuwei.samadhi.** { *** Companion; }
-keepclasseswithmembers class io.github.dongyuwei.samadhi.** { kotlinx.serialization.KSerializer serializer(...); }
