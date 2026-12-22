package dev.mandel.layer.pods.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import dev.mandel.adcut.media3.AdSkipController
import dev.mandel.adcut.media3.CrossfadeAudioProcessor
import dev.mandel.adcut.media3.IndexedMp3Extractor
import dev.mandel.antennapod.adcut.EditMap
import dev.mandel.antennapod.adcut.EpisodeStreamStore
import dev.mandel.antennapod.adcut.InsertedAudio
import dev.mandel.antennapod.adcut.Mp3FrameIndex
import dev.mandel.antennapod.adcut.StreamingMp3Analyzer
import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.UserAgentMode
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified non-destructive ad-unsplicing engine backed by shared `:adcut` & `:adcut-media3`
 * (zero forked copies between AntennaPod L and Pods).
 *
 * - **Streams:** `EpisodeStreamStore` (single GET, no HEAD, warm `.adcut.json` fast-path in 1-11ms,
 *   demand-driven lookahead) + `IndexedMp3Extractor` + `AdSkipController` + `CrossfadeAudioProcessor`.
 * - **Downloads:** Keeps raw MP3 bytes intact (preserving ID3 chapters & Undo rewind!) and plays
 *   with `EditMap` + `Mp3FrameIndex` through the exact same `IndexedMp3Extractor` + `AdSkipController`
 *   + `CrossfadeAudioProcessor` pipeline.
 */
@OptIn(UnstableApi::class)
class AdCutPlaybackEngine(
    context: Context,
    private val httpClient: OkHttpClient,
) : AdCutEngine {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var skipController: AdSkipController? = null

    @Volatile
    private var activePlanCallback: ((urlOrPath: String, plan: AdCutPlan) -> Unit)? = null

    @Volatile
    private var activeProbeStream: EpisodeStreamStore.EpisodeStream? = null

    private val streamStore: EpisodeStreamStore by lazy {
        EpisodeStreamStore(
            File(app.cacheDir, "adcut-stream"),
            KEEP_STREAM_FILES,
            { line -> Log.i(TAG, line) },
            { stream, editMap, settled ->
                val analyzedThroughMs = stream.frameIndex()?.durationUs()?.takeIf { it > 0L }?.div(1000L) ?: C.TIME_UNSET
                main.post {
                    skipController?.updateEditMap(stream.url, editMap, settled, analyzedThroughMs)
                    val estUs = stream.estimatedTotalDurationUs()
                    activePlanCallback?.invoke(stream.url, editMapToPlan(editMap, estUs / 1000L))
                }
            },
        )
    }

    fun attachSkipController(
        controller: AdSkipController?,
        onPlanUpdated: ((urlOrPath: String, plan: AdCutPlan) -> Unit)? = null,
    ) {
        skipController = controller
        activePlanCallback = onPlanUpdated
    }

    fun setStreamPlaybackSpeed(url: String?, speed: Float) {
        if (url.isNullOrBlank()) return
        streamStore.peek(url)?.setPlaybackSpeed(speed)
    }

    override fun createAudioProcessor(): CrossfadeAudioProcessor = CrossfadeAudioProcessor()

    override fun cancelActiveProbe(url: String?) {
        val current = activeProbeStream
        if (current != null && (url == null || current.url == url)) {
            runCatching { current.cancel() }
            if (activeProbeStream === current) activeProbeStream = null
        }
        if (url != null) {
            runCatching { streamStore.peek(url)?.cancel() }
        }
    }

    override fun createMediaSource(
        context: Context,
        episode: Episode,
        feed: Feed?,
        prefs: EffectiveFeedPrefs,
        cachedEditMapJson: String?,
        dataSourceFactory: DataSource.Factory,
        onProbingChanged: (Boolean) -> Unit,
        onPlanUpdated: (AdCutPlan) -> Unit,
        onStageChanged: (PlaybackLoadStage) -> Unit,
        isCancelled: () -> Boolean,
        mediaItem: MediaItem?,
    ): MediaSource? {
        if (isCancelled()) return null
        val localFile = episode.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        return if (localFile != null) {
            createLocalFileMediaSource(
                file = localFile,
                episode = episode,
                feed = feed,
                prefs = prefs,
                cachedEditMapJson = cachedEditMapJson,
                dataSourceFactory = dataSourceFactory,
                onPlanUpdated = onPlanUpdated,
                onStageChanged = onStageChanged,
                isCancelled = isCancelled,
                prebuiltMediaItem = mediaItem,
            )
        } else if (episode.mediaUrl.startsWith("http")) {
            createStreamMediaSource(
                episode = episode,
                feed = feed,
                prefs = prefs,
                passthroughFactory = dataSourceFactory,
                onProbingChanged = onProbingChanged,
                onPlanUpdated = onPlanUpdated,
                onStageChanged = onStageChanged,
                isCancelled = isCancelled,
                prebuiltMediaItem = mediaItem,
            )
        } else {
            null
        }
    }

    private fun createLocalFileMediaSource(
        file: File,
        episode: Episode,
        feed: Feed?,
        prefs: EffectiveFeedPrefs,
        cachedEditMapJson: String?,
        dataSourceFactory: DataSource.Factory,
        onPlanUpdated: (AdCutPlan) -> Unit,
        onStageChanged: (PlaybackLoadStage) -> Unit,
        isCancelled: () -> Boolean,
        prebuiltMediaItem: MediaItem?,
    ): MediaSource {
        val uri = Uri.fromFile(file)
        val uriStr = uri.toString()
        val verifiedInitialMap = resolveVerifiedLocalEditMap(file, cachedEditMapJson)
        val localIndexRef = arrayOfNulls<Mp3FrameIndex>(1)
        val estDurUsRef = longArrayOf(episode.durationMs * 1000L)

        // Bind verified local-file EditMap immediately if available; otherwise analyze raw bytes off-thread
        // (never apply an untied stream/partial DB map to a local downloaded file).
        if (verifiedInitialMap != null) {
            onStageChanged(PlaybackLoadStage.BUFFERING)
            main.post {
                if (isCancelled()) return@post
                skipController?.bindEpisode(episode.mediaId, uriStr, verifiedInitialMap, true, null)
                onPlanUpdated(editMapToLocalPlan(verifiedInitialMap, episode.durationMs, file))
            }
        } else {
            onStageChanged(PlaybackLoadStage.SCANNING_ADS)
        }
        Thread({
            if (isCancelled()) return@Thread
            val res = analyzeFileInternal(file, episode.durationMs)
            if (isCancelled()) return@Thread
            localIndexRef[0] = res.frameIndex
            if (res.rawDurationUs > 0L) estDurUsRef[0] = res.rawDurationUs
            val finalMap = verifiedInitialMap ?: res.editMap
            val localPlan = editMapToLocalPlan(finalMap, res.rawDurationUs / 1000L, file)
            if (verifiedInitialMap == null) {
                localPlan.editMapJson?.let { boundJson ->
                    writeSidecarAtomic(sidecarFor(file), boundJson)
                }
            }
            main.post {
                if (isCancelled()) return@post
                skipController?.bindEpisode(episode.mediaId, uriStr, finalMap, true, null)
                onPlanUpdated(localPlan)
            }
        }, "pods-local-adcut").start()

        val extractorsFactory = indexedExtractorsFactory(
            indexSupplier = { localIndexRef[0] },
            estimatedDurationUsSupplier = { estDurUsRef[0] },
            seekIndexSupplier = { localIndexRef[0] },
        )
        val mediaItem = resolveMediaItemForSource(episode, feed, uri, prebuiltMediaItem)
        return ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
            .createMediaSource(mediaItem)
    }

    private fun createStreamMediaSource(
        episode: Episode,
        feed: Feed?,
        prefs: EffectiveFeedPrefs,
        passthroughFactory: DataSource.Factory,
        onProbingChanged: (Boolean) -> Unit,
        onPlanUpdated: (AdCutPlan) -> Unit,
        onStageChanged: (PlaybackLoadStage) -> Unit,
        isCancelled: () -> Boolean,
        prebuiltMediaItem: MediaItem?,
    ): MediaSource {
        val url = episode.mediaUrl
        val uri = Uri.parse(url)
        val clientNoCache = httpClient.newBuilder().cache(null).build()
        val probingActive = AtomicBoolean(false)
        val sourceFactory = EpisodeStreamStore.SourceFactory { targetUrl ->
            OkHttpStreamSource(
                client = clientNoCache,
                url = targetUrl,
                uaMode = prefs.userAgent,
                onHeadersReceived = {
                    if (probingActive.get() && !isCancelled()) {
                        onStageChanged(PlaybackLoadStage.SCANNING_ADS)
                    }
                },
            )
        }

        // Open eagerly to overlap TCP/TLS/redirect + warm-cache check with ExoPlayer.prepare()
        val warm = streamStore.peek(url)
        if (warm != null && warm.isIndexReady) {
            onStageChanged(PlaybackLoadStage.BUFFERING)
        } else if (!isCancelled()) {
            onStageChanged(PlaybackLoadStage.FETCHING_STREAM)
        }
        val opened = streamStore.open(url, episode.title, sourceFactory, episode.durationMs / 1000.0, isMetered())
        activeProbeStream = opened

        val streamDataSourceFactory = DataSource.Factory {
            PodsStreamDataSource(
                streamStore = streamStore,
                mediaId = episode.mediaId,
                url = url,
                name = episode.title,
                feedDurationMs = episode.durationMs,
                isMetered = isMetered(),
                passthroughFactory = passthroughFactory,
                sourceFactory = sourceFactory,
                probingActive = probingActive,
                isCancelled = isCancelled,
                onActiveStream = { s -> activeProbeStream = s },
                onStageChanged = onStageChanged,
                onProbingChanged = onProbingChanged,
                onBound = { bound ->
                    val analyzedThroughMs = bound.frameIndex()?.durationUs()?.takeIf { it > 0L }?.div(1000L) ?: C.TIME_UNSET
                    main.post {
                        if (isCancelled()) return@post
                        skipController?.bindEpisode(
                            episode.mediaId,
                            url,
                            bound.editMap(),
                            bound.isDurationSettled(),
                            analyzedThroughMs,
                            bound::bypassSpan,
                        )
                        onPlanUpdated(editMapToPlan(bound.editMap(), bound.estimatedTotalDurationUs() / 1000L))
                    }
                },
            )
        }

        val extractorsFactory = indexedExtractorsFactory(
            indexSupplier = { streamStore.peek(url)?.frameIndex() },
            estimatedDurationUsSupplier = { streamStore.peek(url)?.estimatedTotalDurationUs() ?: 0L },
            seekIndexSupplier = { timeUs ->
                val done = AtomicBoolean(false)
                val showedSeeking = AtomicBoolean(false)
                val notice = Runnable {
                    if (!done.get() && !isCancelled()) {
                        showedSeeking.set(true)
                        onStageChanged(PlaybackLoadStage.SEEKING)
                    }
                }
                main.postDelayed(notice, SEEK_STATUS_DELAY_MS)
                try {
                    streamStore.peek(url)?.awaitFrameIndexForTimeUs(timeUs, 5_000L)
                } finally {
                    done.set(true)
                    main.removeCallbacks(notice)
                    if (showedSeeking.get() && !isCancelled()) {
                        onStageChanged(PlaybackLoadStage.IDLE)
                    }
                }
            },
        )
        val mediaItem = resolveMediaItemForSource(episode, feed, uri, prebuiltMediaItem)
        return ProgressiveMediaSource.Factory(streamDataSourceFactory, extractorsFactory)
            .createMediaSource(mediaItem)
    }

    override fun analyzeDownloadedFile(
        file: File,
        episode: Episode,
        prefs: EffectiveFeedPrefs,
    ): AdCutPlan {
        if (!prefs.removeAds || !file.exists() || file.length() <= 0L) return AdCutPlan.EMPTY
        return runCatching {
            val res = analyzeFileInternal(file, episode.durationMs)
            val plan = editMapToLocalPlan(res.editMap, res.rawDurationUs / 1000L, file)
            plan.editMapJson?.let { json ->
                writeSidecarAtomic(sidecarFor(file), json)
            }
            plan
        }.getOrElse {
            Log.w(TAG, "analyzeDownloadedFile failed for ${file.name}: ${it.message}")
            AdCutPlan.EMPTY
        }
    }

    private fun writeSidecarAtomic(sidecar: File, json: String) {
        runCatching {
            val tmp = File(sidecar.parentFile, "${sidecar.name}.tmp")
            tmp.writeText(json)
            if (sidecar.exists()) sidecar.delete()
            if (!tmp.renameTo(sidecar)) {
                sidecar.writeText(json)
                tmp.delete()
            }
        }
    }

    private data class LocalAnalysis(
        val editMap: EditMap,
        val frameIndex: Mp3FrameIndex?,
        val rawDurationUs: Long,
    )

    private fun analyzeFileInternal(file: File, feedDurationMs: Long): LocalAnalysis {
        val rules = InsertedAudio.Rules().apply {
            expectedSeconds = feedDurationMs.coerceAtLeast(0L) / 1000.0
        }
        val analyzer = StreamingMp3Analyzer(
            rules,
            file.length(),
            /* allowTimeDependentId3= */ true,
            /* emitProvisional= */ false,
            null,
        )
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                analyzer.append(buf, 0, n)
            }
        }
        val plan = analyzer.finish()
        val editMap = EditMap.fromPlan(plan, /* isFinal= */ true)
        val idx = analyzer.frameIndex()
        val durUs = if (idx != null && idx.durationUs() > 0L) idx.durationUs() else analyzer.estimatedTotalDurationUs()
        return LocalAnalysis(editMap, idx, durUs)
    }

    private fun isMetered(): Boolean = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm != null && cm.isActiveNetworkMetered
    } catch (_: Exception) {
        false
    }

    private fun indexedExtractorsFactory(
        indexSupplier: () -> Mp3FrameIndex?,
        estimatedDurationUsSupplier: () -> Long,
        seekIndexSupplier: (Long) -> Mp3FrameIndex?,
    ): ExtractorsFactory {
        val base = DefaultExtractorsFactory()
        return ExtractorsFactory {
            val extractors = base.createExtractors()
            Array(extractors.size) { i ->
                val ex: Extractor = extractors[i]
                if (ex is Mp3Extractor) {
                    IndexedMp3Extractor(indexSupplier, estimatedDurationUsSupplier, seekIndexSupplier)
                } else {
                    ex
                }
            }
        }
    }

    private class PodsStreamDataSource(
        private val streamStore: EpisodeStreamStore,
        private val mediaId: String,
        private val url: String,
        private val name: String,
        private val feedDurationMs: Long,
        private val isMetered: Boolean,
        private val passthroughFactory: DataSource.Factory,
        private val sourceFactory: EpisodeStreamStore.SourceFactory,
        private val probingActive: AtomicBoolean,
        private val isCancelled: () -> Boolean,
        private val onActiveStream: (EpisodeStreamStore.EpisodeStream?) -> Unit,
        private val onStageChanged: (PlaybackLoadStage) -> Unit,
        private val onProbingChanged: (Boolean) -> Unit,
        private val onBound: (EpisodeStreamStore.EpisodeStream) -> Unit,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var stream: EpisodeStreamStore.EpisodeStream? = null
        private var outcome: EpisodeStreamStore.ProbeOutcome? = null
        private var reader: EpisodeStreamStore.EpisodeStream.Reader? = null
        private var delegate: DataSource? = null
        private var dataSpec: DataSpec? = null
        private var position: Long = 0L
        private var remaining: Long = C.LENGTH_UNSET.toLong()

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
        }

        override fun open(dataSpec: DataSpec): Long {
            if (isCancelled()) throw InterruptedIOException("Playback cancelled")
            this.dataSpec = dataSpec
            if (outcome == null) {
                if (url != dataSpec.uri.toString()) {
                    outcome = EpisodeStreamStore.ProbeOutcome.PASS
                } else {
                    probingActive.set(true)
                    onProbingChanged(true)
                    try {
                        val existing = streamStore.peek(url)
                        if (existing != null && existing.sequentialWritten() > 0L) {
                            onStageChanged(PlaybackLoadStage.SCANNING_ADS)
                        } else {
                            onStageChanged(PlaybackLoadStage.FETCHING_STREAM)
                        }
                        val s = streamStore.open(url, name, sourceFactory, feedDurationMs / 1000.0, isMetered)
                        stream = s
                        onActiveStream(s)
                        if (isCancelled()) {
                            s.cancel()
                            throw InterruptedIOException("Playback cancelled")
                        }
                        if (s.sequentialWritten() > 0L && !s.isIndexReady) {
                            onStageChanged(PlaybackLoadStage.SCANNING_ADS)
                        }
                        val res = s.awaitInitialProbe(EpisodeStreamStore.DEFAULT_MAX_PROBE_MS)
                        if (isCancelled()) {
                            throw InterruptedIOException("Playback cancelled")
                        }
                        outcome = res
                        if (res == EpisodeStreamStore.ProbeOutcome.STREAM) {
                            onBound(s)
                        }
                    } finally {
                        probingActive.set(false)
                        onProbingChanged(false)
                        if (!isCancelled()) {
                            onStageChanged(PlaybackLoadStage.BUFFERING)
                        }
                    }
                }
            }
            if (isCancelled()) throw InterruptedIOException("Playback cancelled")
            if (outcome == EpisodeStreamStore.ProbeOutcome.PASS) {
                return openDelegate(dataSpec)
            }
            val r = stream!!.openReader()
            reader = r
            position = dataSpec.position
            val length = r.length()
            if (length >= 0 && position > length) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            val available = if (length < 0) C.LENGTH_UNSET.toLong() else length - position
            remaining = when {
                dataSpec.length == C.LENGTH_UNSET.toLong() -> available
                available == C.LENGTH_UNSET.toLong() -> dataSpec.length
                else -> minOf(dataSpec.length, available)
            }
            return remaining
        }

        private fun openDelegate(spec: DataSpec): Long {
            val d = passthroughFactory.createDataSource()
            for (l in listeners) d.addTransferListener(l)
            delegate = d
            return d.open(spec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            delegate?.let { return it.read(buffer, offset, length) }
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
            val n = try {
                reader!!.read(position, buffer, offset, want)
            } catch (e: EpisodeStreamStore.Unavailable) {
                if (stream?.rangeMode() == EpisodeStreamStore.RangeMode.RANGE_ENABLED) {
                    reader?.close()
                    reader = null
                    val spec = dataSpec!!
                    openDelegate(spec.subrange(position - spec.position))
                    return delegate!!.read(buffer, offset, length)
                }
                throw e
            }
            if (n < 0) return C.RESULT_END_OF_INPUT
            position += n
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
            return n
        }

        override fun getUri(): Uri? = delegate?.uri ?: dataSpec?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            delegate?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                delegate?.close()
            } finally {
                delegate = null
                reader?.close()
                reader = null
            }
        }
    }

    private class OkHttpStreamSource(
        private val client: OkHttpClient,
        private val url: String,
        private val uaMode: UserAgentMode,
        private val onHeadersReceived: () -> Unit = {},
    ) : EpisodeStreamStore.Source {
        @Volatile
        private var activeCall: Call? = null
        private var response: Response? = null
        private var stream: InputStream? = null

        override fun open(position: Long, ifRange: String?): EpisodeStreamStore.OpenResponse {
            val req = Request.Builder()
                .url(url)
                .tag(UserAgentMode::class.java, uaMode)
            if (position > 0L) {
                req.header("Range", "bytes=$position-")
                if (ifRange != null) req.header("If-Range", ifRange)
            }
            val call = client.newCall(req.build())
            activeCall = call
            val resp = call.execute()
            response = resp
            val code = resp.code
            if (code >= 400) {
                resp.close()
                throw IOException("HTTP $code")
            }
            val body = resp.body ?: run {
                resp.close()
                throw IOException("empty response body")
            }
            stream = body.byteStream()
            onHeadersReceived()
            val contentLength = body.contentLength()
            val totalLength = parseTotalLength(resp.header("Content-Range"), code, position, contentLength)
            val acceptRanges = resp.header("Accept-Ranges")
            val acceptsRanges = code == 206 || (acceptRanges != null && acceptRanges.contains("bytes"))
            return EpisodeStreamStore.OpenResponse(
                code,
                contentLength,
                totalLength,
                resp.header("ETag"),
                resp.header("Last-Modified"),
                acceptsRanges,
                resp.request.url.toString(),
            )
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = stream!!.read(b, off, len)

        override fun close() {
            activeCall?.cancel()
            activeCall = null
            response?.close()
            response = null
            stream = null
        }

        private fun parseTotalLength(
            contentRange: String?,
            code: Int,
            position: Long,
            contentLength: Long,
        ): Long {
            if (contentRange != null) {
                val slash = contentRange.lastIndexOf('/')
                if (slash >= 0 && slash + 1 < contentRange.length) {
                    val totalStr = contentRange.substring(slash + 1).trim()
                    if (totalStr != "*") {
                        totalStr.toLongOrNull()?.let { return it }
                    }
                }
            }
            if (code == 200 && position == 0L) return contentLength
            return if (contentLength >= 0 && code == 206) position + contentLength else -1L
        }
    }

    companion object {
        private const val TAG = "PodsAdCut"
        private const val KEEP_STREAM_FILES = 3
        private const val SEEK_STATUS_DELAY_MS = 150L
        const val STREAM_CONNECT_TIMEOUT_SECONDS = 6L
        const val STREAM_READ_TIMEOUT_SECONDS = 10L

        /**
         * Derives a tight-timeout streaming [OkHttpClient] from the shared pool so stalled cellular
         * or CDN probes degrade promptly instead of holding ExoPlayer open for 15–30 s.
         */
        fun newStreamingHttpClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .connectTimeout(STREAM_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(STREAM_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .cache(null)
            .build()

        /**
         * Preserves full episode + feed fallback metadata (including show cover artwork when an
         * episode has no per-episode `<itunes:image>`) when constructing the ad-cut [MediaSource].
         */
        fun resolveMediaItemForSource(
            episode: Episode,
            feed: Feed?,
            uri: Uri?,
            prebuiltMediaItem: MediaItem? = null,
        ): MediaItem = if (prebuiltMediaItem != null) {
            prebuiltMediaItem.buildUpon().setUri(uri).build()
        } else {
            PodsPlaybackService.buildPlayableMediaItem(episode, feed, uri)
        }

        /** Sidecar `.adcut.json` path storing the settled [EditMap] next to a downloaded audio file. */
        fun sidecarFor(audioFile: File): File =
            File(audioFile.parentFile, "${audioFile.nameWithoutExtension}.adcut.json")

        /**
         * Resolves a verified local [EditMap] for [file], preferring `.adcut.json` sidecar first
         * and falling back to [cachedEditMapJson] ONLY if it carries an exact `(fileLength, fileMtime)`
         * binding for [file] and `isFinal == true`. Untied stream/partial maps always return `null`
         * so fresh local analysis runs instead.
         */
        internal fun resolveVerifiedLocalEditMap(
            file: File,
            cachedEditMapJson: String?,
        ): EditMap? {
            if (!file.exists() || file.length() <= 0L) return null
            val sidecarJson = runCatching { sidecarFor(file).takeIf { it.exists() }?.readText() }.getOrNull()
            AdCutPlan.extractVerifiedLocalEditMap(sidecarJson, file)?.let { return it }
            return AdCutPlan.extractVerifiedLocalEditMap(cachedEditMapJson, file)
        }

        fun editMapToLocalPlan(editMap: EditMap, rawDurationMs: Long, file: File): AdCutPlan {
            val base = editMapToPlan(editMap, rawDurationMs)
            val boundJson = base.editMapJson?.let { AdCutPlan.bindEditMapJsonToFile(it, file) }
            return base.copy(editMapJson = boundJson)
        }

        fun editMapToPlan(editMap: EditMap, rawDurationMs: Long): AdCutPlan {
            val cuts = editMap.activeSpans.map { span ->
                AdCutSegment(
                    startMs = span.startMs(),
                    endMs = span.endMs(),
                    label = span.rule ?: "Ad",
                    confidence = if (span.provisional) 0.7f else 1.0f,
                )
            }
            val progDur = if (rawDurationMs > 0L) editMap.virtualDurationMs(rawDurationMs) else 0L
            return AdCutPlan(
                cuts = cuts,
                rawDurationMs = rawDurationMs,
                programmeDurationMs = progDur,
                editMapJson = if (editMap.allSpans.isNotEmpty() || editMap.isFinal) editMap.toJson() else null,
            )
        }
    }
}
