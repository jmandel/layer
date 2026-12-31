package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.SynthesisCapability
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.helm.call.CallManager
import dev.mandel.layer.helm.call.CallSpec
import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.DriverConfig
import dev.mandel.layer.helm.call.TtsVoice
import dev.mandel.layer.helm.call.resolveSpeech
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CallVoiceTest {
    private val supertonic = SynthesisCapability("supertonic-3-tts-int8", "Supertonic 3 TTS", Availability.READY, 10,
        family = "supertonic", isDefault = true)
    private val zonos = SynthesisCapability("zonos3-mini", "ZONOS3-Mini Voice Clone", Availability.READY, 1,
        family = "zonos", supportsCloning = true, savedVoiceName = "Grandpa", savedVoiceId = "one")
    private fun options(vararg voices: SynthesisCapability, protocol: Int = 8) = VoiceOptions(true, protocol, voices.toList())

    @Test fun voicesAreNamedForWhatWillSpeak() {
        val all = options(supertonic, zonos)
        assertEquals("Supertonic 3 (default)", all.name(TtsVoice.DEFAULT, 0))
        assertEquals("Grandpa (cloned)", all.name(TtsVoice.SAVED_CLONE, 0))
        assertEquals("Recorded clip (9.8 s)", all.name(TtsVoice.RECORDED_CLONE, 9_800))
        // The default is a stock voice even when the model is known for cloning.
        assertEquals("ZONOS3-Mini (default)", options(zonos.copy(isDefault = true)).name(TtsVoice.DEFAULT, 0))
        assertEquals("Android system voice (default)", options(supertonic, protocol = 7).name(TtsVoice.DEFAULT, 0))
        assertEquals("Default", VoiceOptions(false, 7, emptyList()).name(TtsVoice.DEFAULT, 0))
    }

    /** A voice offered here must be one approval accepts, and one refused here must be one it rejects. */
    @Test fun offersExactlyWhatApprovalAccepts() {
        val missing = Availability.DOWNLOADABLE
        for (voices in listOf(listOf(supertonic, zonos), listOf(supertonic, zonos.copy(availability = missing)),
            listOf(supertonic.copy(availability = missing), zonos.copy(savedVoiceId = null)), emptyList())) {
            for (protocol in 7..9) for (voice in TtsVoice.entries) {
                val caps = InferenceWire.decodeCapabilitiesJson("{}")
                    .copy(localGranted = true, ttsProtocolVersion = protocol, synthesis = voices)
                assertEquals("$voice $protocol $voices", runCatching { resolveSpeech(voice, caps, "clip") }.isSuccess,
                    options(*voices.toTypedArray(), protocol = protocol).problem(voice) == null)
            }
        }
    }

    @Test fun reasonsSayWhatToDo() {
        assertTrue("Update Layer" in options(supertonic, zonos, protocol = 7).problem(TtsVoice.SAVED_CLONE)!!)
        assertTrue("isn't installed" in options(supertonic).problem(TtsVoice.RECORDED_CLONE)!!)
        assertTrue("downloading" in options(zonos.copy(availability = Availability.DOWNLOADING)).problem(TtsVoice.ZONOS)!!)
        assertTrue("No voice saved" in options(zonos.copy(savedVoiceId = null)).problem(TtsVoice.SAVED_CLONE)!!)
        assertEquals("Too short. Speak for at least 3 seconds.", recordingProblem(IllegalArgumentException("x"), 2_950))
        assertEquals("Couldn't hear you. Try again.", recordingProblem(IllegalArgumentException("x"), 3_000))
        assertEquals("Finish the ongoing call first.", recordingProblem(IllegalStateException("Finish the ongoing call first."), 0))
    }

    @Test fun fastVoiceOffersCloudModelsAndNamesTheOneItWillUse() {
        val local = ModelChoice("Gemma · On this phone", ModelChoice.ON_PHONE, "gemma")
        val flash = ModelChoice("Flash · OpenRouter", "openrouter", "google/flash")
        val haiku = ModelChoice("Haiku · OpenRouter", "openrouter", "anthropic/haiku")
        val models = listOf(ModelChoice(), local, flash, haiku)
        assertEquals(listOf(flash, haiku), fastModels(models))
        for (selector in listOf("", "fast", "fast-local")) {
            assertEquals(FastModel("Chat default (${haiku.label})", null), fastModel(selector, haiku, models))
        }
        assertEquals("Chat default (${flash.label})", fastModel("", local, models).label)
        val tier = setOf("openrouter" to "anthropic/haiku")
        assertEquals("Fast default (${haiku.label})", fastModel("", flash, models, tier).label)
        assertEquals("Chat default (${flash.label})", fastModel("", flash, models, setOf("openrouter" to "gone")).label)
        assertEquals(haiku, fastModel("haiku", flash, models).choice)
        // What the picker saves has to lead back to the same model.
        for (model in fastModels(models)) assertEquals(model, fastModel(model.selector(), null, models).choice)
        assertNotNull(fastModel("local", flash, models).problem)
        assertNotNull(fastModel("no-such-model", flash, models).problem)
    }

    @Test fun fastVoiceNeedsAConnectedCloudModel() {
        val auto = ModelChoice()
        val local = ModelChoice("Gemma · On this phone", ModelChoice.ON_PHONE, "gemma")
        val flash = ModelChoice("Flash · OpenRouter", "openrouter", "google/flash")
        val gpt = ModelChoice("GPT · ChatGPT", "chatgpt", "gpt")
        for (selector in listOf("", "fast", "fast-local", "auto", "local", "openrouter/google/flash")) for (chat in listOf(null, auto, local, flash)) {
            assertTrue("Checking Layer" in fastModel(selector, chat, emptyList()).problem!!)
            for (models in listOf(listOf(auto), listOf(auto, local))) {
                assertTrue("$selector $chat $models", "needs a cloud model" in fastModel(selector, chat, models).problem!!)
            }
        }
        // The chat's own account is gone, though another could do.
        for (selector in listOf("", "fast", "fast-local")) {
            val gone = fastModel(selector, flash, listOf(auto, local, gpt))
            assertEquals("Chat default (${flash.label})", gone.label)
            assertTrue("no longer connected" in gone.problem!!)
        }
        assertNotNull(fastModel(flash.selector(), gpt, listOf(auto, gpt)).problem)
        assertNull(fastModel(gpt.selector(), flash, listOf(auto, gpt)).problem)
        // Its account no longer lists the model, but still runs it.
        assertNull(fastModel("", flash, listOf(auto, flash.copy(modelId = "google/newer"))).problem)
        for (chat in listOf(null, auto, local, gpt)) assertNull(fastModel("", chat, listOf(auto, local, gpt)).problem)
    }

    @Test fun approvalIsOnlyForTheSavedVoiceShown() = runBlocking {
        val dir = Files.createTempDirectory("voice").toFile()
        val db = ChatDb(File(dir, "chats.db"), File(dir, "old"))
        try {
            val app = RuntimeEnvironment.getApplication()
            // Layer's voice changes after the card is drawn, and Helm hears of it before the tap is handled.
            var synthesis = listOf(supertonic, zonos)
            val manager = CallManager(app, db, LayerInference(app), displayedSynthesis = { synthesis }, capabilities = {
                InferenceWire.decodeCapabilitiesJson("{}").copy(localGranted = true, ttsProtocolVersion = 8, synthesis = synthesis)
            })
            val id = manager.requestCall("chat", CallSpec("+9995550100", "test", driver = DriverConfig.Script(TtsVoice.SAVED_CLONE))).id
            val shown = manager.detail(id).value!!
            val rendered = options(supertonic, zonos)
            assertEquals("one", rendered.savedVoiceId)
            synthesis = listOf(supertonic, zonos.copy(savedVoiceId = "two"))
            val refused = runCatching { manager.approveShown(shown, rendered) }.exceptionOrNull()
            assertTrue("$refused", "Saved voice changed" in refused?.message.orEmpty())
            assertEquals(CallState.AWAITING_OWNER, manager.detail(id).value!!.summary.state)
            assertNull(manager.detail(id).value!!.grant)
            // Shown again as it is now, it goes through.
            manager.approveShown(shown, options(*synthesis.toTypedArray()))
            assertEquals("two", manager.detail(id).value!!.approvedSpeech!!.savedVoiceId)
            manager.hangup(id)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun previewLetsGoOfTheAudioBeforeItFinishes() = runBlocking {
        var finished = false
        playPcm { finish, play ->
            play(ByteArray(3_200))
            finish()
            finished = true
            assertTrue("The track should be released", runCatching { play(ByteArray(2)) }.isFailure)
        }
        assertTrue(finished)
    }

    @Test fun changingTheVoiceKeepsTheRest() {
        val fast = DriverConfig.Cascade("openrouter/x", 1.2f, "Be brief", false)
        assertEquals(fast.copy(tts = TtsVoice.ZONOS), fast.withVoice(TtsVoice.ZONOS))
        assertEquals(DriverConfig.Script(TtsVoice.SAVED_CLONE), DriverConfig.Script().withVoice(TtsVoice.SAVED_CLONE))
        val live = DriverConfig.GeminiLive("m", "v")
        assertSame(live, live.withVoice(TtsVoice.ZONOS))
    }
}
