# Layer (:app) R8 rules — Go/gomobile JNI, WorkManager, and manifest components.
-keepattributes SourceFile,LineNumberTable

# Go/gomobile JNI bridge (layercore.aar) — called by native libgojni.so via FindClass/GetMethodID.
-keep class go.** { *; }
-keep class dev.mandel.layer.core.** { *; }

# WorkManager instantiates Worker subclasses by reflection.
-keep class dev.mandel.layer.SyncWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.NightlyBtWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.inference.ModelDownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.feedback.FeedbackSyncWorker { *; }

# Manifest components (explicit safeguard alongside AAPT2 generated rules).
-keep class dev.mandel.layer.LayerApp { *; }
-keep class dev.mandel.layer.LayerProvider { *; }
-keep class dev.mandel.layer.WatchService { *; }
-keep class dev.mandel.layer.BtSyncService { *; }
-keep class dev.mandel.layer.remote.RemoteDoorService { *; }
-keep class dev.mandel.layer.remote.RemoteDoorTileService { *; }
-keep class dev.mandel.layer.remote.PairingNotificationReceiver { *; }
-keep class dev.mandel.layer.NightlyReceiver { *; }
-keep class dev.mandel.layer.inference.InferenceService { *; }
-keep class dev.mandel.layer.inference.ui.AiModelsActivity { *; }
-keep class dev.mandel.layer.inference.ui.OpenRouterAuthCallbackActivity { *; }
-keep class dev.mandel.layer.feedback.FeedbackActivity { *; }
-keep class dev.mandel.layer.feedback.FeedbackTileService { *; }

# Started by name with app_process, as the shell user.
-keep class dev.mandel.layer.linux.LinuxServer { *; }
-keep class dev.mandel.layer.client.linux.** { *; }

# Shared inference AIDL interfaces & stubs.
-keep class dev.mandel.layer.client.inference.ILayerInference { *; }
-keep class dev.mandel.layer.client.inference.ILayerInference$** { *; }
-keep class dev.mandel.layer.client.inference.IInferenceCallback { *; }
-keep class dev.mandel.layer.client.inference.IInferenceCallback$** { *; }

# LiteRT-LM & LiteRT JNI callbacks (FindClass / GetMethodID from liblitertlm_jni.so).
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-keep class com.google.gson.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.ai.edge.litert.**
-dontwarn com.google.gson.**

# OkHttp optional platform TLS providers not present on Android.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# Sherpa-ONNX JNI bridge (sherpa-onnx-2.0.4.aar) — native libsherpa-onnx-jni.so accesses classes via JNI.
# ZONOS3-Mini JNI bridge (zonos3-android.aar) — native libzonos3-jni.so invokes Zonos3AudioCallback.onAudioChunk.
-keep class dev.mandel.layer.inference.tts.Zonos3Native { *; }
-keep interface dev.mandel.layer.inference.tts.Zonos3AudioCallback { *; }
-keep class * implements dev.mandel.layer.inference.tts.Zonos3AudioCallback {
    public int onAudioChunk(float[]);
}
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Apache Commons Compress optional third-party codec bridges (we only use pure-Java Tar + BZip2).
-dontwarn org.brotli.dec.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.objectweb.asm.**
-dontwarn org.apache.commons.codec.**
-dontwarn org.apache.commons.io.**
