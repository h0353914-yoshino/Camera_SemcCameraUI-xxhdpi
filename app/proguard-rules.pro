# R8 配置：取代 d8 做 dex，利用 R8 保留 BUILD 可見性註解
# 優化（非原版行為）：開啟 shrink 與 optimize，移除函式庫未使用的類別；不做混淆
-dontobfuscate

# 保留所有屬性
-keepattributes *Annotation*
-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations,RuntimeInvisibleParameterAnnotations
-keepattributes AnnotationDefault
-keepattributes SourceFile,LineNumberTable
-keepattributes InnerClasses,EnclosingMethod,Signature
-keepattributes Exceptions,Deprecated,Synthetic,MethodParameters

# 抑制缺失類型警告
-dontwarn java.awt.**
-dontwarn java.awt.image.**
-dontwarn java.awt.color.**
-dontwarn javax.imageio.**
-dontwarn org.apache.commons.imaging.ImagingOpException

# App 本體與原廠介面大量使用反射、JNI 與 XML 參照，整包保留
-keep class com.sonyericsson.** { *; }
-keep class com.sonymobile.** { *; }
-keep class com.duolingo.** { *; }
-keep class com.google.android.** { *; }
-keep class org.apache.commons.imaging.** { *; }
# preference／fragment／view 會由 XML 以類別名稱建立
-keep class android.support.v7.preference.** { *; }
-keep class android.support.v14.preference.** { *; }
# gson 以反射建立物件
-keep class com.google.gson.** { *; }