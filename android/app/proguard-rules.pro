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

# Manifest components (explicit safeguard alongside AAPT2 generated rules).
-keep class dev.mandel.layer.LayerApp { *; }
-keep class dev.mandel.layer.LayerProvider { *; }
-keep class dev.mandel.layer.WatchService { *; }
-keep class dev.mandel.layer.BtSyncService { *; }
-keep class dev.mandel.layer.remote.RemoteDoorService { *; }
-keep class dev.mandel.layer.remote.RemoteDoorTileService { *; }
-keep class dev.mandel.layer.remote.PairingNotificationReceiver { *; }
-keep class dev.mandel.layer.NightlyReceiver { *; }
