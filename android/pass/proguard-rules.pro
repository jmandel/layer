# Pass (:pass) R8 rules — Go/gomobile vault JNI and Android Autofill service.
-keepattributes SourceFile,LineNumberTable

# Go/gomobile JNI bridge (vaultcore.aar) — called by native libgojni.so via FindClass/GetMethodID.
-keep class go.** { *; }
-keep class dev.mandel.layer.vault.core.** { *; }

# Autofill service & translucent auth activity.
-keep class dev.mandel.layer.pass.autofill.PassAutofillService { *; }
-keep class dev.mandel.layer.pass.autofill.AutofillAuthActivity { *; }
