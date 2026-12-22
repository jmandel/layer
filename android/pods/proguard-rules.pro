# Pods R8 rules — minimal, exact keeps for reflection and runtime entry points.
-keepattributes SourceFile,LineNumberTable

# WorkManager instantiates Worker subclasses by reflection.
-keep class dev.mandel.layer.pods.refresh.RefreshWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.pods.download.DownloadWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.pods.download.PredictiveCacheWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class dev.mandel.layer.pods.transcript.AutoTranscribeWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Manifest components & widgets (explicit safeguard alongside AAPT2 generated rules).
-keep class dev.mandel.layer.pods.PodsApp { *; }
-keep class dev.mandel.layer.pods.playback.PodsPlaybackService { *; }
-keep class dev.mandel.layer.pods.art.PodsArtworkProvider { *; }
-keep class dev.mandel.layer.pods.widget.ShowTileWidgetProvider { *; }
-keep class dev.mandel.layer.pods.widget.NowStripWidgetProvider { *; }

# RssParser falls back to org.kxml2.io.KXmlParser on JVM when XmlPullParserFactory is absent.
-dontwarn org.kxml2.**

# Optional TLS providers referenced by OkHttp's platform detector.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
