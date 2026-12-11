# ---- NewPipeExtractor / Rhino（YouTube 签名解密依赖 Rhino 反射）----
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-keep class org.schabi.newpipe.extractor.services.youtube.protos.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn javax.script.**
-dontwarn java.beans.**
-dontwarn javax.annotation.**
-dontwarn com.google.re2j.**
-dontwarn org.jspecify.annotations.**

# ---- Gson 数据模型（字段名与 channels.json 一一对应）----
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod
-keep class com.cctvlive.app.data.model.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# ---- Conscrypt / OkHttp ----
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
