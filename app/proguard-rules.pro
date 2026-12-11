# Keep sr25519 / merlin crypto (reflection-free but keep classes intact)
-keep class dev.sublab.** { *; }
-dontwarn dev.sublab.**

# Bouncy Castle
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class com.flop.airdrop.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.flop.airdrop.**$$serializer { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
