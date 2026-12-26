package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.TranscriptSegment
import dev.mandel.layer.client.inference.TranscriptionCapability
import dev.mandel.layer.client.inference.TranscriptionEvent
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.client.inference.TranscriptionWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TranscriptionWireTest {

    @Test
    fun capabilitiesProtocolV2RoundTripsTranscriptionCapabilitiesAndDefaultsV1() {
        val caps = Capabilities(
            protocolVersion = InferenceWire.PROTOCOL_VERSION,
            models = emptyList(),
            profiles = emptyList(),
            defaults = emptyMap(),
            localGranted = true,
            cloudGranted = false,
            transcription = listOf(
                TranscriptionCapability(
                    modelId = ModelCatalog.PARAKEET_TDT_V2_ID,
                    revision = ModelCatalog.PARAKEET_TDT_V2_REVISION,
                    label = "Parakeet TDT 0.6B v2",
                    languages = setOf("en"),
                    availability = Availability.READY,
                    estimatedDownloadBytes = 661_932_380L,
                    segmentTimestamps = true,
                    wordTimestamps = true,
                ),
            ),
        )
        val decoded = InferenceWire.decodeCapabilitiesJson(InferenceWire.encodeCapabilitiesJson(caps))
        assertEquals(InferenceWire.PROTOCOL_VERSION, decoded.protocolVersion)
        assertEquals(caps, decoded)

        // Legacy v1 payload lacking protocolVersion & transcription fields defaults cleanly to v1 + empty list
        val v1Decoded = InferenceWire.decodeCapabilitiesJson("""{"models":[],"profiles":[],"defaults":{},"localGranted":true,"cloudGranted":false}""")
        assertEquals(1, v1Decoded.protocolVersion)
        assertTrue(v1Decoded.transcription.isEmpty())
    }

    @Test
    fun transcriptionRequestWireRoundTripsAndNormalizesRanges() {
        val req = TranscriptionWire.WireRequest(
            protocolVersion = 2,
            privacy = Privacy.LOCAL_ONLY,
            fdIndex = 0,
            mime = "audio/mpeg",
            durationMs = 2_890_000L,
            priorityAnchorMs = 754_000L,
            language = "en",
            existingRanges = listOf(
                AudioRange(720_000L, 780_000L),
                AudioRange(0L, 30_000L),
                AudioRange(30_000L, 60_000L),
                AudioRange(50_000L, 75_000L),
            ),
            priority = TranscriptionPriority.INTERACTIVE,
            modelId = ModelCatalog.PARAKEET_TDT_V2_ID,
            expectedRevision = "r1",
        )
        val json = TranscriptionWire.encodeRequestJson(req)
        assertTrue(TranscriptionWire.isTranscribeRequestJson(json))
        assertFalse(TranscriptionWire.isTranscribeRequestJson("""{"target":{"k":"tier","tier":"fast-local"}}"""))
        // Oversized payload (>64 KiB) fast-rejects without DOM parsing even if it mentions "transcribe"
        val oversizedGen = """{"task":"transcribe","pad":"${"x".repeat(TranscriptionWire.MAX_METADATA_BYTES + 128)}"}"""
        assertFalse(TranscriptionWire.isTranscribeRequestJson(oversizedGen))

        val decoded = TranscriptionWire.decodeRequestJson(json)
        assertEquals(Privacy.LOCAL_ONLY, decoded.privacy)
        assertEquals("audio/mpeg", decoded.mime)
        assertEquals(2_890_000L, decoded.durationMs)
        assertEquals(754_000L, decoded.priorityAnchorMs)
        assertEquals(
            listOf(AudioRange(0L, 75_000L), AudioRange(720_000L, 780_000L)),
            decoded.existingRanges,
        )
        assertEquals(TranscriptionPriority.INTERACTIVE, decoded.priority)
        assertEquals(ModelCatalog.PARAKEET_TDT_V2_ID, decoded.modelId)
        assertEquals("r1", decoded.expectedRevision)
    }

    @Test
    fun transcriptionRequestRejectsNonLocalPrivacyAndExcessiveRanges() {
        val cloudAttempt = JSONObject()
            .put("v", 2)
            .put("task", "transcribe")
            .put("privacy", "allow_cloud")
            .put("fd", 0)
            .put("mime", "audio/mpeg")
            .toString()

        var rejectedCloud = false
        try {
            TranscriptionWire.decodeRequestJson(cloudAttempt)
        } catch (_: IllegalArgumentException) {
            rejectedCloud = true
        }
        assertTrue("Non-local privacy must be rejected", rejectedCloud)

        val tooManyRanges = (0 until TranscriptionWire.MAX_EXISTING_RANGES + 1).map { i ->
            AudioRange(i * 10_000L, i * 10_000L + 1_000L)
        }
        var rejectedRanges = false
        try {
            TranscriptionWire.encodeRequestJson(
                TranscriptionWire.WireRequest(
                    protocolVersion = 2,
                    privacy = Privacy.LOCAL_ONLY,
                    fdIndex = 0,
                    mime = "audio/mpeg",
                    durationMs = null,
                    priorityAnchorMs = 0L,
                    language = "en",
                    existingRanges = tooManyRanges,
                    priority = TranscriptionPriority.BACKGROUND,
                    modelId = null,
                    expectedRevision = null,
                ),
            )
        } catch (_: IllegalArgumentException) {
            rejectedRanges = true
        }
        assertTrue("More than 256 ranges must be rejected", rejectedRanges)
    }

    @Test
    fun transcriptionEventsRoundTripAndSplitOversizedPayloads() {
        val events = listOf(
            TranscriptionEvent.Queued(ahead = 1),
            TranscriptionEvent.Started(ModelCatalog.PARAKEET_TDT_V2_ID, "r1", 3_600_000L),
            TranscriptionEvent.Segments(
                range = AudioRange(0L, 30_000L),
                segments = listOf(
                    TranscriptSegment(100L, 2_500L, "Welcome back to the show."),
                    TranscriptSegment(2_800L, 6_100L, "Today we talk about local audio."),
                ),
                isPreview = false,
            ),
            TranscriptionEvent.Segments(
                range = AudioRange(119_000L, 125_000L),
                segments = listOf(TranscriptSegment(119_500L, 124_000L, "Quick preview.")),
                isPreview = true,
            ),
            TranscriptionEvent.Progress(60_000L, 3_600_000L, TranscriptionThermalState.REDUCED),
            TranscriptionEvent.ThermalChanged(TranscriptionThermalState.PAUSED),
            TranscriptionEvent.Completed(3_600_000L),
            TranscriptionEvent.Failed(InferenceError(InferenceErrorCode.BUSY, "Cooling down"), resumable = true),
            TranscriptionEvent.Cancelled,
        )
        for (ev in events) {
            val (type, payload) = TranscriptionWire.encodeEventPayload(ev)
            assertEquals(ev, TranscriptionWire.decodeEventPayload(type, payload))
        }

        // Oversized callback splits cleanly under 4 KiB custom limit while preserving full [0, 30000) range
        val bigSegs = (0 until 100).map { i ->
            TranscriptSegment(
                startMs = i * 300L,
                endMs = i * 300L + 250L,
                text = "Segment number $i with enough words to exceed a small Binder callback threshold quickly.",
            )
        }
        val oversized = TranscriptionEvent.Segments(AudioRange(0L, 30_000L), bigSegs, isPreview = false)
        val splits = TranscriptionWire.splitOversizedSegments(oversized, maxBytes = 4 * 1024)
        assertTrue("Expected multiple splits", splits.size > 1)
        assertEquals(0L, splits.first().range.startMs)
        assertEquals(30_000L, splits.last().range.endMs)
        assertEquals(bigSegs.size, splits.sumOf { it.segments.size })
        for (split in splits) {
            val (_, json) = TranscriptionWire.encodeEventPayload(split)
            assertTrue(json!!.toByteArray(Charsets.UTF_8).size <= 4 * 1024)
        }
    }

    @Test
    fun asrCatalogManifestHasVerifiedChecksumsAndExactByteTotals() {
        val asr = ModelCatalog.asrById(ModelCatalog.PARAKEET_TDT_V2_ID)!!
        assertTrue(ModelCatalog.isAsrModel(asr.id))
        assertEquals(5, asr.assets.size)
        assertEquals(asr.assets.sumOf { it.sizeBytes }, asr.expectedBytes)
        assertTrue(asr.assets.all { it.sha256.length == 64 && it.sizeBytes > 0L && it.url.startsWith("https://") })
        // Gemma catalog stays strictly separate from ASR
        assertFalse(ModelCatalog.LOCAL_MODELS.any { it.id == asr.id })
        assertTrue(ModelCatalog.ALL_MODELS.any { it.id == asr.id })
    }

    @Test
    fun localInferenceSchedulerEnforcesMutualExclusionAndPreemptsBackground() = runBlocking {
        val gemmaUnloads = AtomicInteger(0)
        val asrUnloads = AtomicInteger(0)
        val scheduler = LocalInferenceScheduler(
            unloadGemma = { gemmaUnloads.incrementAndGet() },
            unloadAsr = { asrUnloads.incrementAndGet() },
        )

        // 1. Acquire GEMMA, then switch to ASR -> must unload GEMMA first!
        scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
            assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
        }
        assertEquals(0, gemmaUnloads.get())

        val bgStarted = CompletableDeferred<Unit>()
        val bgPreempted = AtomicBoolean(false)
        val bgJob = async {
            scheduler.withSlot(
                slot = LocalModelSlot.ASR,
                priority = LocalWorkPriority.BACKGROUND,
                onPreempt = { bgPreempted.set(true) },
            ) { lease ->
                bgStarted.complete(Unit)
                while (!lease.isPreempted) {
                    delay(5L)
                }
            }
        }

        bgStarted.await()
        assertEquals(1, gemmaUnloads.get())
        assertEquals(LocalModelSlot.ASR, scheduler.currentResidentSlot())

        // 2. Interactive GEMMA arrives -> preempts background ASR and unloads ASR before loading GEMMA!
        scheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
            assertTrue(bgPreempted.get())
            assertEquals(1, asrUnloads.get())
            assertEquals(LocalModelSlot.GEMMA, scheduler.currentResidentSlot())
        }
        bgJob.await()
    }
}
