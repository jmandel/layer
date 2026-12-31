package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.scroll.ModelPolicy.GEMINI_NANO_PROFILE_ID
import dev.mandel.layer.scroll.ModelPolicy.resolveAiRoute
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.ai.ExplanationModel
import dev.mandel.layer.scroll.ai.ImageReaderEngine
import dev.mandel.layer.scroll.db.ScrollRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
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
    private data class Run(val job: Job, val previous: AiDescribeState.Ready?)
    private val aiJobs = mutableMapOf<String, Run>()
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
        val automatic = !force && explicitProfileId == null
        if (automatic && !repo.getImageInsight(url)?.aiDescription.isNullOrBlank()) return

        val selected = _selectedAiProfileId.value
        val known = _layerAiCaps.value
        val initial = when {
            explicitProfileId == GEMINI_NANO_PROFILE_ID -> nano
            explicitProfileId != null -> ExplanationModel(
                explicitProfileId,
                known?.profiles?.find { it.id == explicitProfileId }?.label ?: "Layer AI",
            )
            automatic && known == null && selected == null -> null
            else -> resolveAiRoute(known, selected, null).profile.asModel()
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            var model = initial
            fun publish(state: AiDescribeState?) = synchronized(aiJobsLock) {
                if (aiJobs[url]?.job === self) {
                    _aiDescribeStates.update { if (state == null) it - url else it + (url to state) }
                }
            }
            try {
                hydrated.await()
                repo.warmInsights(listOf(url))
                if (automatic && !repo.getImageInsight(url)?.aiDescription.isNullOrBlank()) {
                    publish(null) // The cold SQLite lookup supplied the answer.
                    return@launch
                }
                ocrJobs[url]?.let {
                    publish(AiDescribeState.Checking("Reading image text…", model))
                    it.join()
                }
                val ocrText = repo.getImageInsight(url)?.ocrText
                val caps = when {
                    explicitProfileId == GEMINI_NANO_PROFILE_ID -> null
                    known != null && explicitProfileId == null -> known
                    else -> engine.probeLayerCapabilities().also { _layerAiCaps.value = it }
                }
                val route = resolveAiRoute(caps, selected, explicitProfileId)
                if (explicitProfileId != null && explicitProfileId != GEMINI_NANO_PROFILE_ID && route.profile == null) {
                    publish(AiDescribeState.Error("This model is unavailable. Try again or switch models.", true, model))
                    return@launch
                }
                model = route.profile.asModel()
                val flow = if (route.profile != null) {
                    engine.describeViaLayer(url, route.profile, ocrText, postContext, route.allowCloud)
                } else {
                    engine.describeUrl(url, ocrText, postContext, allowDownload)
                }
                flow.collect { state ->
                    if (synchronized(aiJobsLock) { aiJobs[url]?.job !== self }) return@collect
                    if (state is AiDescribeState.Ready) {
                        repo.saveImageInsight(url = url, aiDescription = state.text)
                    }
                    publish(when (state) {
                        is AiDescribeState.Checking -> state.copy(model = model)
                        is AiDescribeState.Streaming -> state.copy(model = model)
                        is AiDescribeState.Ready -> state.copy(model = model)
                        is AiDescribeState.Error -> state.copy(model = model)
                        else -> state
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                publish(AiDescribeState.Error("Couldn't explain this image. Try again.", model = model))
            } finally {
                synchronized(aiJobsLock) {
                    if (aiJobs[url]?.job === self) {
                        if (_aiDescribeStates.value[url]?.active == true) {
                            publish(AiDescribeState.Error("Explanation interrupted. Try again.", model = model))
                        }
                        aiJobs.remove(url)
                    }
                }
            }
        }

        // Claim the image and publish before starting any suspending work. Never hold this
        // lock during cancellation, capability probes or database access.
        val replaced = synchronized(aiJobsLock) {
            val existing = aiJobs[url]
            if (automatic && existing != null) {
                job.cancel()
                return
            }
            val previous = _aiDescribeStates.value[url] as? AiDescribeState.Ready ?: existing?.previous
            aiJobs[url] = Run(job, previous)
            val label = initial?.let { "Connecting to ${it.label.substringBefore(" · ")}…" } ?: "Preparing image…"
            _aiDescribeStates.update { it + (url to AiDescribeState.Checking(label, initial)) }
            existing
        }
        replaced?.job?.cancel()
        job.start()
    }

    fun cancelAiDescription(url: String) {
        val run = synchronized(aiJobsLock) {
            val current = aiJobs.remove(url) ?: return
            val state = _aiDescribeStates.value[url]
            if (state?.active == true) {
                val restore = current.previous ?: (state as? AiDescribeState.Downloading)
                    ?.takeIf { repo.getImageInsight(url)?.aiDescription.isNullOrBlank() }
                    ?.let { AiDescribeState.Downloadable(it.backend) }
                _aiDescribeStates.update { if (restore == null) it - url else it + (url to restore) }
            }
            current
        }
        run.job.cancel()
    }

    private val nano = ExplanationModel(GEMINI_NANO_PROFILE_ID, AiBackend.PROMPT.label)
    private fun Profile?.asModel() = if (this == null) nano else ExplanationModel(id, label)
}
