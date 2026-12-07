# Keep kotlinx.serialization models & generated serializers across all packages
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class app.shadetube.android.** {
    @kotlinx.serialization.Serializable <fields>;
}
-keep,includedescriptorclasses @kotlinx.serialization.Serializable class app.shadetube.android.** { *; }
-keepclassmembers @kotlinx.serialization.Serializable class app.shadetube.android.** {
    *** Companion;
}
-keepclasseswithmembers @kotlinx.serialization.Serializable class app.shadetube.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.shadetube.android.model.** { *; }
-keepclassmembers class app.shadetube.android.model.** {
    *** Companion;
}
-keepclasseswithmembers class app.shadetube.android.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <methods>;
}

# Room Database & Entities
-keep class app.shadetube.android.db.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# OkHttp / Okio / Coroutines / Coil / Media3
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn java.lang.invoke.**
-keep class androidx.media3.** { *; }
-keep class androidx.mediarouter.** { *; }
-keep class coil3.** { *; }
