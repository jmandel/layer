# Shared inference AIDL interfaces & stubs consumed by Layer client apps.
-keep class dev.mandel.layer.client.inference.ILayerInference { *; }
-keep class dev.mandel.layer.client.inference.ILayerInference$** { *; }
-keep class dev.mandel.layer.client.inference.IInferenceCallback { *; }
-keep class dev.mandel.layer.client.inference.IInferenceCallback$** { *; }

# Manifest-merged in-memory feedback capture provider.
-keep class dev.mandel.layer.client.feedback.FeedbackCaptureProvider { *; }
