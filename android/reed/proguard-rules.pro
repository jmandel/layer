# Reed R8 rules
-keepattributes SourceFile,LineNumberTable
-keep class dev.mandel.layer.reed.ReedApp { *; }
-keep class dev.mandel.layer.reed.MainActivity { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
