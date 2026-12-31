# Scroll R8 rules
-keepattributes SourceFile,LineNumberTable
-keep class dev.mandel.layer.scroll.ScrollApp { *; }
-keep class dev.mandel.layer.scroll.MainActivity { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
