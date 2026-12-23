package dev.mandel.layer.leaf

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.LeafDb
import dev.mandel.layer.leaf.margin.*
import dev.mandel.layer.leaf.reader.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class MarginTest {
    private val local = ModelInfo("gemma",Provider.GEMMA,"local","Local",setOf(InputModality.TEXT))
    private val cloud = ModelInfo("cloud",Provider.OPENAI_API,"account","Cloud",setOf(InputModality.TEXT))
    private val caps = Capabilities(1, listOf(cloud,local), emptyList(), emptyMap(), true, true)
    private val book = Book("one", "Childhood’s Favorites", "Mother Goose", "EPUB", 0, true, false, emptySet(), emptyList())
    private val cut = Boundary(3, "Choose a story", "diddle diddle", "Nursery Rhymes", "Hey ")
    private val draft = MarginDraft("Why does it repeat?\nExplain [briefly].")
    private val packet = draft.prompt(book, cut, 4096, 256)!!

    @Test fun exactQuestionAndOptionalContext() {
        val noise = listOf(Block("one", 2, 0, "Woodcut edition"))
        assertEquals(packet, draft.prompt(book, cut, 4096, 256, noise))
        val question = """Question: Why does it repeat?
Explain [briefly].

Please answer my question about this passage without revealing later events or the ending."""
        assertEquals("""I am reading "Childhood’s Favorites" by Mother Goose (Nursery Rhymes).

Here is the highlighted passage:
"diddle diddle"

Context just before it:
"Hey"

$question""", packet.body)
        val bare = draft.copy(includeBook = false).prompt(book, cut, null, null, noise)!!
        assertEquals("Here is the highlighted passage:\n\"diddle diddle\"\n\n$question", bare.body)
        val pdf = draft.prompt(book.copy(author = "", format = "PDF"), Boundary(4, selection = "diddle diddle"), null, null)!!
        assertEquals("I am reading \"Childhood’s Favorites\" (Page 5).\n\n${bare.body}", pdf.body)
        for (starter in Starter.options(true)) {
            val prompt = draft.choose(starter).prompt(book, cut, null, null, noise)!!
            assertTrue(prompt.body.contains("Question: ${starter.question}\n\nPlease answer"))
            assertFalse(prompt.body.contains("Choose a story") || prompt.body.contains("Woodcut edition"))
        }
        assertNull(draft.prompt(book, cut, 128, 100))
        assertNull(draft.prompt(book, cut.copy(selection = "x".repeat(5000)), null, null))
        assertNull(draft.edit("  ").prompt(book, cut, null, null))
    }

    @Test fun freeFormWithoutSelection() {
        val question = MarginDraft("Why do rhymes repeat?")
        val page = Boundary(2, earlier = "Skip this.")
        val request = "Question: Why do rhymes repeat?\n\nPlease answer my question without revealing later events or the ending."
        assertEquals("I am reading \"Childhood’s Favorites\" by Mother Goose (Section 3).\n\n$request",
            question.prompt(book, page, null, null)!!.body)
        assertEquals(request, question.copy(includeBook = false).prompt(book, page, null, null)!!.body)
    }

    @Test fun onlyExplicitRecapUsesVerifiedPrefixInOrder() {
        val boundary = Boundary(2, "Fourth.")
        val recap = draft.choose(Starter.Recap)
        val source = listOf(Block("one", 1, 2, "Third."), Block("one", 1, 0, "First."),
            Block("one", 0, 0, "Project Gutenberg License"), Block("one", 1, 1, "Second."))
        val body = recap.prompt(book, boundary, null, null, source)!!.body
        assertEquals("""I am reading "Childhood’s Favorites" by Mother Goose (Section 3).

Here are passages from what I have read so far:
"First."

"Second."

"Third."

"Fourth."

Question: ${recap.question}

Please answer my question without revealing later events or the ending.""", body)
        assertFalse(body.contains("Gutenberg"))
        repeat(100) {
            val suffix = "SPOILER $it".repeat(it)
            val future = listOf(Block("one",2,0,suffix), Block("wrong",0,0,suffix), Block("one",3,0,suffix))
            assertEquals(body, recap.prompt(book, boundary, null, null, source + future)!!.body)
        }
        assertFalse(recap.usesHistory(cut))
        assertNull(recap.copy(includeBook = false).prompt(book, boundary, null, null, source))
        for (input in listOf(draft, recap.edit("Something else?"), draft.choose(Starter.Themes))) {
            assertFalse(input.usesHistory(boundary))
            val output = input.prompt(book, boundary, null, null, source)!!.body
            assertFalse(output.contains("First.") || output.contains("Fourth."))
        }
    }

    @Test fun exactPdfOnly() {
        val text = "FUTURE-column \uD83D\uDD11 Nell NEXT"
        val range = Passage(2,text.indexOf("Nell"),text.indexOf("Nell")+4,"Nell")
        assertEquals(Boundary(2, "", "Nell"), Boundary.pdf(2,text,range))
        assertNull(Boundary.pdf(3,text,range))
        assertNull(Boundary.pdf(2,text,range.copy(quote = "NEXT")))
        val from = text.indexOf("\uD83D")
        assertNull(Boundary.pdf(2,text,Passage(2,from,from+1,"\uD83D")))
    }

    @Test fun stagesAndTokensArriveBeforeCompletionWithoutCitations() = runBlocking {
        val progress = mutableListOf<String>()
        val stream = mutableListOf<String>()
        val result = generate(packet, local, caps, false, { true }, { progress += it }, { stream += it }) {
            flow {
                emit(InferenceEvent.Queued(1))
                assertEquals("Waiting for another on-device AI request to finish…", progress.last())
                emit(InferenceEvent.Progress("Opening Gemma 4 E2B…"))
                assertEquals("Opening Gemma 4 E2B…", progress.last())
                emit(InferenceEvent.Delta("A refrain"))
                assertEquals("A refrain", stream.single())
                emit(InferenceEvent.Delta(" [repeated phrase]."))
                assertEquals("A refrain [repeated phrase].", stream.last())
                emit(InferenceEvent.Completed(Usage(), FinishReason.STOP))
            }
        }
        assertEquals(Answer.Complete, result)
    }

    @Test fun cloudReviewPinsExactPromptAndModel() = runBlocking {
        val sent = mutableListOf<InferenceRequest>()
        val session = MarginSession(this, Mutex(), book, cut, { true }, { error("Unexpected history") }, { caps }) {
            sent.add(it)
            flowOf(InferenceEvent.Delta("Good question."), InferenceEvent.Completed(Usage(), FinishReason.STOP))
        }
        session.edit(draft)
        session.ask(cloud, true)
        yield()
        val stale = requireNotNull(session.review)
        assertEquals(packet.body, stale.prompt.body)
        session.edit(draft.edit("What is this rhyme?"))
        session.ask(cloud, true, stale)
        assertNull(session.review)
        session.ask(cloud, true)
        yield()
        val review = requireNotNull(session.review)
        session.ask(local, true, review)
        session.ask(cloud, true, stale)
        session.ask(cloud, false)
        assertFalse(session.running)
        assertTrue(sent.isEmpty())
        session.ask(cloud, true, review)
        session.ask(cloud, true, review)
        yield()
        assertEquals(listOf(Part.Text(review.prompt.body)), sent.single().parts)
        assertEquals(review, session.sent)
        assertTrue(session.canSave)
        session.ask(cloud, false)
        yield()
        assertEquals(2, sent.size)
    }

    @Test fun retryWaitsForCancelledStreamCleanup() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        var count = 0
        val session = MarginSession(this, Mutex(), book, cut, { true }, { error("Unexpected history") }, { caps }) {
            flow {
                count++
                if (count == 1) try {
                    emit(InferenceEvent.Delta("Stale"))
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cleanup.complete(Unit); release.await() }
                }
                emit(InferenceEvent.Delta("Fresh"))
                emit(InferenceEvent.Completed(Usage(), FinishReason.STOP))
            }
        }
        session.edit(draft)
        session.ask(local, true)
        session.ask(local, true)
        yield()
        assertEquals("Stale", session.answer)
        session.clear()
        withTimeout(3000) { cleanup.await() }
        session.ask(local, true)
        yield()
        assertTrue(session.running)
        assertEquals("", session.answer)
        assertEquals(1, count)
        release.complete(Unit)
        withTimeout(3000) { while (session.running) yield() }
        session.ask(local, true)
        yield()
        assertEquals("Fresh", session.answer)
        assertEquals(2, count)
    }

    @Test fun grantsPinnedAndNoFallback() {
        assertEquals(local,caps.preferred())
        assertEquals(cloud,caps.copy(localGranted = false).preferred())
        assertEquals(cloud,caps.copy(models = listOf(cloud,local.copy(availability = Availability.DOWNLOADABLE))).preferred())
        val requests = mutableListOf<InferenceRequest>()
        runBlocking {
            suspend fun call(m: ModelInfo, info: Capabilities, ok: Boolean, active: Boolean = true,
                             reason: FinishReason = FinishReason.STOP) =
                generate(packet,m,info,ok,{ active },{},{}) {
                    requests.add(it)
                    flowOf(InferenceEvent.Delta("Key"), InferenceEvent.Completed(Usage(),reason))
                }
            call(cloud,caps,false)
            call(local,caps.copy(localGranted = false),true)
            call(cloud,caps.copy(cloudGranted = false),true)
            call(cloud,caps,true,false)
            assertTrue(requests.isEmpty())
            assertEquals(Answer.Complete, call(local,caps,false))
            assertEquals(Privacy.LOCAL_ONLY,requests.single().privacy)
            assertEquals(Answer.Truncated, call(cloud,caps,true,reason = FinishReason.LENGTH))
            assertEquals(Target.Model("account","cloud"),requests.last().target)
            assertEquals(Privacy.ALLOW_CLOUD,requests.last().privacy)
            assertEquals(listOf(Part.Text(packet.body)),requests.last().parts)
            assertFalse(requests.last().conversation)
            assertEquals(2,requests.size)
        }
    }

}
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IndexTest {
    @Test fun cacheRewindAndReadium() {
        val app = RuntimeEnvironment.getApplication()
        LeafDb(app).use { db ->
            val index = Index(db,"book")
            runBlocking {
                Books(app).open(epub(app.cacheDir)).use {
                    index.prepare(it.reader(), 1) {}
                }
            }
            index.save(1, listOf("Nell FUTURE"))
            val blocks = index.recap(Boundary(1))
            assertTrue(blocks.any { "key" in it.text })
            assertTrue(blocks.none { "Invisible" in it.text || "FUTURE" in it.text })
            index.save(1,listOf("Nell queen"))
            assertEquals(blocks, index.recap(Boundary(1)))
            assertTrue(index.recap(Boundary(0)).isEmpty())
        }
    }
}
