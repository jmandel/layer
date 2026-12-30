package dev.mandel.layer.client.inference

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LayerInferenceSearchTest {
    private val query = SearchRequest("example")
    private val reply = SearchResult.Success("brave", SearchKind.WEB, emptyList())
    private val submitted = CompletableDeferred<String>()
    private val cancelled = mutableListOf<String>()
    private var version = 9
    private var death: IBinder.DeathRecipient? = null
    private var respond: (IInferenceCallback) -> Unit = {}
    private val remote = object : ILayerInference.Stub() {
        override fun getProtocolVersion() = version
        override fun getCapabilities(callback: IInferenceCallback) = Unit
        override fun submit(id: String, request: Bundle, fds: Array<ParcelFileDescriptor>, callback: IInferenceCallback) {
            assertTrue(fds.isEmpty())
            assertTrue(SearchWire.isSearchRequest(request))
            assertEquals(query, SearchWire.decodeRequest(request))
            submitted.complete(id)
            respond(callback)
        }
        override fun cancel(id: String) { cancelled += id }
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            death = null
            return true
        }
        override fun reprioritize(id: String, anchorMs: Long) = Unit
        override fun prewarm(id: String, chat: Boolean) = Unit
        override fun searchCloudModels(query: Bundle, callback: IInferenceCallback) = Unit
        override fun setCloudModelOffered(account: String, model: String, offered: Boolean, callback: IInferenceCallback) = Unit
        override fun setCloudModelOffer(offer: Bundle, callback: IInferenceCallback) = Unit
    }

    private fun client(): LayerInference {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                conn.onServiceConnected(service.component, remote)
                return true
            }
        }
        shadowOf(context.packageManager).addServiceIfNotPresent(
            android.content.ComponentName("dev.mandel.layer", LayerInference.SERVICE_CLASS))
        return LayerInference(context)
    }

    @Test fun oldServiceNeverReceivesSearch() = runBlocking {
        version = 8
        assertEquals(InferenceErrorCode.VERSION_UNSUPPORTED, (client().search(query) as SearchResult.Failed).error.code)
        assertFalse(submitted.isCompleted)
    }

    @Test fun firstResultWinsAndDeathRecipientIsRemoved() = runBlocking {
        respond = {
            it.onEvent(SearchWire.encodeResult(reply))
            it.onEvent(InferenceWire.encodeEvent(InferenceEvent.Cancelled))
        }
        assertEquals(reply, client().search(query))
        assertNull(death)
        assertTrue(cancelled.isEmpty())
    }

    @Test fun binderDeathInterruptsSearch() = runBlocking {
        respond = { death!!.binderDied() }
        assertEquals(InferenceErrorCode.INTERRUPTED, (client().search(query) as SearchResult.Failed).error.code)
        assertNull(death)
    }

    @Test fun timeoutCancelsRemoteWork() = runBlocking {
        assertEquals(InferenceErrorCode.NETWORK, (client().search(query, 250) as SearchResult.Failed).error.code)
        assertTrue(submitted.isCompleted)
        assertEquals(listOf(submitted.await()), cancelled)
        assertNull(death)
    }

    @Test fun cancellationPropagates() = runBlocking {
        val job = launch { client().search(query) }
        val id = withTimeout(5000) { submitted.await() }
        job.cancelAndJoin()
        assertEquals(listOf(id), cancelled)
        assertNull(death)
    }
}
