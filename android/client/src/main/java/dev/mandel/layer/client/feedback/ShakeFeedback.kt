package dev.mandel.layer.client.feedback

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.mandel.layer.client.LayerClient
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Pure, stateful accelerometer shake detector.
 *
 * Expects raw `Sensor.TYPE_ACCELEROMETER` samples `(x, y, z)` in m/s² and monotonic timestamps
 * `nowMs` (milliseconds). Distinguishes a deliberate firm shake (at least [requiredPeaks] distinct
 * acceleration spikes >= [thresholdG] within [windowMs]) from walking, gentle handling, single
 * bumps, slow drift, and sustained acceleration in one direction.
 */
class ShakeDetector(
    val thresholdG: Float = 2.5f,
    val requiredPeaks: Int = 2,
    val windowMs: Long = 650L,
    val cooldownMs: Long = 3_000L,
    val minPeakGapMs: Long = 100L,
) {
    init {
        require(thresholdG > 0f) { "thresholdG must be positive" }
        require(requiredPeaks >= 1) { "requiredPeaks must be >= 1" }
        require(windowMs > 0L) { "windowMs must be positive" }
        require(cooldownMs >= 0L) { "cooldownMs must be >= 0" }
        require(minPeakGapMs >= 0L) { "minPeakGapMs must be >= 0" }
    }

    private val releaseG: Float = thresholdG * 0.7f
    private val peakTimes = ArrayDeque<Long>()
    private var aboveThreshold: Boolean = false
    private var lastPeakX: Float = 0f
    private var lastPeakY: Float = 0f
    private var lastPeakZ: Float = 0f
    private var lastPeakMs: Long = Long.MIN_VALUE
    private var lastTriggerMs: Long = Long.MIN_VALUE
    private var lastSampleMs: Long = Long.MIN_VALUE

    /** Feeds one accelerometer sample `(x, y, z)` in m/s² at [nowMs]. Returns `true` on shake trigger. */
    fun onSample(x: Float, y: Float, z: Float, nowMs: Long): Boolean {
        if (lastSampleMs != Long.MIN_VALUE && nowMs < lastSampleMs) {
            reset()
        }
        lastSampleMs = nowMs

        if (lastTriggerMs != Long.MIN_VALUE && nowMs - lastTriggerMs < cooldownMs) {
            return false
        }

        val gForce = sqrt((x * x + y * y + z * z).toDouble()).toFloat() / GRAVITY_EARTH

        if (gForce < releaseG) {
            aboveThreshold = false
            return false
        }

        if (gForce < thresholdG) {
            return false
        }

        val gapOk = lastPeakMs == Long.MIN_VALUE || (nowMs - lastPeakMs) >= minPeakGapMs
        val reversedDirection = aboveThreshold && (x * lastPeakX + y * lastPeakY + z * lastPeakZ) < 0f
        val isNewPeak = (!aboveThreshold || reversedDirection) && gapOk

        if (!isNewPeak) {
            aboveThreshold = true
            return false
        }

        aboveThreshold = true
        lastPeakMs = nowMs
        lastPeakX = x
        lastPeakY = y
        lastPeakZ = z

        while (peakTimes.isNotEmpty() && nowMs - peakTimes.first() > windowMs) {
            peakTimes.removeFirst()
        }
        peakTimes.addLast(nowMs)

        if (peakTimes.size >= requiredPeaks) {
            peakTimes.clear()
            aboveThreshold = true
            lastTriggerMs = nowMs
            return true
        }
        return false
    }

    operator fun invoke(x: Float, y: Float, z: Float, nowMs: Long): Boolean = onSample(x, y, z, nowMs)

    /** Clears pending peak history (e.g. on activity pause). Cooldown is preserved. */
    fun reset() {
        peakTimes.clear()
        aboveThreshold = false
        lastPeakX = 0f
        lastPeakY = 0f
        lastPeakZ = 0f
        lastPeakMs = Long.MIN_VALUE
        lastSampleMs = Long.MIN_VALUE
    }

    companion object {
        const val GRAVITY_EARTH = 9.80665f
    }
}

/**
 * Shared contract between Layer client apps and Layer's `FeedbackActivity` / `LayerProvider`.
 */
object LayerFeedback {
    const val FEEDBACK_ACTIVITY_CLASS = "dev.mandel.layer.feedback.FeedbackActivity"
    const val PROVIDER_METHOD_FEEDBACK_ENABLED = "feedback_enabled"
    const val BUNDLE_KEY_ENABLED = "enabled"

    const val EXTRA_APP_NAME = "dev.mandel.layer.feedback.EXTRA_APP_NAME"
    const val EXTRA_APP_PACKAGE = "dev.mandel.layer.feedback.EXTRA_APP_PACKAGE"
    const val EXTRA_APP_VERSION = "dev.mandel.layer.feedback.EXTRA_APP_VERSION"
    const val EXTRA_SCREEN = "dev.mandel.layer.feedback.EXTRA_SCREEN"
    const val EXTRA_FOLDED = "dev.mandel.layer.feedback.EXTRA_FOLDED"
    const val EXTRA_DARK = "dev.mandel.layer.feedback.EXTRA_DARK"
    const val EXTRA_CAPTURE_TOKEN = "dev.mandel.layer.feedback.EXTRA_CAPTURE_TOKEN"
    const val EXTRA_WITHHELD = "dev.mandel.layer.feedback.EXTRA_WITHHELD"

    /**
     * Fast `PackageManager` check for whether Layer is installed AND exposes `FeedbackActivity`
     * (§11 optional Layer). Never touches Binder IPC to Layer or wakes its process.
     */
    fun isAvailable(ctx: Context): Boolean = runCatching {
        val app = ctx.applicationContext
        if (!LayerClient.isAvailable(app)) return false
        val probe = Intent().setClassName(LayerClient.LAYER_PACKAGE, FEEDBACK_ACTIVITY_CLASS)
        app.packageManager.resolveActivity(probe, 0) != null
    }.getOrDefault(false)

    /** Builds the explicit launch [Intent] for Layer's `FeedbackActivity` with all context extras. */
    fun buildIntent(
        appName: String,
        appPackage: String,
        appVersion: String,
        screen: String,
        folded: Boolean,
        dark: Boolean,
        captureToken: String? = null,
        captureUris: List<Uri> = emptyList(),
        withheld: String? = null,
    ): Intent = Intent()
        .setClassName(LayerClient.LAYER_PACKAGE, FEEDBACK_ACTIVITY_CLASS)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(EXTRA_APP_NAME, appName)
        .putExtra(EXTRA_APP_PACKAGE, appPackage)
        .putExtra(EXTRA_APP_VERSION, appVersion)
        .putExtra(EXTRA_SCREEN, screen)
        .putExtra(EXTRA_FOLDED, folded)
        .putExtra(EXTRA_DARK, dark)
        .apply {
            if (!captureToken.isNullOrBlank()) {
                putExtra(EXTRA_CAPTURE_TOKEN, captureToken)
            }
            if (!withheld.isNullOrBlank()) {
                putExtra(EXTRA_WITHHELD, withheld)
            }
            if (captureUris.isNotEmpty()) {
                val clip = ClipData.newRawUri("feedback_attachments", captureUris.first())
                for (i in 1 until captureUris.size) {
                    clip.addItem(ClipData.Item(captureUris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

    /**
     * Queries Layer's `LayerProvider` for the user's `shake_feedback_enabled` setting.
     * Must be called off the main thread. Returns `null` if unavailable or unsupported.
     */
    fun isEnabledRemote(ctx: Context): Boolean? = runCatching {
        val b = ctx.applicationContext.contentResolver.call(
            LayerClient.PROVIDER,
            PROVIDER_METHOD_FEEDBACK_ENABLED,
            null,
            null,
        ) ?: return null
        if (b.getString("error") != null || !b.containsKey(BUNDLE_KEY_ENABLED)) {
            null
        } else {
            b.getBoolean(BUNDLE_KEY_ENABLED, true)
        }
    }.getOrNull()
}

/**
 * Lifecycle-aware shake-to-feedback wiring shared by all Layer apps.
 *
 * Registers `TYPE_ACCELEROMETER` at `SENSOR_DELAY_UI` only while the activity is resumed and
 * Layer feedback is available + enabled; unregisters immediately on pause (zero background drain).
 * All PackageManager version lookups and LayerProvider enabled-flag checks run off the main thread.
 */
object ShakeFeedback {
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "layer-shake-feedback").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var cachedVersionName: String? = null
    @Volatile private var cachedAvailable: Boolean = false
    @Volatile private var hasCheckedAvailability: Boolean = false
    @Volatile private var cachedEnabled: Boolean = true

    /**
     * Updates the process-local cached enabled flag immediately (used by Layer's own UI when
     * the user toggles Shake-to-Feedback so the change takes effect without waiting for IPC).
     */
    fun setCachedEnabled(enabled: Boolean) {
        cachedEnabled = enabled
    }

    /**
     * Attaches a [DefaultLifecycleObserver] to [activity]'s lifecycle that listens for a firm
     * shake while resumed and opens Layer's `FeedbackActivity` with app & display metadata.
     */
    fun attach(
        activity: ComponentActivity,
        appName: String,
        screenProvider: () -> String = { "" },
    ): DefaultLifecycleObserver = attach(activity, appName, screenProvider, stateProvider = { emptyMap() })

    /**
     * Overload that also supplies a main-thread-safe [stateProvider] for bounded debug state.
     * Vault apps (`Pass`, `Codes`) must never pass a [stateProvider] and are also blocked by
     * [CapturePolicy].
     */
    fun attach(
        activity: ComponentActivity,
        appName: String,
        screenProvider: () -> String,
        stateProvider: () -> Map<String, String>,
    ): DefaultLifecycleObserver {
        val observer = ShakeLifecycleObserver(activity, appName, screenProvider, stateProvider)
        activity.lifecycle.addObserver(observer)
        return observer
    }

    private class ShakeLifecycleObserver(
        private val activity: ComponentActivity,
        private val appName: String,
        private val screenProvider: () -> String,
        private val stateProvider: () -> Map<String, String>,
    ) : DefaultLifecycleObserver {
        private val appContext = activity.applicationContext
        private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        private val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        private val detector = ShakeDetector()

        private var resumed = false
        private var registered = false

        private val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!resumed || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
                val nowMs = event.timestamp / 1_000_000L
                if (!detector.onSample(event.values[0], event.values[1], event.values[2], nowMs)) return
                if (!cachedEnabled || !cachedAvailable) return
                onShakeTriggered()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        override fun onResume(owner: LifecycleOwner) {
            resumed = true
            // Fast path: if already known available & enabled from a prior resume, start listening
            // immediately while refreshing the flag off-main.
            if (hasCheckedAvailability && cachedAvailable && cachedEnabled) {
                registerSensorIfNeeded()
            }
            io.execute {
                resolveVersionIfNeeded()
                val avail = LayerFeedback.isAvailable(appContext)
                val enabled = if (avail) {
                    LayerFeedback.isEnabledRemote(appContext) ?: true
                } else {
                    false
                }
                cachedAvailable = avail
                cachedEnabled = enabled
                hasCheckedAvailability = true
                main.post {
                    if (resumed && avail && enabled) {
                        registerSensorIfNeeded()
                    } else {
                        unregisterSensor()
                    }
                }
            }
        }

        override fun onPause(owner: LifecycleOwner) {
            resumed = false
            unregisterSensor()
            detector.reset()
        }

        override fun onDestroy(owner: LifecycleOwner) {
            resumed = false
            unregisterSensor()
        }

        private fun registerSensorIfNeeded() {
            val sm = sensorManager ?: return
            val accel = accelerometer ?: return
            if (registered) return
            registered = runCatching {
                sm.registerListener(sensorListener, accel, SensorManager.SENSOR_DELAY_UI)
            }.getOrDefault(false)
        }

        private fun unregisterSensor() {
            val sm = sensorManager ?: return
            if (!registered) return
            runCatching { sm.unregisterListener(sensorListener) }
            registered = false
        }

        private fun resolveVersionIfNeeded() {
            if (cachedVersionName != null) return
            cachedVersionName = runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
        }

        private fun onShakeTriggered() {
            if (activity.isFinishing || activity.isDestroyed) return
            if (!LayerFeedback.isAvailable(activity)) {
                cachedAvailable = false
                unregisterSensor()
                return
            }
            val config = activity.resources.configuration
            val folded = config.smallestScreenWidthDp < 600
            val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val screen = runCatching { screenProvider() }.getOrDefault("")
            val appPkg = appContext.packageName
            val capture = runCatching { FeedbackCapture.startOnShake(activity, stateProvider) }.getOrNull()
            val uris = if (capture?.token != null) {
                capture.parts.map { part -> FeedbackCaptureProvider.uriFor(appPkg, capture.token, part) }
            } else {
                emptyList()
            }
            val intent = LayerFeedback.buildIntent(
                appName = appName,
                appPackage = appPkg,
                appVersion = cachedVersionName.orEmpty(),
                screen = screen,
                folded = folded,
                dark = dark,
                captureToken = capture?.token,
                captureUris = uris,
                withheld = capture?.allowed?.withheld,
            )
            runCatching { activity.startActivity(intent) }
        }
    }
}
