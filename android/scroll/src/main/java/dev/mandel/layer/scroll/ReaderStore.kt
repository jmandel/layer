package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.ai.ImageReaderEngine
import dev.mandel.layer.scroll.db.ScrollRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

import dev.mandel.layer.scroll.ModelPolicy.GEMINI_NANO_PROFILE_ID
import dev.mandel.layer.scroll.ModelPolicy.resolveAiRoute

internal interface AiReaderBackend {
    suspend fun transcribeUrl(imageUrl: String): Result<String>
    suspend fun probeLayerCapabilities(): Capabilities?
    fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String?,
        postContext: String?,
        allowCloud: Boolean,
    ): Flow<AiDescribeState>
    fun describeUrl(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
    ): Flow<AiDescribeState>
}

internal class EngineAiReaderBackend(private val engine: ImageReaderEngine) : AiReaderBackend {
    override suspend fun transcribeUrl(imageUrl: String): Result<String> = engine.transcribeUrl(imageUrl)
    override suspend fun probeLayerCapabilities(): Capabilities? = engine.probeLayerCapabilities()
    override fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String?,
        postContext: String?,
        allowCloud: Boolean,
    ): Flow<AiDescribeState> = engine.describeViaLayer(imageUrl, profile, ocrText, postContext, allowCloud)

    override fun describeUrl(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
    ): Flow<AiDescribeState> = engine.describeUrl(imageUrl, ocrText, postContext, allowDownload)
}

internal class ReaderStore(
    private val scope: CoroutineScope,
    private val hydrated: CompletableDeferred<Unit>,
    private val repo: ScrollRepository,
    private val imageReader: AiReaderBackend?,
) {
    private val _ocrInFlight = MutableStateFlow<Set<String>>(emptySet())
    val ocrInFlight: StateFlow<Set<String>> = _ocrInFlight.asStateFlow()

    private val _ocrErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val ocrErrors: StateFlow<Map<String, String>> = _ocrErrors.asStateFlow()

    private val _aiDescribeStates = MutableStateFlow<Map<String, AiDescribeState>>(emptyMap())
    val aiDescribeStates: StateFlow<Map<String, AiDescribeState>> = _aiDescribeStates.asStateFlow()

    private val _layerAiCaps = MutableStateFlow<Capabilities?>(null)
    val layerAiCaps: StateFlow<Capabilities?> = _layerAiCaps.asStateFlow()

    private val _selectedAiProfileId = MutableStateFlow<String?>(null) // null = auto (Layer local Gemma -> Gemini Nano)
    val selectedAiProfileId: StateFlow<String?> = _selectedAiProfileId.asStateFlow()

    private val _readerFontStep = MutableStateFlow(1)
    val readerFontStep: StateFlow<Int> = _readerFontStep.asStateFlow()

    private val ocrJobs = ConcurrentHashMap<String, Job>()
    private val aiJobs = ConcurrentHashMap<String, Job>()
    private val aiJobsLock = Any()

    fun restore() {
        _readerFontStep.value = repo.getMeta("reader_font_step")?.toIntOrNull()?.coerceIn(0, 3) ?: 1
    }

    fun cycleReaderFontStep() {
        val next = (_readerFontStep.value + 1) % 4
        _readerFontStep.value = next
        scope.launch {
            hydrated.await()
            repo.setMeta("reader_font_step", next.toString())
        }
    }

    fun requestOcr(urls: List<String>, force: Boolean = false) {
        val engine = imageReader ?: return
        val targets = urls.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return
        scope.launch {
            hydrated.await()
            repo.warmInsights(targets)
            for (url in targets) {
                if (!force && repo.getImageInsight(url)?.ocrText != null) continue
                if (ocrJobs[url]?.isActive == true) continue
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]!!
                    _ocrInFlight.update { it + url }
                    _ocrErrors.update { it - url }
                    try {
                        val res = engine.transcribeUrl(url)
                        res.onSuccess { text ->
                            repo.saveImageInsight(url = url, ocrText = text)
                        }.onFailure { err ->
                            val msg = err.message?.takeIf { it.isNotBlank() }
                                ?: "Text recognition unavailable right now"
                            _ocrErrors.update { it + (url to msg) }
                        }
                    } finally {
                        if (ocrJobs.remove(url, self)) {
                            _ocrInFlight.update { it - url }
                        }
                    }
                }
                if (ocrJobs.putIfAbsent(url, job) != null) {
                    job.cancel()
                    continue
                }
                job.start()
                job.join()
            }
        }
    }

    fun refreshLayerAiCapabilities() {
        val engine = imageReader ?: return
        scope.launch {
            _layerAiCaps.value = engine.probeLayerCapabilities()
        }
    }

    fun selectAiProfile(profileId: String?) {
        // Never persist a cloud profile as sticky auto-selection across images (design §2 & §5).
        if (profileId == null || profileId == GEMINI_NANO_PROFILE_ID) {
            _selectedAiProfileId.value = profileId
            return
        }
        val match = _layerAiCaps.value?.profiles?.firstOrNull { it.id == profileId }
        if (match != null && match.local) {
            _selectedAiProfileId.value = profileId
        }
    }

    fun requestAiDescription(
        url: String,
        postContext: String? = null,
        allowDownload: Boolean = false,
        force: Boolean = false,
        explicitProfileId: String? = null,
    ) {
        val engine = imageReader ?: return
        if (url.isBlank()) return
        if (!force && explicitProfileId == null && !repo.getImageInsight(url)?.aiDescription.isNullOrBlank()) return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            hydrated.await()
            try {
                // If OCR is already running for this image, wait briefly so the vision model receives extracted text.
                repo.warmInsights(listOf(url))
                if (!force && explicitProfileId == null && !repo.getImageInsight(url)?.aiDescription.isNullOrBlank()) return@launch
                ocrJobs[url]?.join()
                val ocrText = repo.getImageInsight(url)?.ocrText

                // Refresh Layer capabilities if not yet known (or when user explicitly switched).
                val caps = if (_layerAiCaps.value == null || explicitProfileId != null) {
                    engine.probeLayerCapabilities().also { _layerAiCaps.value = it }
                } else {
                    _layerAiCaps.value
                }

                val route = resolveAiRoute(
                    caps = caps,
                    selectedLocalProfileId = _selectedAiProfileId.value,
                    explicitProfileId = explicitProfileId,
                )

                val flow = if (route.profile != null) {
                    engine.describeViaLayer(
                        imageUrl = url,
                        profile = route.profile,
                        ocrText = ocrText,
                        postContext = postContext,
                        allowCloud = route.allowCloud,
                    )
                } else {
                    engine.describeUrl(
                        imageUrl = url,
                        ocrText = ocrText,
                        postContext = postContext,
                        allowDownload = allowDownload,
                    )
                }

                flow.collect { state ->
                    if (aiJobs[url] !== self) return@collect
                    if (state is AiDescribeState.Ready) {
                        repo.saveImageInsight(url = url, aiDescription = state.text)
                    }
                    if (aiJobs[url] !== self) return@collect
                    _aiDescribeStates.update { it + (url to state) }
                }
            } finally {
                // A6: Only remove if this exact Job instance is still the active job for [url].
                aiJobs.remove(url, self)
            }
        }

        synchronized(aiJobsLock) {
            val existing = aiJobs[url]
            if (force || explicitProfileId != null) {
                if (existing != null) {
                    aiJobs.remove(url, existing)
                    existing.cancel()
                }
            } else if (existing?.isActive == true) {
                job.cancel()
                return
            }
            aiJobs[url] = job
        }
        job.start()
    }

    fun cancelAiDescription(url: String) {
        val cancelled = synchronized(aiJobsLock) {
            aiJobs.remove(url)
        }
        cancelled?.cancel()
        val prev = _aiDescribeStates.value[url]
        when {
            prev is AiDescribeState.Downloading && prev.backend != dev.mandel.layer.scroll.ai.AiBackend.LAYER -> {
                _aiDescribeStates.update { it + (url to AiDescribeState.Downloadable(prev.backend)) }
            }
            prev is AiDescribeState.Downloadable && prev.backend != dev.mandel.layer.scroll.ai.AiBackend.LAYER -> Unit
            prev is AiDescribeState.Ready -> Unit
            else -> {
                // For Layer inference or active generation cancellation, clear cleanly without resetting to Gemini Nano Downloadable.
                _aiDescribeStates.update { it - url }
            }
        }
    }

}
