# Codes (:totp) R8 rules — Go/gomobile vault JNI and ZXing camera scanner.
-keepattributes SourceFile,LineNumberTable

# Go/gomobile JNI bridge (vaultcore.aar) — called by native libgojni.so via FindClass/GetMethodID.
-keep class go.** { *; }
-keep class dev.mandel.layer.vault.core.** { *; }
