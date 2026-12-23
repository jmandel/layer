package dev.mandel.layer.leaf

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.LeafDb
import dev.mandel.layer.leaf.margin.*
import dev.mandel.layer.leaf.reader.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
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
    private val allowed = Boundary(3, "Nell crossed the river. ", "Nell took the key.")
    private val evidence = Prefix("one", allowed).collect(Question.Explain, listOf(Block("one",1,0,"The key was lost.")))
    private val packet = evidence.prompt(Question.Explain, "", false, 4096, 256)!!

    @Test fun everySuffixAndRoute() {
        for (task in Question.entries) for (onPhone in listOf(true,false)) {
            fun build(suffix: String): Prompt? {
                val cut = allowed.copy(selection = if (task == Question.Who) "Nell" else allowed.selection)
                val blocks = listOf(Block("one",2,0,"Nell came home."), Block("one",3,0,"Nell $suffix"),
                    Block("wrong",0,0,suffix), Block("one",4,0,suffix))
                return Prefix("one",cut).collect(task, blocks).prompt(task,"French",onPhone,8192,512)
            }
            val prompt = build("FUTURE")!!
            assertFalse(prompt.body.contains("FUTURE"))
            repeat(100) { assertEquals(prompt, build("SPOILER $it".repeat(it))) }
        }
    }

    @Test fun recapKeepsWithinChapterOrder() {
        val source = listOf(Block("one", 1, 2, "Third."), Block("one", 1, 0, "First."),
            Block("one", 0, 0, "Project Gutenberg License"), Block("one", 1, 1, "Second."))
        val recap = Prefix("one", Boundary(2, "Fourth.")).collect(Question.Recap, source)
        val expected = listOf("First.", "Second.", "Third.", "Fourth.")
        assertEquals(expected, recap.previous.inReadingOrder().map { it.text })
        assertEquals(expected, recap.prompt(Question.Recap, "", true, 4096, 256)!!.excerpts)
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

    @Test fun outputAndContext() {
        assertNull(evidence.prompt(Question.Explain,"",true,128,100))
        assertFalse(packet.cited("The queen"))
        assertFalse(packet.cited("Wrong [999]"))
        assertFalse(packet.cited("Mixed [1] [abc]"))
        assertTrue(packet.cited("Supported [1]"))
        assertNull(evidence.prompt(Question.Translate,"English\nFUTURE",false,null,null))
    }

    @Test fun grantsPinnedAndNoFallback() {
        assertEquals(local,caps.preferred())
        assertEquals(cloud,caps.copy(localGranted = false).preferred())
        assertEquals(cloud,caps.copy(models = listOf(cloud,local.copy(availability = Availability.DOWNLOADABLE))).preferred())
        val requests = mutableListOf<InferenceRequest>()
        runBlocking {
            suspend fun call(m: ModelInfo, info: Capabilities, ok: Boolean, active: Boolean = true,
                             reason: FinishReason = FinishReason.STOP) =
                generate(packet,m,info,ok,{ active },{}) {
                    requests.add(it)
                    flowOf(InferenceEvent.Delta("Key [1]"), InferenceEvent.Completed(Usage(),reason))
                }
            call(cloud,caps,false)
            call(local,caps.copy(localGranted = false),true)
            call(cloud,caps.copy(cloudGranted = false),true)
            call(cloud,caps,true,false)
            assertTrue(requests.isEmpty())
            assertTrue(call(local,caps,false) is Answer.Cited)
            assertEquals(Privacy.LOCAL_ONLY,requests.single().privacy)
            assertTrue(call(cloud,caps,true,reason = FinishReason.LENGTH) is Answer.Rejected)
            assertEquals(Target.Model("account","cloud"),requests.last().target)
            assertEquals(Privacy.ALLOW_CLOUD,requests.last().privacy)
            assertEquals(listOf(Part.Text(packet.body)),requests.last().parts)
            assertFalse(requests.last().conversation)
            assertEquals(2,requests.size)
        }
    }

    @Test fun cancelDuringGeneration() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val job = launch {
            generate(packet,cloud,caps,true,{true},{}) { flow {
                try { started.complete(Unit); awaitCancellation() } finally { cancelled.complete(Unit) }
            } }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(cancelled.isCompleted)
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
            val cut = Boundary(1, selection = "Nell")
            val prompt = index.evidence(cut,Question.Who).prompt(Question.Who,"",true,null,null)!!
            assertTrue(prompt.body.contains("key"))
            assertFalse(prompt.body.contains("Invisible"))
            assertFalse(prompt.body.contains("FUTURE"))
            index.save(1,listOf("Nell queen"))
            assertEquals(prompt,index.evidence(cut,Question.Who).prompt(Question.Who,"",true,null,null))
            assertTrue(index.evidence(Boundary(0), Question.Recap).previous.isEmpty())
        }
    }
}
