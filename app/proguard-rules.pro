# Keep DeviceAdminReceiver entry point instantiated by Android framework
-keep class com.netlock.app.dpc.NetLockDeviceAdminReceiver { *; }

# Keep kotlinx.serialization models and generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.netlock.app.model.** { *; }
-keep,includedescriptorclasses class com.netlock.app.model.**$$serializer { *; }
-keepclassmembers class com.netlock.app.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.netlock.app.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
