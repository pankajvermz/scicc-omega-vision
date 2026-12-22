# Room entities / DAO
-keep class com.scicc.omega.vision.data.** { *; }

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ML Kit ships its own consumer rules; keep annotations
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
