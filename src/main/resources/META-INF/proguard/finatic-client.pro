# Consumer R8/ProGuard rules for the Finatic Kotlin client. R8 reads them from the jar.
# Models are (de)serialized by Moshi's reflective KotlinJsonAdapterFactory, which needs their
# constructors, properties, parameter names and Kotlin metadata at runtime. Moshi and moshi-kotlin
# ship their own rules (kotlin.Metadata and Moshi internals); these cover this library's classes.
-keep class dev.finatic.client.models.** { *; }
-keepclassmembers enum dev.finatic.client.models.** { *; }
-keep class dev.finatic.client.infrastructure.** { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
