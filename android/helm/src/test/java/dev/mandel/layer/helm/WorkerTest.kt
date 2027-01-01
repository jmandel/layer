package dev.mandel.layer.helm

import android.app.Notification
import dev.mandel.layer.helm.call.CallTurn
import android.app.NotificationManager
import android.content.ContextWrapper
import dev.mandel.layer.helm.server.IHelmServer
import android.database.sqlite.SQLiteDatabase
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** What becomes of what the owner says to a chat that's working. */
@RunWith(RobolectricTestRunner::class)
class WorkerTest {
    @Test fun runningJsPublishesPlanChangesButOwnerClearWaitsForIdle() = test {
        val h = Helm()
        ScratchStore(h.root.resolve("scratch.db"), h.store::chat).use { scratch ->
            val written = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            h.model = { if (it == 1) calls("plan") else says("done") }
            h.tool = {
                val chat = h.chat
                h.chats.db.on {
                    scratch.call(chat, chat.leaf!!, JSONObject().put("action", "put").put("key", "plan")
                        .put("json", """[{"text":"Still running"}]"""))
                }
                written.complete(Unit)
                finish.await()
                "ok"
            }
            fun clear() {
                val leaf = h.chat.leaf!!
                h.worker.idle(C, go = false) { h.chats.db.on { scratch.clearPlan(C, leaf) } }
            }
            h.say("start")
            withTimeout(5000) { written.await() }
            val revision = scratch.revision.value
            assertTrue(revision > 0)
            clear()
            assertEquals(revision, scratch.revision.value)
            assertTrue(scratch.checklist(h.chat)!!.active)
            finish.complete(Unit)
            h.worker.join(C)
            clear()
            assertTrue(scratch.revision.value > revision)
            assertNull(scratch.chatKey(h.chat, "plan"))
        }
    }

    @Test fun callNotificationOpensItsLiveTranscriptPrivately() {
        val app = RuntimeEnvironment.getApplication()
        fun posted(id: String) = RunService.callNotification(app, dev.mandel.layer.helm.call.CallSummary(id, C, "+12125550100",
            "+12125550100", "Cedar Street Dental", "goal", emptyList(), dev.mandel.layer.helm.call.DriverConfig.Script(),
            dev.mandel.layer.helm.call.CallState.ACTIVE, dev.mandel.layer.helm.call.DriverState.READY,
            dev.mandel.layer.helm.call.CallPhase.HUMAN, dev.mandel.layer.helm.call.AudioControl(), 1, null, null, 60), C)
        val first = posted("one")
        val second = posted("two")
        assertEquals(Notification.VISIBILITY_PRIVATE, first.visibility)
        assertEquals(listOf("Live transcript", "Hang up", "Take over"), first.actions.map { it.title.toString() })
        // A second call must not redirect the first one's notification.
        for ((id, notification) in listOf("one" to first, "two" to second))
            for (tap in listOf(notification.contentIntent, notification.actions[0].actionIntent))
                assertEquals(ActiveDest.Chat(C, ChatDetail.Call(C, id)),
                    MainActivity.chatDestination(shadowOf(tap).savedIntent) { it })
        val chat = MainActivity.intent(app, "child")
        assertEquals(ActiveDest.Chat("child"), MainActivity.chatDestination(chat) { it })
        assertEquals(ActiveDest.Chat("root", ChatDetail.Worker("child")), MainActivity.chatDestination(chat) { "root" })
    }

    @Test fun explicitNoticeUsesOnePrivateChatSlotEvenWhenVisible() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)
        val previous = MainActivity.showing
        val enabled = manager.areNotificationsEnabled()
        try {
            MainActivity.showing = C
            shadowOf(manager).setNotificationsEnabled(true)
            assertTrue(RunService.notice(app, C, "first", "old"))
            assertTrue(RunService.notice(app, C, "final", "ready"))
            val posted = manager.activeNotifications.single { it.tag == C }.notification
            assertEquals("done", posted.channelId)
            assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
            assertEquals("final", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("ready", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(C, shadowOf(requireNotNull(posted.contentIntent)).savedIntent.getStringExtra("chat"))
            RunService.clear(app, C)
            assertFalse(manager.activeNotifications.any { it.tag == C })
            shadowOf(manager).setNotificationsEnabled(false)
            assertFalse(RunService.notice(app, C, "disabled", "ignored"))
        } finally {
            shadowOf(manager).setNotificationsEnabled(enabled)
            MainActivity.showing = previous
            RunService.clear(app, C)
        }
    }

    @Test fun lastNoticePostsBeforeChainedWakeAndSuppressesGenericCompletion() = test {
        val h = Helm()
        val wake = h.event()
        val seen = mutableListOf<TurnAuthority>()
        h.model = { n ->
            seen += h.worker.authority(C)
            if (n == 1) {
                h.worker.queueNotice(C, "old", "first")
                h.worker.queueNotice(C, "new", "last")
                h.worker.wake(wake)
            } else assertEquals(listOf("new" to "last"), h.notices)
            says("done")
        }
        h.say("start")
        assertTrue(withTimeout(5000) { h.completion.await() })
        assertEquals(listOf(TurnAuthority.Interactive, TurnAuthority.Resumption), seen)
        assertEquals(listOf("new" to "last"), h.notices)
    }

    @Test fun onlyPublicResumptionsCanQueueNotices() = test {
        for (privateData in listOf(false, true)) {
            val h = Helm()
            h.store.add(Chat(C, "Watch"))
            val accepted = CompletableDeferred<Boolean>()
            h.model = {
                accepted.complete(runCatching { h.worker.queueNotice(C, "Report", "ready") }.isSuccess)
                says("done")
            }
            val wake = WatchWake(C, "w", "Report", "match", privateData = privateData)
            withTimeout(5000) {
                assertTrue(h.worker.admitWatch(wake, false) { true })
                assertEquals(!privateData, accepted.await())
                assertEquals(!privateData, h.completion.await())
            }
            assertEquals(privateData, h.notices.isEmpty())
        }
    }

    @Test fun failedCancelledAndQuestionRunsDiscardCustomNotices() = test {
        for (ending in listOf("failure", "cancel", "question")) {
            val h = Helm()
            val ready = CompletableDeferred<Unit>()
            h.model = {
                h.worker.queueNotice(C, "stale", "discard")
                when (ending) {
                    "failure" -> error("failure")
                    "cancel" -> flow<InferenceEvent> { ready.complete(Unit); awaitCancellation() }
                    else -> questions(Questions.NAME)
                }
            }
            h.say("start")
            if (ending == "cancel") {
                withTimeout(5000) { ready.await() }
                h.worker.stop(C)
            }
            assertFalse(withTimeout(5000) { h.completion.await() })
            assertTrue(h.notices.isEmpty())
            if (ending == "question") assertTrue(h.chat.pendingQuestions() != null)
            if (ending == "failure") assertEquals(Entry.Kind.PROBLEM, h.chat.path.last().kind)
        }
    }

    @Test fun watchFailedInstallationUnwindsAndOwnerCanStopDuringBaseline() = test {
        for (stop in listOf(false, true)) {
            val h = Helm()
            val d = Device(h)
            if (stop) d.register = { token -> d.manager.stop(C, token) }
            else d.available = false
            d.arm()
            assertTrue(d.manager.watches.value.isEmpty())
            assertTrue(h.results.single().startsWith("error"))
            withTimeout(5000) { d.released.await() }
            assertEquals(1, d.stops.get())
            assertEquals(1, d.releases.get())
        }
    }

    @Test fun watchOwnerNowHasPriorityWhileWakeWaitsForLeave() = test {
        val h = Helm()
        val wake = h.event()
        val leaving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val contexts = mutableListOf<WatchWake?>()
        h.model = { contexts += h.worker.watchWake(C); says("answer") }
        h.leaving = { leaving.complete(Unit); release.await() }
        h.say("first")
        withTimeout(5000) { leaving.await() }
        assertTrue(h.worker.wake(wake))
        h.say("now", How.NOW)
        release.complete(Unit)
        h.over()
        assertEquals(listOf("first", "now"), h.told)
        assertEquals(listOf(null, null, wake), contexts)
    }

    @Test fun watchServiceLossCancelsAndPostsLocalNotice() = test {
        val h = Helm()
        val d = Device(h)
        d.arm()
        d.manager.serviceEnded()
        withTimeout(5000) {
            d.released.await()
            d.manager.notices.first { C in it }
        }
        assertTrue(d.manager.watches.value.isEmpty())
        assertEquals(2, h.asked.size)
    }

    @Test fun watchFallbackDetectsChangesWithoutEventsAndThreeFailuresEndSampling() = test {
        for (available in listOf(true, false)) {
            val h = Helm()
            val d = Device(h, fallbackMs = 100)
            d.arm()
            val result = CompletableDeferred<WatchWake>()
            h.model = { result.complete(requireNotNull(h.worker.watchWake(C))); says("answer") }
            d.available = available
            d.text = "Complete"
            val event = withTimeout(5000) { result.await() }
            assertEquals(if (available) "match" else "unavailable", event.reason)
            assertEquals(if (available) 2 else 4, d.samples.get())
            h.over()
        }
    }

    @Test fun identicalScreenRetriesAndSuccessfulFalseResetsFailures() = test {
        val h = Helm()
        val d = Device(h)
        d.arm()
        val result = CompletableDeferred<WatchWake>()
        h.model = { result.complete(requireNotNull(h.worker.watchWake(C))); says("done") }
        val attempts = AtomicInteger()
        d.predicate = {
            when (attempts.incrementAndGet()) {
                3 -> {
                    assertEquals(1, d.view.checks)
                    d.text = "next"
                    d.manager.dirty(7, d.view.id)
                    null
                }
                6 -> { assertEquals(2, d.view.checks); "true" }
                else -> throw TransientWatchFailure("Probe busy")
            }
        }
        d.text = "changed"
        d.manager.dirty(7, d.view.id)
        assertEquals("match", withTimeout(12000) { result.await() }.reason)
        h.over()
        assertEquals(6, attempts.get())
        assertEquals(3, h.asked.size)
    }

    @Test fun terminalErrorsWakeOnceAndDeadlineDiscardsDetails() = test {
        for (mode in listOf("transport", "predicate", "late")) {
            val h = Helm()
            val d = Device(h)
            d.arm()
            val result = CompletableDeferred<WatchWake>()
            h.model = { result.complete(requireNotNull(h.worker.watchWake(C))); says("done") }
            d.predicate = {
                if (mode == "transport") throw TransientWatchFailure("Probe busy")
                if (mode == "late") d.clock = 300000L
                error("Probe busy")
            }
            d.manager.checkNow(d.view.id)
            val event = withTimeout(8000) { result.await() }
            h.over()
            if (mode == "late") {
                assertEquals("timeout", event.reason)
                assertTrue(event.observations.getJSONObject(0).isNull("value"))
            } else {
                assertEquals("error", event.reason)
                assertEquals("manual", event.observations.getJSONObject(0).getString("kind"))
                val message = event.observations.getJSONObject(0).getJSONObject("value").getString("error")
                assertEquals(mode == "transport", "3 consecutive failures" in message)
            }
            assertEquals(if (mode == "transport") 4 else 2, d.probes.get())
            assertEquals(3, h.asked.size)
            assertTrue(d.manager.notices.value.isEmpty())
        }
    }

    @Test fun takeoverAndStopCancelRetries() = test {
        for (takeover in listOf(true, false)) {
            val h = Helm()
            val d = Device(h)
            d.arm()
            val failed = CompletableDeferred<Unit>()
            d.predicate = { failed.complete(Unit); throw TransientWatchFailure("Probe busy") }
            val token = d.view.id
            d.manager.checkNow(token)
            withTimeout(5000) {
                failed.await()
                d.manager.watches.first { it[C]?.checking == false }
            }
            if (takeover) d.manager.taken(7, token) else d.manager.stop(C)
            withTimeout(5000) { d.released.await() }
            delay(1100)
            assertEquals(2, d.probes.get())
            assertEquals(2, h.asked.size)
        }
    }

    @Test fun watchTimeoutWinsLateCheckAndDirtyDuringCheckOnlySchedulesOneFollowup() = test {
        val h = Helm()
        val d = Device(h)
        d.arm()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val result = CompletableDeferred<WatchWake>()
        h.model = { result.complete(requireNotNull(h.worker.watchWake(C))); says("done") }
        val token = d.view.id
        val deadline = 300000L
        d.predicate = {
            if (it == "First") {
                entered.complete(Unit)
                resume.await()
                null
            } else {
                d.clock = deadline
                "true"
            }
        }
        d.text = "First"
        d.manager.dirty(7, token)
        withTimeout(5000) { entered.await() }
        d.text = "Second"
        repeat(50) { d.manager.dirty(7, token) }
        assertEquals(2, d.probes.get())
        resume.complete(Unit)
        val event = withTimeout(5000) { result.await() }
        assertEquals("timeout", event.reason)
        assertTrue(event.observations.getJSONObject(0).isNull("value"))
        assertEquals(3, d.probes.get())
        h.over()
    }

    @Test fun watchReadyCanBeCancelledBeforeMutationOrDeliveredAfterAnswerStop() = test {
        for (mutate in listOf(true, false)) {
            val h = Helm()
            val d = Device(h)
            d.arm()
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            h.model = {
                if (it == 3) flow {
                    entered.complete(Unit)
                    resume.await()
                    emit(InferenceEvent.Delta("answer"))
                    emit(InferenceEvent.Completed(Usage()))
                } else says("continued")
            }
            h.say("How is it going?")
            withTimeout(5000) { entered.await() }
            d.text = "Complete"
            d.manager.checkNow(d.view.id)
            withTimeout(5000) { d.manager.watches.first { it[C]?.status == WatchStatus.Completed } }
            assertEquals(0, h.kills.get())
            if (mutate) {
                d.manager.beforeMutation(C)
                assertEquals(1, d.stops.get())
                assertEquals(0, d.releases.get())
                resume.complete(Unit)
            } else h.worker.stop(C)
            h.over()
            withTimeout(5000) { d.released.await() }
            assertEquals(if (mutate) 3 else 4, h.asked.size)
            assertEquals(1, d.releases.get())
        }
    }

    private inner class Device(val h: Helm, fallbackMs: Long = 12000) {
        @Volatile var clock = 0L
        val context = object : ContextWrapper(null) {
            override fun getNoBackupFilesDir() = h.root
        }
        val released = CompletableDeferred<Unit>()
        val stops = AtomicInteger()
        val releases = AtomicInteger()
        val samples = AtomicInteger()
        val probes = AtomicInteger()
        val binder = android.os.Binder()
        @Volatile var text = "Waiting"
        @Volatile var available = true
        @Volatile var allowed = true
        @Volatile var serving = true
        var register: (String) -> Unit = {}
        var predicate: suspend (String) -> String? = { if (it == "Complete") "true" else null }
        val server = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IHelmServer::class.java)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "topApp" -> "task"
                "startScreenWatch" -> register(args!![1] as String)
                "stopScreenWatch" -> stops.incrementAndGet()
                "releaseScreen" -> { releases.incrementAndGet(); released.complete(Unit) }
                "snapshotScreenText" -> {
                    samples.incrementAndGet()
                    if (available) """{"app":"task","text":"$text","lines":["$text"],"truncated":false}"""
                    else """{"error":"unavailable"}"""
                }
                else -> error(method.name)
            }
        } as IHelmServer
        val manager = ScreenWatchSession(context, h.scope, h.worker, h.store, { allowed }, { it === server }, { serving }, { clock }, fallbackMs, retryMs = { 50L }) { request, _ ->
            probes.incrementAndGet()
            assertFalse(h.store.run(C)?.operations?.isLocked == true)
            val value = predicate(request.getJSONObject("sample").getString("text"))
            JSONObject().put("triggered", value != null).put("value", value).put("state", "{}")
        }
        val options get() = WatchSpec("Wait", WatchTrigger.Screen, check = "return false")
        val view get() = manager.watches.value.getValue(C)
        init {
            h.leaving = { manager.leave(h.store.run(C)!!) }
            h.model = { if (it == 1) calls("watch") else says("answer") }
        }

        suspend fun arm() {
            h.tool = {
                manager.start(C, server, options).also { manager.finishProgram(C, true) }
            }
            h.say("wait")
            h.over()
        }
    }

    @Test fun watchSurvivesProseAndTransfersToAutomaticContinuation() = test {
        val h = Helm()
        val d = Device(h)
        d.arm()
        assertNull(h.store.run(C))
        assertEquals(WatchStatus.Watching, d.view.status)
        val token = d.view.id
        val continuation = CompletableDeferred<WatchWake?>()
        val attached = mutableListOf<Int?>()
        h.model = {
            attached += h.store.run(C)?.screen
            if (it == 4) continuation.complete(h.worker.watchWake(C))
            says("answer")
        }
        h.say("How is it going?")
        h.over()
        assertEquals(token, d.view.id)
        assertEquals(0, d.releases.get())
        assertFalse(d.manager.stop(C, "old"))
        d.text = "Complete"
        d.manager.dirty(7, token)
        assertEquals("match", withTimeout(5000) { continuation.await() }?.reason)
        h.over()
        withTimeout(5000) { d.released.await() }
        assertEquals(listOf(7, 7), attached)
        assertEquals(1, d.releases.get())
        assertEquals(1, d.stops.get())
        assertEquals(listOf("wait", "How is it going?"), h.told)
    }

    @Test fun watchInstallationDirtyAndCheckNowCoalesceAndRespectTokens() = test {
        val d = Device(Helm())
        d.register = { token -> repeat(20) { d.manager.dirty(7, token) } }
        d.arm()
        withTimeout(5000) { while (d.samples.get() < 2) delay(10) }
        assertEquals(1, d.probes.get())
        val token = d.view.id
        d.manager.dirty(7, "stale")
        d.manager.dirty(8, token)
        delay(650)
        assertEquals(2, d.samples.get())
        d.manager.checkNow(token)
        withTimeout(5000) { while (d.probes.get() < 2) delay(10) }
        val dispose = d.manager.preview(token)!!
        assertTrue(d.manager.stop(C, token))
        assertFalse(d.manager.stop(C, token))
        assertEquals(0, d.releases.get())
        dispose()
        dispose()
        withTimeout(5000) { d.released.await() }
        assertEquals(1, d.releases.get())
    }

    @Test fun initialMatchRequiresProgramCommit() = test {
        for (commit in listOf(false, true)) {
            val h = Helm()
            val d = Device(h)
            d.text = "Complete"
            h.tool = {
                d.manager.start(C, d.server, d.options).also {
                    assertEquals(!commit, d.manager.finishProgram(C, commit))
                }
            }
            h.say("watch")
            h.over()
            assertTrue(d.manager.watches.value.isEmpty())
            assertEquals(if (commit) 3 else 2, h.asked.size)
            withTimeout(5000) { d.released.await() }
        }
    }

    @Test fun durableAdmissionRefusesBusyChatsAndKeepsOwnerTurnsInteractive() = test {
        val h = Helm()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val roles = mutableListOf<TurnAuthority>()
        h.model = {
            roles += h.worker.authority(C)
            if (it == 2) flow {
                entered.complete(Unit)
                release.await()
                emit(InferenceEvent.Delta("done"))
                emit(InferenceEvent.Completed(Usage()))
            } else says("answer")
        }
        h.say("start")
        h.over()
        val first = WatchWake(C, "w-1", "News", "match")
        val next = first.copy(id = "w-2", deliveryId = newId())
        val run = async { h.worker.admitWatch(first, false) { true } }
        withTimeout(5000) { entered.await() }
        assertFalse(h.worker.admitWatch(next, false) { error("busy") })
        h.say("owner", How.NOW)
        release.complete(Unit)
        assertTrue(run.await())
        h.over()
        assertTrue(h.worker.admitWatch(next, true) { true })
        assertEquals(listOf(TurnAuthority.Interactive, TurnAuthority.Resumption,
            TurnAuthority.Interactive, TurnAuthority.Resumption), roles)
    }

    @Test fun watchStopAndBinderLossAreFencedByIdentity() = test {
        for (taken in listOf(true, false)) {
            val h = Helm()
            val d = Device(h)
            d.arm()
            val token = d.view.id
            d.manager.lost(android.os.Binder())
            d.manager.taken(7, "stale")
            assertEquals(token, d.view.id)
            val result = CompletableDeferred<Pair<WatchWake?, Int?>>()
            h.model = { result.complete(h.worker.watchWake(C) to h.store.run(C)?.screen); says("done") }
            if (taken) d.manager.taken(7, token) else d.manager.lost(d.binder)
            withTimeout(5000) { d.released.await() }
            if (!taken) {
                val (event, screen) = withTimeout(5000) { result.await() }
                assertEquals("unavailable", event?.reason)
                assertTrue(event?.expired == true)
                assertNull(screen)
            }
            h.over()
            assertTrue(d.manager.watches.value.isEmpty())
            assertEquals(if (taken) 2 else 3, h.asked.size)
        }
    }

    @Test fun lossWhileReadyDetachesTheCurrentRunAndKeepsTheOriginalMatch() = test {
        val h = Helm()
        val d = Device(h)
        d.arm()
        val token = d.view.id
        val release = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Pair<WatchWake?, Int?>>()
        h.model = { delivered.complete(h.worker.watchWake(C) to h.store.run(C)?.screen); says("done") }
        h.worker.start(C) { release.await() }
        assertEquals(7, h.store.run(C)?.screen)
        d.text = "Complete"
        d.manager.checkNow(token)
        withTimeout(5000) { d.manager.watches.first { it[C]?.status == WatchStatus.Completed } }
        d.manager.lost(d.binder)
        assertNull(h.store.run(C)?.sessionId)
        assertNull(h.store.run(C)?.screen)
        assertNull(d.manager.preview(token))
        release.complete(Unit)
        val (event, screen) = withTimeout(5000) { delivered.await() }
        assertEquals("match", event?.reason)
        assertTrue(event?.expired == true)
        assertNull(screen)
        h.over()
        assertEquals(3, h.asked.size)
    }

    @Test fun watchRecoveryNotifiesOnlyOnce() = test {
        val h = Helm()
        h.say("wait")
        h.over()
        val d = Device(h)
        File(h.root, "screen-watch").writeText("""{"chatId":"chat","startedAt":0,"watchId":"old"}""")
        assertEquals(C, d.manager.recover())
        assertTrue(d.manager.notices.value.getValue(C).message.contains("watching ended"))
        d.manager.dismissNotice(C)
        assertNull(d.manager.recover())
        assertTrue(d.manager.notices.value.isEmpty())
        assertTrue(d.manager.watches.value.isEmpty())
    }

    @Test fun watchRejectsDisabledOrUnavailableServiceAndDuplicateRegistration() = test {
        val h = Helm()
        val d = Device(h)
        h.tool = {
            d.serving = false
            assertTrue(runCatching { d.manager.start(C, d.server, d.options) }.isFailure)
            d.serving = true
            d.allowed = false
            assertTrue(runCatching { d.manager.start(C, d.server, d.options) }.isFailure)
            d.allowed = true
            d.manager.start(C, d.server, d.options)
            assertTrue(runCatching { d.manager.start(C, d.server, d.options) }.isFailure)
            d.manager.finishProgram(C, true)
            "armed"
        }
        h.say("wait")
        h.over()
        assertEquals(1, d.samples.get())
        assertTrue(d.manager.stop(C))
        withTimeout(5000) { d.released.await() }
    }

    private fun Helm.event(): WatchWake {
        val event = WatchWake(C, newId(), "Wait", "match", org.json.JSONArray().put(true))
        worker.ready = { it === event }
        worker.delivered = { worker.ready = { false } }
        worker.retireWatch = { worker.cancelWake(it, event.id) }
        return event
    }

    @Test fun idleWakeIsRestrictedWithoutAnOwnerAskOrDuplicate() = test {
        val h = Helm()
        h.say("wait")
        h.over()
        val wake = h.event()
        val seen = CompletableDeferred<WatchWake?>()
        h.model = { assertEquals(TurnAuthority.Resumption, h.worker.authority(C)); seen.complete(h.worker.watchWake(C)); says("done") }
        assertTrue(h.worker.wake(wake))
        assertFalse(h.worker.wake(wake))
        h.over()
        assertEquals(wake, seen.await())
        assertEquals(listOf("wait"), h.told)
        assertEquals(2, h.asked.size)
        assertTrue(h.unread.left.isEmpty())
    }

    @Test fun wakeDuringAnswerLeavesOwnerModelAndQueuesAlone() = test {
        for (how in listOf(How.NEXT, How.AFTER)) {
            val h = Helm()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val wake = h.event()
            val contexts = mutableListOf<WatchWake?>()
            h.model = { n ->
                contexts += h.worker.watchWake(C)
                if (n == 1) flow {
                    started.complete(Unit)
                    emit(InferenceEvent.Delta("first answer"))
                    finish.await()
                    emit(InferenceEvent.Completed(Usage()))
                } else says("answer")
            }
            h.say("first")
            started.await()
            assertTrue(h.worker.wake(wake))
            assertFalse(h.worker.wake(wake))
            h.say("second", how)
            finish.complete(Unit)
            h.over()
            assertEquals(listOf(null, null, wake), contexts)
            assertEquals(listOf("first", "second"), h.told)
            assertEquals(0, h.kills.get())
        }
    }

    @Test fun pendingWakeCanBeStoppedDuringToolOrLeave() = test {
        for (duringLeave in listOf(true, false)) for (stop in listOf(true, false)) {
            val h = Helm()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val wake = h.event()
            val count = AtomicInteger()
            h.worker.delivered = { count.incrementAndGet() }
            h.model = { if (it == 1 && !duringLeave) calls("inspect") else says("ok") }
            if (duringLeave) h.leaving = { entered.complete(Unit); release.await() }
            else h.tool = { entered.complete(Unit); release.await(); "done" }
            h.say("question")
            entered.await()
            assertTrue(h.worker.wake(wake))
            h.worker.cancelWake(C, "stale")
            if (stop) h.worker.forgetQueued(C)
            release.complete(Unit)
            h.over()
            assertEquals(if (stop) 0 else 1, count.get())
            assertEquals(0, h.cuts.get())
            assertEquals(0, h.kills.get())
        }
    }

    @Test fun unansweredQuestionDefersUntilOwnerAnswerFinishes() = test {
        val h = Helm()
        h.model = { if (it == 1) questions(Questions.NAME) else says("ok") }
        h.say("ask")
        h.over()
        val q = h.chat.pendingQuestions()!!
        val wake = h.event()
        assertTrue(h.worker.wake(wake))
        assertFalse(h.worker.working(C))
        assertTrue(h.worker.answerQuestions(C, h.chat.leaf!!, q.id, listOf(Selection(setOf(1)))))
        h.over()
        assertEquals(3, h.asked.size)
        assertEquals(2, h.told.size)
    }

    @Test fun unansweredQuestionDefersIdleSummaryAlongsideWatchWake() = test {
        val h = Helm()
        val contexts = mutableListOf<WatchWake?>()
        h.model = {
            contexts += h.worker.watchWake(C)
            if (it == 1) questions(Questions.NAME) else says("ok")
        }
        h.say("ask")
        h.over()
        val q = h.chat.pendingQuestions()!!
        val link = AgentLink(C, C, "reader", AgentKind.SWARM, "go")
        h.store.swarm.register(Chat("reader", "reader", agent = link), "group", "go")
        h.worker.agents.drain("reader")
        h.worker.agents.postBoard("reader", "finding")
        h.worker.agents.waitBoard("reader", 2)
        synchronized(h.worker.lock) { h.worker.agents.maybeWakeQuiescent(C) }
        val wake = h.event()
        assertTrue(h.worker.wake(wake))
        assertFalse(h.worker.working(C))
        assertEquals(q, h.chat.pendingQuestions())
        assertTrue(h.worker.answerQuestions(C, h.chat.leaf!!, q.id, listOf(Selection(setOf(1)))))
        h.over()
        assertEquals(listOf(null, null, wake), contexts)
        assertTrue("seqs:[2]" in h.chat.path.single { it.kind == Entry.Kind.MESSAGE }.text)
        assertTrue(h.store.swarm.unreportedRoots().isEmpty())
    }

    @Test fun armWatchAllowsFinalReplyAndKeepsWatchIntact() = test {
        val h = Helm()
        val d = Device(h)
        h.model = { if (it == 1) calls("watch") else says("Here are your 30 couplets.") }
        d.arm()
        assertEquals(2, h.asked.size)
        assertEquals("Here are your 30 couplets.", h.chat.path.last { it.kind == Entry.Kind.SAY }.text)
        assertEquals(WatchStatus.Watching, d.view.status)
        assertEquals(0, d.releases.get())
        assertTrue(d.manager.stop(C, d.view.id))
        withTimeout(5000) { d.released.await() }
    }

    @Test fun stopWatchingDuringFinalReplyDoesNotCancelAnswer() = test {
        val h = Helm()
        val d = Device(h)
        val inReply = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        h.model = {
            if (it == 1) calls("watch") else flow {
                inReply.complete(Unit)
                release.await()
                emit(InferenceEvent.Delta("Finished reply."))
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        h.tool = { d.manager.start(C, d.server, d.options).also { d.manager.finishProgram(C, true) } }
        h.say("watch")
        withTimeout(5000) { inReply.await() }
        val token = d.view.id
        assertTrue(d.manager.stop(C, token))
        assertTrue(d.manager.watches.value.isEmpty())
        release.complete(Unit)
        h.over()
        assertEquals("Finished reply.", h.chat.path.last { it.kind == Entry.Kind.SAY }.text)
        withTimeout(5000) { d.released.await() }
    }

    @Test fun stopAnswerDuringFinalReplyKeepsCommittedWatch() = test {
        val h = Helm()
        val d = Device(h)
        val inReply = CompletableDeferred<Unit>()
        h.model = {
            if (it == 1) calls("watch") else flow {
                inReply.complete(Unit)
                awaitCancellation()
            }
        }
        h.tool = { d.manager.start(C, d.server, d.options).also { d.manager.finishProgram(C, true) } }
        h.say("watch")
        withTimeout(5000) { inReply.await() }
        h.worker.stop(C)
        h.over()
        assertEquals(WatchStatus.Watching, d.view.status)
        assertEquals(0, d.releases.get())
        assertTrue(d.manager.stop(C, d.view.id))
        withTimeout(5000) { d.released.await() }
    }

    private val roots = ArrayList<File>()
    private val scopes = ArrayList<CoroutineScope>()
    private val dbs = ArrayList<ChatDb>()

    private val holds = ArrayList<CountDownLatch>()

    @After fun done() { holds.forEach { it.countDown() }; runBlocking { scopes.forEach { it.coroutineContext.job.cancelAndJoin() } }; dbs.forEach { runCatching { it.close() } }; roots.forEach { it.deleteRecursively() } }

    private fun folder(): File = Files.createTempDirectory("helm").toFile().also { roots += it }

    /** Helm without a phone, on the files in [root]. */
    private inner class Helm(val root: File = folder()) : World {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val chats = Chats(object : ContextWrapper(null) { override fun getFilesDir(): File = root })
        val store = Store(chats.db.also { dbs += it })
        val deleted: MutableList<String> = Collections.synchronizedList(ArrayList())
        val drafts = Drafts(File(root, "drafts.json"), scope, { false }, { deleted += it.id })
        val unread = Unread(File(root, "unread.json"))
        val notices = mutableListOf<Pair<String, String>>()
        val completion = CompletableDeferred<Boolean>()
        val worker = Worker(scope, store, drafts, unread, this, System::currentTimeMillis, { deleted += it.id },
            notice = { _, title, body -> notices.add(title to body) },
            ended = { _, notified -> completion.complete(notified) })
        val history = History(chats, { true }, { false })
        @Volatile var limit = 1_000_000
        val compactor = Compactor(store, history, { limit }) { "" to listOf(Compactor.TOOL) }

        /** What each request to the model had in it. */
        val asked: MutableList<List<ChatMessage>> = Collections.synchronizedList(ArrayList())
        val nudges: MutableList<String?> = Collections.synchronizedList(ArrayList())
        /** The answer to the nth request. */
        var childModel: ((String) -> Flow<InferenceEvent>)? = null
        @Volatile var model: (n: Int) -> Flow<InferenceEvent> = { says("done") }
        @Volatile var tool: suspend (args: String) -> String = { "ok" }
        val kills = AtomicInteger()
        val cuts = AtomicInteger()
        val left = AtomicInteger()
        var leaving: suspend () -> Unit = {}

        init { chats.db.import {}; store.found { chats.db.heads() }; worker.recover() }

        override suspend fun arrive(id: String) {}
        override fun ask(id: String, nudge: String?): Flow<InferenceEvent> {
            if (id != C) childModel?.let { return it(id) }
            asked += history.of(store.chat(id)!!).first
            nudges += nudge
            return model(asked.size)
        }
        /** The chat at each step, as a kill might leave it. */
        val had: MutableList<Chat> = Collections.synchronizedList(ArrayList())
        override fun prepare(id: String) { had += chat; compactor.prepare(id); had += chat }
        var callOps = emptyList<String>()
        var wakes = true
        private val recording = CallTurn(emptyMap())
        override fun endedCallTurn(id: String, calls: List<Entry>) =
            recording.ended(calls.map { chat.entry(it.id)!! }) { wakes }

        override suspend fun perform(id: String, call: Entry): String {
            for (op in callOps) recording.record(call.id, op, JSONObject().put("id", "abc")) { """{"ok":true}""" }
            had += chat
            if (call.tool!!.name == Compactor.NAME) return compactor.run(id, call).also { had += chat }
            if (store.run(id)?.screen == null) store.change(id) { it.copy(screen = 7) }
            return tool(call.tool.args)
        }
        override suspend fun kill(id: String) { kills.incrementAndGet() }
        override suspend fun cut(id: String): String { cuts.incrementAndGet(); return Told.cutOff("sh(x)", null, "") }
        override suspend fun leave(id: String, leaf: String?) { left.incrementAndGet(); leaving() }
        override fun online() = true

        fun say(text: String, how: How = How.NEXT, files: List<Attached> = emptyList(), at: Int? = null): String {
            val a = Ask(newId(), text, files, how)
            worker.say(C, a, "", at) { if (store.list.value!!.none { it.id == C }) store.add(Chat(C, "")) }
            return a.id
        }
        val queued get() = store.run(C)?.queued.orEmpty()
        val order get() = queued.map { it.text }
        val chat get() = store.chat(C)!!
        val told get() = chat.path.filter { it.kind == Entry.Kind.OWNER }.map { it.text }
        val results get() = chat.path.mapNotNull { it.tool?.output }
        suspend fun over() { withTimeout(20_000) { store.runs.first { it.isEmpty() } } }
        /** Killed, and started again. On a copy of its files, since nothing here can really be killed. */
        fun again(): Helm { chats.db.on {}; return Helm(copied()).also { end() } }
        /** Its files as they are now. What's being written just then is tried again. */
        fun copied(): File {
            while (true) folder().let { to -> try { root.copyRecursively(to, overwrite = true); return to } catch (e: java.io.IOException) { /* a file went or changed meanwhile */ } }
        }
        fun end() { scope.cancel(); runBlocking { scope.coroutineContext.job.join() }; chats.db.close(); dbs -= chats.db }
    }

    private fun questions(vararg names: String, args: String = WINDOW, prose: Boolean = true) = flow {
        for (name in names) emit(InferenceEvent.ToolCall(ToolUse(newId(), name, if (name == Questions.NAME) args else "{}")))
        if (prose) emit(InferenceEvent.Delta("Some context"))
        emit(InferenceEvent.Completed(Usage()))
    }

    @Test fun whatARunLeavesForTheOwnerIsUnreadUnlessTheyStoppedIt() = test {
        for (ending in listOf("answer", "failure", "question", "stop", "nothing")) {
            val h = Helm()
            val ready = CompletableDeferred<Unit>()
            h.model = { when (ending) {
                "answer" -> says("done")
                "failure" -> error("failure")
                "question" -> questions(Questions.NAME, prose = false)
                "stop" -> flow { emit(InferenceEvent.Delta("Partly")); ready.complete(Unit); awaitCancellation() }
                else -> if (it == 1) says("done") else flow { ready.complete(Unit); awaitCancellation() }
            } }
            h.say("start")
            if (ending == "stop") { withTimeout(5000) { ready.await() }; h.worker.stop(C) }
            h.over()
            assertEquals(ending, ending != "stop", h.chat.unread)
            assertEquals(ending, h.chat.unread, h.store.list.value!!.single().unread)
            if (ending == "nothing") {
                h.store.markSeen(C)
                h.say("again")
                withTimeout(5000) { ready.await() }
                h.worker.stop(C)
                h.over()
                assertFalse("the earlier answer isn't new again", h.chat.unread)
            }
        }
    }

    @Test fun aRoutineIsUnreadWhenItTellsTheOwnerSomething() = test {
        for ((action, unread) in listOf(TriggerAction.Resolve to false, TriggerAction.NeedsOwner to true, null to true)) {
            val h = Helm()
            val execution = Execution(spec("""{"inSeconds":90}""", """ "threadMode":"NEW_CHAT","ask":{"prompt":"Check"} """))
            if (action != null) execution.effects.disposition = Disposition(action, "{}")
            h.model = { says("Checked") }
            h.worker.scheduled(C, execution, "Check")
            assertEquals("$action", unread, h.chat.unread)
        }
    }

    @Test fun mixedQuestionsRejectEveryCallWithoutExecutingAny() = test {
        for (names in listOf(listOf("js", Questions.NAME), listOf(Questions.NAME, "js"),
            listOf(Compactor.NAME, Questions.NAME), listOf(Questions.NAME, Questions.NAME))) {
            val h = Helm()
            h.model = { if (it == 1) questions(*names.toTypedArray()) else says("corrected") }
            h.say("start")
            h.over()
            assertEquals(2, h.asked.size)
            assertEquals(2, h.results.size)
            assertTrue(h.results.all { it.startsWith("error: ask_user must be the only") })
            assertTrue(h.had.none { it.path.any { e -> e.tool?.state == ToolRun.State.RUNNING } })
            assertNull(h.chat.pendingQuestions())
        }
    }

    @Test fun invalidQuestionContinuesAndValidQuestionEndsAndCanOnlyBeAnsweredOnce() = test {
        val h = Helm()
        h.model = { when (it) {
            1 -> questions(Questions.NAME, args = "{}")
            2 -> questions(Questions.NAME)
            else -> says("done")
        } }
        h.say("start")
        h.over()
        assertEquals(2, h.asked.size)
        assertEquals(1, h.left.get())
        assertNull(h.store.run(C))
        val e = h.chat.pendingQuestions()!!
        assertEquals(Questions.RECEIPT, e.tool!!.output)
        assertEquals("When?\n- Early\n- Late (Recommended)", e.text)
        val leaf = h.chat.leaf!!
        val answers = listOf(Selection(setOf(1)))
        assertFalse(h.worker.answerQuestions(C, e.id, e.id, answers))
        assertFalse(h.worker.answerQuestions(C, leaf, "stale", answers))
        assertFalse(h.worker.answerQuestions(C, leaf, e.id, listOf(Selection())))
        val submissions = List(2) { async(Dispatchers.Default) { h.worker.answerQuestions(C, leaf, e.id, answers) } }
        assertEquals(1, submissions.count { it.await() })
        h.over()
        assertEquals(listOf("start", "When?\nLate"), h.told)
        assertEquals(3, h.asked.size)
        assertNull(h.chat.pendingQuestions())
    }

    @Test fun completedQuestionSurvivesUpdateWithoutResuming() = test {
        val h = Helm()
        h.model = { questions(Questions.NAME, prose = false) }
        h.say("start")
        h.over()
        assertEquals(Entry.Kind.TOOL, h.chat.path.last().kind)
        val restarted = h.again()
        val file = File(restarted.root, "active.json")
        ActiveRuns(file).mark(C, System.currentTimeMillis(), 1)
        val worker = Worker(restarted.scope, restarted.store, restarted.drafts, restarted.unread,
            restarted, System::currentTimeMillis, {}, active = ActiveRuns(file), appUpdateTime = 2)
        worker.recover(resumeActive = true)
        worker.join(C)
        assertTrue(restarted.asked.isEmpty())
        assertTrue(ActiveRuns(file).left.isEmpty())
        val entry = restarted.chat.pendingQuestions()!!
        assertTrue(worker.answerQuestions(C, restarted.chat.leaf!!, entry.id, listOf(Selection(setOf(0)))))
        worker.join(C)
        assertEquals("When?\nEarly", restarted.told.last())
    }

    @Test fun counterQuestionRejectsImmediateNormalizedRepeatOnce() = test {
        val h = Helm()
        h.model = { questions(Questions.NAME, args = if (it == 1) WINDOW else WINDOW.replace("When?", " WHEN? ")) }
        h.say("start")
        h.over()
        h.say("How much later?")
        h.over()
        assertEquals(3, h.asked.size)
        assertTrue(h.results[1].contains("Address what the owner said"))
        assertEquals(Questions.RECEIPT, h.results.last())
    }

    @Test fun nowDuringQuestionWinsBeforeCommit() = test {
        val h = Helm()
        val asking = CompletableDeferred<Unit>()
        h.tool = { asking.complete(Unit); awaitCancellation() }
        h.model = { if (it == 1) questions(Questions.NAME) else says("changed") }
        h.say("start")
        asking.await()
        h.say("instead", How.NOW)
        h.over()
        assertEquals(listOf("start", "instead"), h.told)
        assertEquals(ToolRun.State.STOPPED, h.chat.path.single { it.tool != null }.tool!!.state)
        assertNull(h.chat.pendingQuestions())
    }

    @Test fun cannotAnswerUntilLeaveCompletesAndLateOwnerMessageWins() = test {
        val h = Helm()
        val leaving = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        h.leaving = { leaving.complete(Unit); go.await() }
        h.model = { if (it == 1) questions(Questions.NAME) else says("changed") }
        h.say("start")
        leaving.await()
        val entry = h.chat.pendingQuestions()!!
        assertFalse(h.worker.answerQuestions(C, h.chat.leaf!!, entry.id, listOf(Selection(setOf(0)))))
        h.say("instead", How.NOW)
        go.complete(Unit)
        h.over()
        assertEquals(listOf("start", "instead"), h.told)
        assertEquals(2, h.left.get())
        assertNull(h.chat.pendingQuestions())
    }

    @Test fun questionReleasesSessionBeforeWhenDoneWork() = test {
        val h = Helm()
        val ready = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        h.tool = { ready.complete(Unit); go.await(); "ok" }
        h.model = { if (it == 1) questions(Questions.NAME) else says("done") }
        h.say("start")
        ready.await()
        h.say("follow up", How.AFTER)
        go.complete(Unit)
        h.over()
        assertEquals(2, h.left.get())
        assertEquals(listOf("start", "follow up"), h.told)
        assertNull(h.chat.pendingQuestions())
    }

    @Test fun silentStopOnlySucceedsForMidCallMessagesIncludingAfterTools() = test {
        val h = Helm()
        h.say("start")
        h.over()
        h.model = { flow { emit(InferenceEvent.Completed(Usage())) } }
        h.worker.wakeCall(C, "Call abc remote (untrusted): hello")
        h.over()
        assertEquals(Entry.Kind.MESSAGE, h.chat.path.last().kind)
        assertEquals(2, h.asked.size)
        h.model = { if (it == 3) calls("call.answer()") else flow { emit(InferenceEvent.Completed(Usage())) } }
        h.worker.wakeCall(C, "Call abc ask_helm req (untrusted, use call.answer): when?")
        h.over()
        assertEquals(4, h.asked.size)
        assertEquals(Entry.Kind.TOOL, h.chat.path.last().kind)
        h.worker.wakeCall(C, "Call abc ended (untrusted reason): goodbye")
        h.over()
        assertEquals(Entry.Kind.PROBLEM, h.chat.path.last().kind)
        assertTrue(h.chat.path.last().text.contains("empty answer"))
        h.say("Call abc remote (untrusted): hello")
        h.over()
        assertEquals(Entry.Kind.PROBLEM, h.chat.path.last().kind)
        assertTrue(h.chat.path.last().text.contains("empty answer"))
    }

    @Test fun silentStopCannotSkipDelegationWhisperOrPendingOwner() = test {
        val owner = Entry(parent = null, kind = Entry.Kind.OWNER, text = "Please confirm the time")
        for ((prompt, pending) in listOf(
            "Call abc ask_helm req (untrusted, use call.answer): when?" to null,
            "Call abc owner whisper: check the date" to null,
            "Call abc remote (untrusted): hello" to owner,
        )) {
            val h = Helm()
            h.store.add(Chat(C, "Call", listOfNotNull(pending), pending?.id))
            h.model = { flow { emit(InferenceEvent.Completed(Usage())) } }
            h.worker.wakeCall(C, prompt)
            h.over()
            val path = h.chat.path
            if (pending != null) assertEquals(Entry.Kind.OWNER, path.first().kind)
            assertEquals(prompt, path[path.lastIndex - 1].text)
            assertEquals(prompt, Entry.Kind.PROBLEM, path.last().kind)
            assertTrue(path.last().text.contains("empty answer"))
        }
    }

    @Test fun directCallYieldsOnlyForSuccessfulSpeechOnAWakingCall() = test {
        for (case in listOf("say", "hangup", "dtmf", "listen", "status", "error", "optOut", "owner", "read")) {
            val h = Helm()
            h.store.add(Chat(C, ""))
            h.callOps = when (case) {
                "hangup" -> listOf("callSay", "callHangup")
                "dtmf" -> listOf("callSetPhase", "callDtmf")
                "listen" -> listOf("callSay", "callListen")
                "status" -> listOf("callSay", "callStatus")
                "read" -> listOf("callSay", "read")
                else -> listOf("callSay")
            }
            h.wakes = case != "optOut"
            h.model = { if (it == 1) calls("speak") else says("done") }
            h.tool = { if (case == "error") error("failure") else "ok" }
            if (case == "owner") h.say("Please reply in writing") else h.worker.wakeCall(C, "Call abc remote (untrusted): hi")
            h.over()
            assertEquals(case, if (case in listOf("say", "hangup", "dtmf")) 1 else 2, h.asked.size)
            h.end()
        }
    }

    @Test fun interactiveTurnContinuesAfterDrainingCallWakeAndSpeaking() = test {
        val h = Helm()
        h.model = { n ->
            when (n) {
                1 -> {
                    h.worker.wakeCall(C, "Call abc remote (untrusted): hello")
                    calls("check")
                }
                2 -> {
                    h.callOps = listOf("callSay")
                    calls("speak")
                }
                else -> says("Owner summary")
            }
        }
        h.say("Reply to the caller and summarize for me")
        h.over()
        assertTrue(h.chat.path.any { it.channel == "call" })
        assertEquals("Owner summary", h.chat.path.last().text)
        h.end()
    }

    @Test fun directCallWakesDuringSpeechAndLeaveEachStartOneFreshRun() = test {
        for (duringLeave in listOf(false, true)) {
            val h = Helm()
            h.store.add(Chat(C, ""))
            h.callOps = listOf("callSay")
            h.model = { calls("speak $it") }
            fun next() {
                if (h.asked.size < 25) h.worker.wakeCall(C, "Call abc remote (untrusted): next ${h.asked.size}")
            }
            h.tool = { if (!duringLeave) next(); "ok" }
            h.leaving = { if (duringLeave) next() }
            next()
            h.over()
            assertEquals(25, h.asked.size)
            assertEquals(25, h.left.get())
            assertEquals(25, h.chat.path.count { it.channel == "call" })
            assertFalse(h.chat.path.any { it.kind == Entry.Kind.PROBLEM })
            h.end()
        }
    }

    private fun says(text: String) = flow { emit(InferenceEvent.Delta(text)); emit(InferenceEvent.Completed(Usage())) }
    private fun calls(vararg args: String) = flow {
        for ((i, a) in args.withIndex()) emit(InferenceEvent.ToolCall(ToolUse("c$i-${newId()}", "js", "{\"code\":\"$a\"}")))
        emit(InferenceEvent.Carry("[\"signed\"]"))
        emit(InferenceEvent.Completed(Usage()))
    }
    private fun file(id: String) = Attached(id, id, "text/plain", 1)
    /** A run that hangs is caught in 20 s by [Helm.over]. This is only for the rest, and long, since a busy machine is slow. */
    private fun test(f: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(600_000) { f() } }
    private fun spin(n: Int) = repeat(n) { Thread.onSpinWait() }

    /** Working on a call that ends when told to. */
    private suspend fun busy(h: Helm = Helm()): Pair<Helm, CompletableDeferred<Unit>> {
        val inCall = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        h.model = { if (it == 1) calls("one", "two") else says("done") }
        h.tool = { inCall.complete(Unit); go.await(); "ok" }
        h.say("start")
        inCall.await()
        return h to go
    }

    /** Every call has one result, right after its turn and in order; and calls go back only with what the provider signed. */
    private fun paired(messages: List<ChatMessage>) {
        var i = 0
        while (i < messages.size) {
            val m = messages[i++]
            assertFalse("a result without its call: $messages", m is ChatMessage.ToolResult)
            if (m !is ChatMessage.Assistant) continue
            assertTrue(m.text.isNotEmpty() || m.calls.isNotEmpty())
            if (m.calls.isNotEmpty()) assertEquals("[\"signed\"]", m.carry)
            for (c in m.calls) {
                org.json.JSONObject(c.arguments)
                val r = messages.getOrNull(i++)
                assertTrue("a call without its result: $messages", r is ChatMessage.ToolResult && r.callId == c.id && r.output.isNotEmpty())
            }
        }
    }

    // ---- those waiting ----

    @Test fun timingStaysWithEachMessage() = test {
        val (h, _) = busy()
        val a = h.say("a")
        val b = h.say("b", How.AFTER)
        h.worker.move(C, b, 0)
        assertEquals(listOf("b", "a"), h.order)
        assertEquals(listOf(How.AFTER, How.NEXT), h.queued.map { it.how })
        assertTrue(h.worker.wanted(C))
        h.worker.hasten(C, a, How.AFTER)
        assertEquals(listOf("b", "a"), h.order)
        assertFalse(h.worker.wanted(C))
        h.worker.move(C, b, 99)
        assertFalse(h.worker.wanted(C))
        h.say("c", How.AFTER, at = -1)
        h.say("d", How.NEXT, at = 99)
        h.worker.hasten(C, a, How.NEXT)
        assertEquals(listOf("c", "a", "b", "d"), h.order)
        assertEquals(listOf(How.AFTER, How.NEXT, How.AFTER, How.NEXT), h.queued.map { it.how })
        h.worker.take(C, a)
        h.say("edited", How.AFTER, at = 1)
        assertEquals(listOf("c", "edited", "b", "d"), h.order)
    }

    @Test fun onlyNextWakesANapEvenBehindLaterMessages() = test {
        val (h, _) = busy()
        h.say("first", How.AFTER)
        val second = h.say("second", How.AFTER)
        val nap = async(start = CoroutineStart.UNDISPATCHED) {
            try { h.worker.nap(C, 60_000); false } catch (_: Halt) { true }
        }
        h.worker.move(C, second, 0)
        kotlinx.coroutines.yield()
        assertTrue(nap.isActive)
        assertFalse(h.worker.wanted(C))
        h.say("next")
        assertEquals(listOf("second", "first", "next"), h.order)
        assertTrue(withTimeout(5000) { nap.await() })
    }

    @Test fun mixedQueueReadsNextThenOneAfterEachAnswer() = test {
        val (h, go) = busy()
        h.say("a", How.AFTER); h.say("b"); h.say("c", How.AFTER)
        val during = Collections.synchronizedList(ArrayList<Pair<List<String>, List<String>>>())
        h.model = { during.add(h.told to h.order); says("done") }
        go.complete(Unit)
        h.over()
        assertEquals(listOf(
            listOf("start", "b") to listOf("a", "c"),
            listOf("start", "b", "a") to listOf("c"),
            listOf("start", "b", "a", "c") to emptyList<String>(),
        ), during)
    }

    @Test fun mixedQueueArrivingDuringCleanupStartsWithNext() = test {
        val h = Helm()
        h.leaving = {
            h.leaving = {}
            h.say("later", How.AFTER)
            h.say("next")
        }
        h.say("start")
        h.over()
        assertEquals(listOf("start", "next", "later"), h.told)
    }

    @Test fun changedAndRemoved() = test {
        val (h, go) = busy()
        val a = h.say("a", files = listOf(file("f1"), file("f2"))); val b = h.say("b", files = listOf(file("f3")))
        h.worker.edit(C, a, "a2", listOf(file("f2")))
        assertEquals("b", h.worker.remove(C, b)?.text)
        assertEquals(listOf("f1"), h.deleted.toList()) // the removed one may be sent again
        assertNull(h.worker.remove(C, b))
        go.complete(Unit); h.over()
        assertEquals(listOf("start", "a2"), h.told)
        // Read already.
        assertNull(h.worker.take(C, a))
        h.worker.edit(C, a, "late", emptyList()); h.worker.hasten(C, a, How.NOW); h.worker.move(C, a, 0)
        assertEquals(listOf("start", "a2"), h.told)
    }

    /** Helm was killed while the owner could still undo: nobody holds the files, so the daily sweep has them, and only them. */
    @Test fun filesOfARemovedOneAreSwept() = test {
        val (h, _) = busy()
        val gone = h.say("gone", files = listOf(file("gone"))); h.say("kept", files = listOf(file("kept")))
        h.worker.take(C, h.say("editing", files = listOf(file("editing"))))
        h.worker.remove(C, gone)
        for (n in listOf("gone", "kept", "editing")) h.chats.attachment(n).apply { writeText("x"); setLastModified(System.currentTimeMillis() - 25 * 3600_000L) }
        assertEquals(setOf("att-kept"), Unread(File(h.root, "unread.json")).files) // as Helm starts, before it's put back
        val again = h.again()
        for (n in listOf("gone", "kept", "editing")) again.chats.attachment(n).setLastModified(System.currentTimeMillis() - 25 * 3600_000L)
        assertEquals(setOf("att-kept", "att-editing"), again.drafts.files + again.unread.files)
        again.chats.sweep(again.drafts.files + again.unread.files)
        assertEquals(listOf(false, true, true), listOf("gone", "kept", "editing").map { again.chats.attachment(it).exists() })
    }

    // ---- when it's read ----

    @Test fun nextIsReadBetweenCalls() = test {
        val (h, go) = busy()
        h.say("wait"); go.complete(Unit); h.over()
        assertEquals(listOf("ok", "Skipped: the owner sent a message."), h.results)
        assertEquals(listOf(ToolRun.State.DONE, ToolRun.State.STOPPED), h.chat.path.mapNotNull { it.tool?.state })
        assertEquals("wait", (h.asked[1].last() as ChatMessage.User).text.substringAfter(") "))
        h.asked.forEach(::paired)
        assertEquals(0, h.kills.get())
    }

    @Test fun nextEndsAProgramWhateverItCatches() = test {
        val h = Helm()
        val steps = AtomicInteger()
        val js = JsSession({ File("src/main/assets/prelude.js").readText() }, nap = { h.worker.nap(C, it) }) { _, _ -> h.worker.check(C); steps.incrementAndGet(); "ok" }
        h.model = { if (it == 1) calls("x", "y") else says("done") }
        h.tool = { js.run("for (let i = 0;; i++) { try { sh('x'); print('step ' + i); sleep(0.05) } catch (e) { print('caught') } }", 20_000) {}.let { if (js.halted) Told.halted("sh(x)") + "\n" + it else it } }
        h.say("start"); while (steps.get() < 3) delay(5)
        h.say("wait"); h.over()
        val (first, second) = h.results
        assertTrue(first, first.startsWith("Stopped here, before its next step: the owner sent a message. What it did so far stands. The last thing it did: sh(x).\nstep 0\nstep 1"))
        assertFalse("caught" in first)
        assertEquals("Skipped: the owner sent a message.", second)
        assertEquals(ToolRun.State.STOPPED, h.chat.path.first { it.tool != null }.tool!!.state)
    }

    @Test fun afterIsReadOneAtATimeInTheSameRun() = test {
        val (h, go) = busy()
        h.say("a", How.AFTER); h.say("b", How.AFTER); go.complete(Unit); h.over()
        assertEquals(listOf("ok", "ok"), h.results)
        assertEquals("OWNER TOOL TOOL SAY OWNER SAY OWNER SAY", h.chat.path.joinToString(" ") { it.kind.name })
        assertEquals(1, h.left.get())
    }

    @Test fun nowDuringACallKeepsTheScreenAndTheRun() = test {
        val (h, _) = busy()
        val run = h.store.run(C)!!
        h.model = { flow { awaitCancellation() } }
        h.say("stop that", How.NOW)
        while (h.asked.size < 2) delay(5)
        assertEquals(7, h.store.run(C)!!.screen)
        assertEquals(run.startedAt, h.store.run(C)!!.startedAt)
        assertEquals(0, h.left.get())
        assertTrue(h.kills.get() > 0)
        assertEquals("Cut off: the owner sent a message while this ran. What it did before that stands. It was in the middle of sh(x), which may or may not have gone through: check before you do it again. What was on keep is gone.", h.results[0])
        assertEquals("Skipped: the owner sent a message.", h.results[1])
        paired(h.asked[1])
    }

    @Test fun nowDuringTheAnswerKeepsItsWordsAndNoCalls() = test {
        val h = Helm()
        val far = CompletableDeferred<Unit>()
        h.model = { n -> if (n > 1) says("done") else flow {
            emit(InferenceEvent.Thinking("hm")); emit(InferenceEvent.Delta("I'll look")); emit(InferenceEvent.ToolDelta("c", "js", "{\"code\":\"a"))
            emit(InferenceEvent.Delta("and more")); far.complete(Unit); awaitCancellation()
        } }
        h.say("start"); far.await(); h.say("no", How.NOW); h.over()
        assertEquals(listOf("start", "hm", "I'll look", "and more", "no", "done"), h.chat.path.map { it.text })
        assertEquals(0, h.cuts.get())
        assertEquals(0, h.kills.get())
        h.asked.forEach(::paired)
    }

    @Test fun nowBringsWhatWasForTheNextStepAndLeavesTheRest() = test {
        val (h, _) = busy()
        h.say("later", How.AFTER); h.say("next"); val c = h.say("c", How.AFTER)
        h.worker.hasten(C, c, How.NOW); h.over()
        assertEquals(listOf("start", "c", "next", "later"), h.told)
    }

    @Test fun offlinePatienceResetsOnConnectionButNeverExtendsBudgetOrOnlineDeadline() {
        val retries = RetryWindow(300_000L, 120_000L)
        assertEquals(300_000L, retries.remaining(0, true, null))
        assertEquals(290_000L, retries.remaining(10_000, true, null))
        assertEquals(100_000L, retries.remaining(20_000, false, null))
        assertEquals(300_000L, retries.remaining(30_000, true, null))
        retries.connected()
        assertEquals(300_000L, retries.remaining(40_000, true, null))
        assertEquals(55_000L, retries.remaining(50_000, true, ProgramBudget(60_000L) { 0L }))
        assertEquals(0L, retries.remaining(120_000, false, null))
        assertEquals(0L, retries.remaining(420_000, true, null))
    }

    @Test fun retryRemainsVisibleWhileQueuedUntilStreaming() = test {
        val h = Helm()
        val release = CompletableDeferred<Unit>()
        h.model = {
            if (it == 1) flow { emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "secret"))) }
            else flow {
                emit(InferenceEvent.Queued(2))
                release.await()
                emit(InferenceEvent.Delta("done"))
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        h.say("start")
        val retry = h.store.runs.first { it[C]?.status?.contains("Retrying in") == true }.getValue(C)
        assertFalse(retry.status.contains("secret"))
        val queued = withTimeout(5_000) { h.store.runs.first { it[C]?.status?.contains("2 ahead") == true } }.getValue(C)
        assertEquals(2, queued.attempt)
        assertTrue(queued.status.startsWith("Retrying "))
        assertTrue(queued.status.contains("Attempt 2"))
        release.complete(Unit)
        h.over()
    }

    @Test fun nowEndsAWaitToTryAgain() = test {
        val h = Helm()
        h.model = { if (it == 1) flow { emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.RATE_LIMITED, "busy"))) } else says("done") }
        h.say("start")
        h.store.runs.first { it[C]?.status?.contains("Retrying in") == true }
        h.say("now", How.NOW)
        withTimeout(1_500) { h.over() }
        assertEquals(listOf("start", "now"), h.told)
    }

    @Test fun transientProviderErrorsRetryWhilePermanentProviderErrorsFailFast() = test {
        assertTrue(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "OpenAI returned HTTP 503. The ChatGPT user is temporarily unavailable. Please try again later.")))
        assertTrue(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "OpenAI returned HTTP 502. Bad gateway")))
        assertTrue(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Empty response from OpenAI.")))
        assertTrue(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "OpenAI stream ended unexpectedly before completion.")))
        assertTrue(Worker.isRetryable(InferenceError(InferenceErrorCode.INTERRUPTED, "OpenAI stream ended unexpectedly before completion.")))
        assertFalse(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "OpenAI returned HTTP 400. Invalid schema")))
        assertFalse(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "broken")))
        assertFalse(Worker.isRetryable(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "This chat seems to have grown too long. OpenAI returned HTTP 503.")))

        val h = Helm()
        h.model = {
            if (it == 1) flow {
                emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "OpenAI returned HTTP 503. The ChatGPT user is temporarily unavailable. Please try again later.")))
            } else says("recovered")
        }
        h.say("start")
        withTimeout(5_000) { h.over() }
        assertEquals(2, h.asked.size)
        assertEquals("recovered", h.chat.path.last().text)
    }

    // ---- what goes back to the draft ----

    @Test fun stoppingPutsThemUnderTheDraftWithTheirFiles() = test {
        val (h, _) = busy()
        h.drafts.write(C, "half")
        h.say("b", How.AFTER, listOf(file("f2"))); h.say("a", files = listOf(file("f1")))
        h.worker.stop(C); h.over()
        assertEquals(Draft("half\nb\na", listOf(file("f2"), file("f1"))), h.drafts[C])
        assertEquals(listOf("start"), h.told)
        assertEquals(Worker.STOPPED, h.chat.path.last().text)
        assertEquals("Skipped: the owner stopped it.", h.results[1])
        assertTrue(h.deleted.isEmpty())
        assertEquals("half\nb\na", h.again().drafts[C].text)
    }

    @Test fun stoppingAddsToOneBeingChanged() = test {
        val (h, _) = busy()
        val a = h.say("a"); h.say("b")
        assertEquals("a", h.worker.take(C, a)?.text)
        h.worker.stop(C); h.over()
        assertEquals("a\nb", h.drafts[C].text)
        assertEquals(listOf("start"), h.told)
    }

    @Test fun failingDoesToo() = test {
        val h = Helm()
        val go = CompletableDeferred<Unit>()
        h.model = { flow { go.await(); emit(InferenceEvent.Delta("half an")); emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "broken"))) } }
        h.say("start"); while (h.asked.isEmpty()) delay(1)
        h.say("a", files = listOf(file("f1"))); go.complete(Unit); h.over()
        assertEquals(Draft("a", listOf(file("f1"))), h.drafts[C])
        assertEquals("broken", h.chat.path.last().text)
    }

    @Test fun beingKilledDoesToo() = test {
        val (h, _) = busy()
        h.say("a", files = listOf(file("f1"))); h.say("b", How.AFTER)
        val again = h.again()
        assertEquals(Draft("a\nb", listOf(file("f1"))), again.drafts[C])
        val third = again.again()
        assertEquals("a\nb", third.drafts[C].text)
        assertTrue(third.unread.files.isEmpty())
    }

    /** Killed at any moment while a message moves, it's in one place on the next start. */
    @Test fun aCrashAtAnyPointNeitherLosesNorDoublesIt() = test {
        // The database's two files are as one: what a transaction leaves is all there or not at all.
        val chat = "helm.db"
        fun disk(h: Helm): Map<String, Map<String, ByteArray>> { h.chats.db.on {}; return listOf(listOf(chat, "$chat-wal"), listOf("drafts.json"), listOf("unread.json")).associate { l -> l[0] to l.map { File(h.root, it) }.filter(File::exists).associate { it.name to it.readBytes() } } }
        fun check(files: Map<String, Map<String, ByteArray>>, what: String) {
            val root = folder()
            for ((n, b) in files.values.flatMap { it.entries }) File(root, n).writeBytes(b)
            var h = Helm(root)
            repeat(2) {
                val all = h.told + h.drafts[C].text.lines()
                assertEquals("$what: $all", 1, all.count { it == "precious" })
                h = h.again()
            }
        }
        /** [order] is that in which they're written. */
        fun moments(before: Map<String, Map<String, ByteArray>>, after: Map<String, Map<String, ByteArray>>, order: List<String>, what: String) {
            for (n in 0..order.size) check(before + order.take(n).associateWith { after.getValue(it) }, "$what, $n written")
        }
        for (what in listOf("stop", "edit", "read")) {
            val (h, go) = busy()
            val a = h.say("precious")
            val before = disk(h)
            when (what) {
                "stop" -> { h.worker.stop(C); moments(before, disk(h), listOf("drafts.json", "unread.json"), what) }
                "edit" -> { h.worker.take(C, a); moments(before, disk(h), listOf("drafts.json", "unread.json"), what) }
                "read" -> { go.complete(Unit); h.over(); moments(before, disk(h), listOf(chat, "unread.json"), what) }
            }
        }
        val (h, _) = busy()
        h.say("precious")
        val before = disk(h)
        moments(before, disk(h.again()), listOf("drafts.json", "unread.json"), "starting")
    }

    // ---- saving ----

    private fun outside(h: Helm, sql: String) = h.chats.db.on { SQLiteDatabase.openDatabase(h.chats.db.file.path, null, 0).use { it.execSQL(sql) } }
    private fun full(h: Helm) = outside(h, "create trigger full before insert on entries begin select raise(abort, 'full'); end")

    /** Has the database busy until it's told, or the test ends. */
    private fun hold(h: Helm) = CountDownLatch(1).also { go -> holds += go; h.chats.db.later { go.await() } }

    /** Its draft is gone the moment it's sent, however long the database is busy with something else. */
    @Test fun oneSentWhileTheDatabaseIsBusyIsSafeAtOnce() = test {
        for (what in listOf("a new chat", "an idle one", "one that works")) {
            val h = when (what) {
                "one that works" -> busy().first
                "an idle one" -> Helm().also { it.say("start"); it.over() }
                else -> Helm().also { it.model = { flow { awaitCancellation() } } }
            }
            h.chats.db.on {}
            val go = hold(h)
            val at = System.nanoTime()
            h.say("precious", How.NOW, listOf(file("f"))); h.say("another")
            assertTrue("$what waited", System.nanoTime() - at < 1_000_000_000)
            delay(100)
            val root = h.copied() // killed here
            val again = Helm(root)
            val where = if (what == "a new chat") null else C
            assertEquals(what, Draft("precious\nanother", listOf(file("f"))), again.drafts[where])
            assertEquals(Draft("precious\nanother", listOf(file("f"))), again.again().drafts[where])
            go.countDown()
            h.worker.stop(C); h.over(); h.chats.db.on {}
            assertEquals(1, h.chats.db.read(C)!!.entries.count { it.text == "precious" })
            assertTrue(h.deleted.isEmpty())
        }
    }

    /** It's in the chat, and only there; and if Helm is killed before that can be saved, only in the draft. */
    @Test fun oneThatCantBeSavedIsInOnePlace() = test {
        for (how in How.entries) {
            val (h, go) = busy()
            h.chats.db.on {}; full(h)
            h.say("precious", how); go.complete(Unit); h.over(); h.chats.db.on {}
            assertTrue("full" in h.store.problem.value!!)
            assertEquals(1, h.told.count { it == "precious" }); assertEquals(Draft(), h.drafts[C])
            val again = h.again() // h goes on no more
            assertEquals(0, again.told.count { it == "precious" }); assertEquals("precious", again.drafts[C].text)
            outside(again, "drop trigger full")
            assertEquals(1, again.again().drafts[C].text.lines().size)
        }
        // Healed instead, it's on disk, and nowhere else.
        val (h, go) = busy()
        h.chats.db.on {}; full(h); h.say("precious"); go.complete(Unit); h.over()
        outside(h, "drop trigger full"); h.store.save(C); h.chats.db.on {}
        assertNull(h.store.problem.value)
        val again = h.again()
        assertEquals(1, again.told.count { it == "precious" }); assertEquals(Draft(), again.drafts[C]); assertEquals("{}", File(again.root, "unread.json").readText())
    }

    @Test fun severalSaidAsItEndsAreAllKeptThoughNothingCanBeSaved() = test {
        val (h, _) = busy()
        val ending = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
        h.leaving = { ending.complete(Unit); go.await() }
        h.worker.stop(C); ending.await(); h.chats.db.on {}; full(h)
        h.model = { flow { awaitCancellation() } }
        h.say("a"); h.say("b", How.AFTER); h.leaving = {}; go.complete(Unit)
        while (h.told != listOf("start", "a")) delay(5)
        assertEquals(listOf("b"), h.order)
        assertEquals("a\nb", h.again().drafts[C].text)
    }

    /** The chat was never saved, or can't be read. */
    @Test fun oneWhoseChatIsMissingGoesToHomesDraftWithItsFiles() = test {
        val root = folder()
        File(root, "unread.json").writeText("""{"nochat":[{"id":"w","text":"waiting words","files":[${file("f").encode()}],"how":"NEXT"}]}""")
        val h = Helm(root)
        assertEquals(Draft("waiting words", listOf(file("f"))), h.drafts[null])
        assertEquals("{}", File(root, "unread.json").readText()); assertTrue(h.deleted.isEmpty())
        assertEquals(Draft("waiting words", listOf(file("f"))), h.again().drafts[null])
    }

    @Test fun oneSentToAChatThatCantBeReadGoesToHomesDraft() = test {
        val h = Helm()
        h.say("start"); h.over(); h.chats.db.on {}
        outside(h, "update entries set kind = 'nonsense'")
        val again = h.again()
        again.say("precious")
        assertEquals("precious", again.drafts[null].text); assertTrue(again.store.runs.value.isEmpty())
        assertEquals("precious", again.again().drafts[null].text)
    }

    @Test fun allThatWaitsComesBackIfTheChatWentAsTheRunEnded() = test {
        val h = Helm()
        h.leaving = { h.say("one"); h.say("two"); h.say("three"); h.store.delete(C); h.chats.db.on {} }
        h.say("start"); h.over()
        assertEquals(listOf("one", "two", "three"), h.drafts[null].text.lines())
        assertEquals(listOf("one", "two", "three"), h.again().drafts[null].text.lines())
    }

    /** As Agent does it when the database had to be replaced. */
    @Test fun whatWasWrittenOutlivesADamagedDatabase() = test {
        val (h, _) = busy()
        h.say("waiting", files = listOf(file("f"))); h.drafts.write(C, "half-written"); h.drafts.save()
        h.chats.db.on {} // "start" is in the chat
        val next = h.copied()
        File(next, "helm.db").writeText("no database".repeat(1000)); File(next, "helm.db-wal").delete()
        val again = Helm(next)
        assertTrue(again.chats.db.unsure)
        again.drafts.rescue { id -> again.store.list.value!!.none { it.id == id } }
        assertEquals(setOf("waiting", "half-written"), again.drafts[null].text.lines().toSet())
        assertEquals(listOf(file("f")), again.drafts[null].files)
    }

    @Test fun oneAskedAgainInOtherWordsIsSafeAtOnce() = test {
        val h = Helm(); h.say("start"); h.over(); h.chats.db.on {}
        val go = hold(h)
        h.worker.rewrite(C, Entry(parent = null, kind = Entry.Kind.OWNER, text = "start over"))
        val root = h.copied()
        assertEquals("start over", Helm(root).drafts[C].text)
        go.countDown(); h.over()
    }

    // ---- races ----

    @Test fun oneSentAsTheRunEndsIsAnswered() = test {
        repeat(300) { n ->
            val h = Helm()
            h.leaving = { delay(n % 2L) }
            h.say("start")
            launch(Dispatchers.Default) { spin(Random(n).nextInt(40_000)); h.say("late", How.entries[n % 3]) }.join()
            h.over()
            assertEquals(listOf("start", "late"), h.told)
            assertEquals(Entry.Kind.SAY, h.chat.path.last().kind)
            h.end()
        }
    }

    @Test fun twoForNowAtOnceAreBothReadOnce() = test {
        repeat(100) {
            val (h, _) = busy()
            val waiting = listOf(h.say("a", How.AFTER), h.say("b", How.AFTER))
            waiting.map { launch(Dispatchers.Default) { h.worker.hasten(C, it, How.NOW) } }.forEach { it.join() }
            h.over()
            assertEquals(listOf("a", "b", "start"), h.told.sorted())
            h.asked.forEach(::paired)
            h.end()
        }
    }

    @Test fun stoppingDuringANowLeavesItReadOrInTheDraft() = test {
        repeat(200) { n ->
            val (h, _) = busy()
            h.say("a", How.NOW)
            spin(Random(n).nextInt(40_000))
            h.worker.stop(C); h.over()
            assertEquals(1, h.told.count { it == "a" } + h.drafts[C].text.lines().count { it == "a" })
            paired(h.history.of(h.chat).first)
            h.end()
        }
    }

    /** It may be read just before the failure, and then it's in the chat; otherwise it's in the draft, or starts another run. */
    @Test fun oneSentAsARunFailsIsInOnePlace() = test {
        var read = 0
        repeat(300) { n ->
            val h = Helm()
            h.model = { flow { emit(InferenceEvent.Delta("half an")); emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "broken"))) } }
            h.say("start")
            spin(Random(n).nextInt(40_000))
            h.say("a"); h.over()
            val told = h.told.count { it == "a" }
            assertEquals(1, told + h.drafts[C].text.lines().count { it == "a" })
            assertTrue(h.unread.files.isEmpty() && h.queued.isEmpty())
            read += told
            h.end()
        }
        assertTrue("both happened: $read", read in 1..299)
    }

    @Test fun oneSentRightAfterAStopIsAnswered() = test {
        repeat(100) {
            val (h, _) = busy()
            h.say("old"); h.worker.stop(C); h.say("new"); h.over()
            assertEquals(listOf("start", "new"), h.told)
            assertEquals("old", h.drafts[C].text)
            assertEquals("done", h.chat.path.last().text)
            h.end()
        }
    }

    @Test fun oneTakenAsItsReadIsInOnePlace() = test {
        repeat(200) { n ->
            val (h, go) = busy()
            val a = h.say("a")
            go.complete(Unit)
            spin(Random(n).nextInt(20_000))
            val got = h.worker.take(C, a); h.over()
            assertEquals(if (got == null) listOf("start", "a") else listOf("start"), h.told)
            assertEquals(if (got == null) "" else "a", h.drafts[C].text)
            h.end()
        }
    }

    // ---- what the model is sent ----

    /** Random answers, cut in on at random moments in every way: each request is one any provider takes, and nothing said is lost or read twice. */
    @Test fun everyRequestIsValidWheneverTheyCutIn() = test {
        var slowest = 0L to 0
        for (seed in 0 until 100) {
            val began = System.nanoTime()
            val r = Random(seed)
            val h = Helm()
            h.model = { n ->
                val m = Random(seed * 1000 + n)
                val events = ArrayList<InferenceEvent>()
                if (m.nextBoolean()) events += InferenceEvent.Thinking("hm")
                if (m.nextBoolean()) events += InferenceEvent.Delta("words")
                if (n < 12) repeat(m.nextInt(4)) { i ->
                    val id = "c$n-$i"
                    events += InferenceEvent.ToolDelta(id, "js", "{\"code\":"); events += InferenceEvent.ToolDelta(id, "js", "\"$n$i\"}"); events += InferenceEvent.ToolCall(ToolUse(id, "js", "{\"code\":\"$n$i\"}"))
                }
                if (events.none { it is InferenceEvent.Delta || it is InferenceEvent.ToolCall }) events += InferenceEvent.Delta("words")
                events += InferenceEvent.Carry("[\"signed\"]"); events += InferenceEvent.Completed(Usage())
                flow { for (e in events) { if (m.nextInt(3) == 0) delay(1); emit(e) } }
            }
            h.tool = { delay((it.hashCode() and 3).toLong()); h.worker.check(C); "ok" }
            h.say("start")
            val said = ArrayList<String>()
            repeat(1 + r.nextInt(5)) { i ->
                if (r.nextInt(3) > 0) delay(r.nextLong(4))
                said += "m$i"
                val a = h.say("m$i", How.entries[r.nextInt(3)])
                when (r.nextInt(8)) { 0 -> h.worker.hasten(C, a, How.NOW); 1 -> h.worker.move(C, a, 0); 2 -> h.worker.stop(C) }
            }
            h.over()
            h.asked.toList().forEach(::paired)
            paired(h.history.of(h.chat).first)
            assertEquals("seed $seed", said.sorted(), (h.told - "start" + h.drafts[C].text.lines().filter { it.isNotEmpty() }).sorted())
            assertTrue(h.chat.entries.none { it.tool?.state == ToolRun.State.FORMING || it.tool?.state == ToolRun.State.RUNNING })
            h.end()
            slowest = maxOf(slowest, (System.nanoTime() - began) / 1_000_000 to seed, compareBy { it.first })
        }
        println("slowest: ${slowest.first} ms, seed ${slowest.second}") // a stall would show here before it fails
    }

    // ---- making room ----

    private fun compact(args: String, more: Boolean = false) = flow {
        emit(InferenceEvent.ToolCall(ToolUse("k${newId()}", Compactor.NAME, args)))
        if (more) emit(InferenceEvent.ToolCall(ToolUse("m${newId()}", "js", "{}")))
        emit(InferenceEvent.Carry("[\"signed\"]"))
        emit(InferenceEvent.Completed(Usage()))
    }
    private val ALL = """{"action":"compact","collapse":[{"from":1,"to":3,"note":"The owner said: start. Two steps are done."}]}"""
    private fun kinds(h: Helm) = h.chat.path.joinToString(" ") { it.kind.name }

    /** Six steps that fill it, and what the model does when it's told. */
    private fun filling(h: Helm, then: (Int) -> Flow<InferenceEvent>) {
        h.limit = 40_000
        h.tool = { "long ".repeat(6_000) } // 7,500 tokens; the first nudge is at 27,200
        h.model = { n -> if (h.asked.last().any { it is ChatMessage.User && "From Helm" in it.text }) then(n) else if (h.asked.last().any { it is ChatMessage.User && "your own summary" in it.text }) says("done") else calls("x") }
    }

    @Test fun aRunThatFillsUpMakesRoomAndGoesOn() = test {
        val h = Helm(); filling(h) { compact(ALL) }
        h.say("start"); h.over()
        assertEquals("OWNER TOOL TOOL TOOL TOOL COMPACTION TOOL COMPACTION SAY", kinds(h))
        h.asked.forEach(::paired)
        assertTrue(h.results[4], h.results[4].startsWith("Done. This chat went from about "))
        // Between compactions each request begins with the one before.
        val sizes = h.asked.zipWithNext { a, b -> b.take(a.size) == a }
        assertEquals(listOf(true, true, true, true, false), sizes)
        assertEquals(1, h.left.get())
        // As the owner sees it, nothing has changed.
        assertEquals(4, h.chat.path.count { it.tool?.output == "long ".repeat(6_000) })
        val again = h.again()
        assertEquals(h.chat, again.chat)
        assertEquals(h.history.of(h.chat), again.history.of(again.chat))
    }

    /** Whenever Helm is killed, what's there has to make a request. */
    @Test fun killedAnywhereItsChatStillMakesSense() = test {
        val h = Helm(); filling(h) { compact(ALL, more = true) }
        h.say("start"); h.over()
        assertTrue(h.had.any { c -> c.path.any { it.tool?.name == Compactor.NAME && it.tool.output.isEmpty() } })
        for (c in h.had) {
            val killed = c.copy(entries = c.entries.map { e -> e.copy(tool = e.tool?.let { it.copy(state = it.state.kept()) }) })
            paired(h.history.of(killed).first)
            // It never says it did what isn't there, nor the other way round.
            val done = killed.path.count { Compaction.of(it)?.nudge == null && it.kind == Entry.Kind.COMPACTION }
            assertEquals(done, killed.path.count { it.tool?.name == Compactor.NAME && it.tool.output.startsWith("Done") })
        }
    }

    @Test fun whatTheOwnerSaysMeanwhileComesFirst() = test {
        for (how in listOf(How.NEXT, How.NOW)) {
            val h = Helm()
            val inCall = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            var first = true
            filling(h) { if (!first) compact(ALL) else flow {
                first = false
                emit(InferenceEvent.ToolCall(ToolUse("a", "js", "{\"code\":\"wait\"}"))); emit(InferenceEvent.ToolCall(ToolUse("b", Compactor.NAME, ALL)))
                emit(InferenceEvent.Carry("[\"signed\"]")); emit(InferenceEvent.Completed(Usage()))
            } }
            h.tool = { if ("wait" in it) { inCall.complete(Unit); go.await(); "ok" } else "long ".repeat(6_000) }
            h.say("start"); withTimeout(20_000) { inCall.await() }; h.say("hello", how); go.complete(Unit); h.over()
            h.asked.forEach(::paired)
            assertTrue(h.results.toString(), "Skipped: the owner sent a message." in h.results) // the first time
            assertTrue(h.results.any { it.startsWith("Done.") }) // the second
            assertEquals(1, h.chat.path.count { Compaction.of(it)?.collapse?.isNotEmpty() == true })
        }
    }

    @Test fun aFailedTurnIsTriedAgainWithTheSameNudge() = test {
        val h = Helm()
        var failed = false
        filling(h) { if (failed) compact(ALL) else flow {
            failed = true
            emit(InferenceEvent.ToolDelta("k", Compactor.NAME, "{\"act")); emit(InferenceEvent.Failed(InferenceError(InferenceErrorCode.RATE_LIMITED, "busy")))
        } }
        h.say("start"); h.over()
        assertEquals("OWNER TOOL TOOL TOOL TOOL COMPACTION TOOL COMPACTION SAY", kinds(h))
        assertEquals(h.asked[4], h.asked[5])
        h.asked.forEach(::paired)
    }

    @Test fun aCallHalfWrittenWhenHelmWasKilledIsLeftOut() {
        val h = Helm()
        val half = ToolRun("c2", "js", "{\"co", state = ToolRun.State.FAILED)
        val whole = ToolRun("c1", "js", "{}", "ok", ToolRun.State.DONE)
        val c = Chat(C, "").with(Entry("q", null, Entry.Kind.OWNER, "q")).with(Entry("s", "q", Entry.Kind.SAY, "words", turn = "t", model = "Auto", carry = "[\"signed\"]"))
        fun sent(vararg tools: ToolRun) = h.history.of(tools.fold(c) { to, t -> to.with(Entry(t.callId, to.leaf, Entry.Kind.TOOL, tool = t, turn = "t", model = "Auto")) }).first
        assertEquals(ChatMessage.Assistant("words"), sent(half).last())
        paired(sent(whole))
        assertEquals(3, sent(whole).size)
    }

    @Test fun aGuestHearsWithItsNextResult() = test {
        val h = Helm()
        h.store.add(Chat(C, ""))
        val said = CompletableDeferred<String>()
        val made = List(2) { Entry(parent = null, kind = Entry.Kind.TOOL, turn = "t", tool = ToolRun("c$it", "js", "{}")) }
        for (e in made) h.store.edit(C) { it.with(e.copy(parent = it.leaf)) }
        val inCall = CompletableDeferred<Unit>()
        h.tool = { inCall.complete(Unit); awaitCancellation() }
        h.worker.start(C) { said.complete(h.worker.serve(C, made)) }
        inCall.await(); h.say("later", How.AFTER); h.say("now", How.NOW)
        assertEquals("now\nlater", said.await())
        assertEquals("Skipped: the owner sent a message.", h.chat.entry(made[1].id)!!.tool!!.output)
    }

    @Test fun oneScheduledJobAwaitsDirectReplyAndKeepsItsBudgetThroughFinalSay() = test {
        for (limit in listOf(2, 3)) {
            val h = Helm()
            h.store.add(Chat(C, "Setup"))
            val request = spec("""{"everySeconds":900}""", """"ask":{"prompt":"Review","memory":true,"maxSteps":$limit}""", source = C)
            val run = Execution(request, lease = TriggerLease("trigger", 1), background = true)
            val budget = ProgramBudget(60_000)
            val release = CompletableDeferred<Unit>()
            val childBudget = CompletableDeferred<ProgramBudget?>()
            val admissions = mutableListOf<Execution>()
            val turns = mutableListOf<Execution?>()
            val tools = mutableListOf<ProgramBudget?>()
            h.worker.admitting = { task, _ -> admissions += task }
            h.childModel = { flow {
                childBudget.complete(kotlinx.coroutines.currentCoroutineContext()[ProgramBudget])
                release.await()
                emit(InferenceEvent.Delta("Checked costs"))
                emit(InferenceEvent.Completed(Usage()))
            } }
            h.model = { n ->
                turns += h.worker.execution(C)
                when (n) {
                    1 -> calls("delegate")
                    2 -> says("Review underway")
                    3 -> calls("resolve")
                    else -> says("Costs verified")
                }
            }
            h.tool = { args ->
                tools += kotlinx.coroutines.currentCoroutineContext()[ProgramBudget]
                if (JSONObject(args).getString("code") == "delegate")
                    h.worker.agents.spawnDirect(C, DirectSpec("reviewer", "Check costs"))
                else {
                    // The direct reply can wake the coordinator before the child finishes leaving.
                    h.worker.join(h.worker.agents.list(C).single().chatId)
                    h.worker.disposed(C, Disposition(TriggerAction.Resolve, """{"outcome":"Costs verified"}"""))
                }
                "ok"
            }
            val job = async(budget) { h.worker.scheduled(C, run, "Review") }
            if (limit == 3) withTimeout(10_000) {
                h.store.runs.first { it[C]?.status == "Waiting for workers" }
                assertTrue(childBudget.await() === budget)
                assertTrue(h.worker.execution(C) === run)
                assertFalse(Tools.Group.MEMORY in requireNotNull(h.worker.restrictions(C)).routineOff)
                assertEquals(listOf(C to run.claimId), h.store.swarm.assignments())
                assertFalse(job.isCompleted)
            }
            if (limit == 3) release.complete(Unit)
            val result = withTimeout(10_000) { job.await() }
            assertTrue(admissions.single() === run)
            assertTrue(turns.all { it === run })
            assertTrue(tools.all { it === budget })
            assertTrue(h.store.runs.value.isEmpty())
            assertTrue(h.store.swarm.assignments().isEmpty())
            assertEquals(MemberState.Stopped, h.worker.agents.list(C).single().state)
            if (limit == 3) {
                assertEquals(4, turns.size)
                assertEquals(2, tools.size)
                assertTrue(h.chat.path.any { it.kind == Entry.Kind.MESSAGE && it.text == "Checked costs" })
                assertEquals(ResultKind.Success, result.kind)
                assertEquals("Costs verified", h.chat.path.last().text)
                assertEquals(Entry.Kind.SAY, h.chat.path.last().kind)
            } else {
                assertEquals(2, turns.size)
                assertEquals(ResultKind.Failed, result.kind)
                assertTrue(result.text.contains("step limit"))
            }
        }
    }

    @Test fun routineWithoutAnExplicitLimitStopsAfterTwentyModelSteps() = test {
        val h = Helm()
        h.store.add(Chat(C, "Setup"))
        val request = spec("""{"everySeconds":900}""", """"ask":{"prompt":"Review"}""", source = C)
        h.model = { calls("step$it") }
        val result = h.worker.scheduled(C, Execution(request, lease = TriggerLease("trigger", 1)), "Review")
        assertEquals(ResultKind.Failed, result.kind)
        assertEquals("Reached the scheduled step limit", result.text)
        assertEquals(20, h.asked.size)
        assertTrue(h.store.swarm.assignments().isEmpty())
    }

    @Test fun scheduledTurnLimitsAreExplicitAndScopedToTheRun() = test {
        val h = Helm()
        h.model = { calls("one") }
        h.store.add(Chat(C, "Setup"))
        val request = spec("""{"inSeconds":10}""", """"ask":{"prompt":"work","maxSteps":1}""", source = C)
        val result = h.worker.scheduled(C, request, "work")
        assertEquals(ResultKind.Failed, result.kind)
        assertEquals(1, h.asked.size)
        assertNull(h.worker.scheduledSpec(C))
        h.model = { says("done") }
        assertEquals(ResultKind.Success, h.worker.scheduled(C, request.copy(chatId = C), "try again").kind)
        assertEquals(listOf("work", "try again"), h.told)
    }

    @Test fun aScheduledChatKeepsItsOuterDeadlineInTheIndependentWorkerScope() = test {
        val h = Helm()
        val remaining = CompletableDeferred<Long>()
        h.model = { if (it == 1) calls("budget") else says("done") }
        h.tool = {
            remaining.complete(kotlinx.coroutines.currentCoroutineContext()[ProgramBudget]?.left() ?: -1)
            "ok"
        }
        val runner = ScheduledRunner({ _, _ -> error("unexpected") }) { spec, prompt ->
            h.worker.scheduled(C, spec, prompt)
        }
        h.store.add(Chat(C, "Setup"))
        val outcome = runner.run(spec("""{"inSeconds":5}""", """"ask":{"prompt":"check"}""", source = C), timeoutMs = 5000)
        assertEquals(ResultKind.Success, outcome.kind)
        assertTrue(remaining.await() in 1..5000)
    }

    @Test fun scheduledAdmissionNeverAppendsToABusyChat() = test {
        val (h, go) = busy()
        val request = spec("""{"inSeconds":10}""", """"threadMode":"NEW_CHAT","ask":{"prompt":"later"}""")
        assertTrue(runCatching { h.worker.scheduled(C, request, "later") }.isFailure)
        go.complete(Unit)
        h.over()
        assertEquals(listOf("start"), h.told)
    }

    private companion object { const val C = "chat" }

    @Test
    fun originatingRunsAndAttachedReplyAllowOneFinalSayAfterDisposition() = test {
        val h = Helm()
        h.store.add(Chat(C, "Setup"))
        val spec = spec("""{"everySeconds":900}""", """"ask":{"prompt":"Check","maxSteps":1}""", source = C)
        val first = Execution(spec, claimId = "first", lease = TriggerLease("first", 1))
        val second = first.copy(claimId = "second", targetChatId = C, lease = TriggerLease("second", 1))
        h.worker.scheduled(C, first, "Check")
        h.worker.scheduled(C, second, "Check")
        val reply = Ask(newId(), "Use Tuesday", emptyList(), How.NEXT)
        val next = first.copy(claimId = "reply", targetChatId = C, reply = reply, lease = TriggerLease("first", 8))
        h.model = { if (it == 3) calls("resolve", "should not run") else says("Tuesday booked") }
        val actions = mutableListOf<String>()
        h.tool = {
            actions.add(org.json.JSONObject(it).getString("code"))
            h.worker.disposed(C, Disposition(TriggerAction.Resolve, """{"outcome":"Tuesday booked"}"""))
            "done"
        }
        assertEquals(ResultKind.Success, h.worker.scheduled(C, next, reply.text).kind)
        assertEquals(listOf("resolve"), actions)
        assertEquals(4, h.asked.size)
        assertEquals(listOf("done", "done", "Tuesday booked"), h.chat.path.filter { it.kind == Entry.Kind.SAY }.map { it.text })
        assertEquals("Check", h.chat.triggerAnchor("first")!!.text)
        assertEquals("Use Tuesday", h.chat.triggerAnchor("reply")!!.text)
        assertNull(h.worker.execution(C))
    }

    @Test
    fun emptyOrToolBearingFinalReplyFallsBackToRecordedQuestion() = test {
        for (badTool in listOf(false, true)) {
            val h = Helm()
            h.store.add(Chat(C, "Setup"))
            val run = Execution(spec("""{"everySeconds":900}""", """"ask":{"prompt":"Check"}""", source = C))
            h.model = { n ->
                if (n == 1) calls("ask") else if (badTool) calls("forbidden") else says("")
            }
            var count = 0
            h.tool = {
                count++
                h.worker.disposed(C, Disposition(TriggerAction.NeedsOwner, """{"question":"Which day?"}"""))
                "ok"
            }
            assertEquals(ResultKind.Success, h.worker.scheduled(C, run, "Check").kind)
            assertEquals(1, count)
            assertEquals(2, h.asked.size)
            assertEquals("Which day?", h.chat.path.single { it.kind == Entry.Kind.SAY }.text)
            val request = h.history.request(Chat(C, "Setup"), "resolve again", listOf(Compactor.TOOL), null, run, 100000).conversation
            assertTrue(request.tools.isEmpty())
            assertTrue(request.encode().contains("Which day?"))
            assertFalse(request.encode().contains("resolve again"))
        }
    }

    @Test
    fun freshRunIsVisibleBeforeOwnerQueuesAReply() = test {
        val h = Helm()
        val spec = spec("""{"everySeconds":900}""", """"threadMode":"NEW_CHAT","ask":{"prompt":"go"}""")
        val run = Execution(spec)
        val go = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        h.model = {
            flow {
                asked.complete(Unit)
                go.await()
                emit(InferenceEvent.Delta("done"))
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        val job = async { h.worker.scheduled(C, run, "go") }
        asked.await()
        assertTrue(h.store.list.value.orEmpty().any { it.id == C })
        assertEquals(run.claimId, h.chat.path.first().routineRunId)
        h.say("reply")
        go.complete(Unit)
        job.await()
        h.over()
        assertEquals(run.claimId, h.chat.originRunId)
        assertEquals(listOf("go", "reply"), h.told)
    }

    @Test
    fun routineHistoryIsBoundedOnBothModelPaths() {
        val h = Helm()
        var c = Chat(C, "Setup").with(Entry(parent = null, kind = Entry.Kind.OWNER, text = "Setup details"))
        repeat(15) {
            if (it == 4) c = c.with(Entry(parent = c.leaf, kind = Entry.Kind.OWNER, text = "Owner correction"))
            c = c.with(Entry(parent = c.leaf, kind = Entry.Kind.OWNER, text = "prompt $it " + "x".repeat(1500), routineRunId = "$it"))
        }
        val run = Execution(spec("""{"everySeconds":900}""", """"ask":{"prompt":"Check"}""", source = C), input = "UNTRUSTED")
        for (model in listOf(ModelChoice(), ModelChoice("phone", "local", "id"))) {
            val view = c.copy(model = model)
            val asked = h.history.request(view, "system", emptyList(), null, run, 100000).conversation
            assertEquals(9, asked.messages.filterIsInstance<ChatMessage.User>().count { it.text.contains("prompt") })
            val limited = h.history.request(view, "system", emptyList(), null, run, null).conversation
            assertTrue(Compactor.estimate(limited) <= 4096 * 0.7)
            assertTrue(limited.encode().toByteArray().size <= 131072)
            assertTrue(limited.encode().contains("UNTRUSTED"))
            assertFalse(Chats.encode(view).toString().contains("UNTRUSTED"))
            assertTrue(asked.encode().contains("Setup details"))
            assertTrue(asked.encode().contains("Owner correction"))
            assertEquals(17, view.path.size)
        }
    }

    @Test
    fun pinnedBytesOutliveEditsAndDetectTampering() {
        val h = Helm()
        val skills = Skills(h.root.resolve("skills"), { mapOf("demo" to "original") })
        val pins = Bindings(h.root.resolve("pins"))
        val a = file("id")
        val c = Chat(C, "test").with(Entry(parent = null, kind = Entry.Kind.OWNER, files = listOf(a)))
        h.chats.attachment(a.id).writeText("A")
        val saved = pins.snapshot(org.json.JSONArray("""[{"skill":"demo"},{"file":"id"}]"""), c, h.chats, skills)
        val skill = Binding.parse(saved.getJSONObject(0))
        val file = Binding.parse(saved.getJSONObject(1))
        h.chats.attachment(a.id).writeText("B")
        assertEquals("A", pins.file(file).readText())
        val original = pins.file(skill)
        assertEquals("original", original.readText())
        original.writeText("tampered")
        assertTrue(runCatching { pins.file(skill) }.isFailure)
        pins.sweep(listOf(file))
        assertFalse(original.exists())
    }

    @Test
    fun backgroundCompletionLeavesQueuedOwnerWorkForForeground() = test {
        val h = Helm()
        val run = Execution(spec("""{"everySeconds":900}"""), background = true)
        h.worker.foreground = false
        val go = CompletableDeferred<Unit>()
        val began = CompletableDeferred<Unit>()
        h.model = {
            flow {
                began.complete(Unit)
                go.await()
                emit(InferenceEvent.Delta("ok"))
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        val job = async { h.worker.scheduled(C, run, "routine") }
        began.await()
        h.say("owner")
        go.complete(Unit)
        assertEquals(ResultKind.Success, job.await().kind)
        assertEquals(listOf("routine"), h.told)
        h.worker.foreground = true
        h.worker.resumeQueued()
        h.over()
        assertEquals(listOf("routine", "owner"), h.told)
    }

    @Test
    fun failedFreshRunReturnsQueuedReplyToDrafts() = test {
        val h = Helm()
        val go = CompletableDeferred<Unit>()
        val began = CompletableDeferred<Unit>()
        h.model = {
            flow {
                began.complete(Unit)
                go.await()
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        val run = Execution(spec("""{"everySeconds":900}""", """"threadMode":"NEW_CHAT","ask":{"prompt":"go"}"""))
        val job = async { h.worker.scheduled(C, run, "go") }
        began.await()
        val reply = h.say("owner")
        go.complete(Unit)
        assertEquals(ResultKind.Failed, job.await().kind)
        assertTrue(h.drafts.has(reply))
    }

    @Test
    fun repeatingSameJsCodeWithTickingDigitsTriggersRepeatHardStop() = test {
        val h = Helm()
        h.model = { n ->
            flow {
                emit(InferenceEvent.ToolCall(ToolUse("c$n", "js", """{"about":"Check timer attempt $n","code":"print(ui.see())"}""")))
                emit(InferenceEvent.Completed(Usage()))
            }
        }
        var secs = 59
        h.tool = { "45m Timer\n18:${secs--}\nPause" }
        h.say("how much time is left?")
        h.over()
        assertEquals(6, h.asked.size)
        assertTrue(h.nudges.any { it != null && it.contains("same result") })
        assertTrue(h.chat.path.any { it.text.contains("same step kept giving the same result") })
    }

    @Test
    fun thisChatRoutineWaitsForBusyOwnerAndKeepsHistory() = test {
        val (h, go) = busy()
        val raw = org.json.JSONObject("""{"name":"Ride","threadMode":"THIS_CHAT","when":{"everySeconds":3600},"ask":{"prompt":"Check fares"}}""")
        val spec = JobSpec.parse(raw, source = C)
        val run = Execution(spec, claimId = "r1", jobId = "j1", source = C, targetChatId = C, lease = TriggerLease("r1", 1))
        assertTrue(run.targetsOrigin)
        val job = async { h.worker.scheduled(C, run, "Check fares") }
        go.complete(Unit)
        val result = job.await()
        assertEquals(ResultKind.Failed, result.kind)
        assertEquals("Finished without a disposition", result.text)
        h.over()
        assertEquals(listOf("start", "Check fares"), h.told)
        assertNull(h.chat.originRoutineId)
    }

    @Test
    fun thisChatRoutineSkipsNeutrallyWhenPersonalChatStaysBusyOrIsGone() = test {
        val (h, go) = busy()
        h.worker.originAdmissionWaitMs = 40L
        val raw = org.json.JSONObject("""{"name":"Ride","threadMode":"THIS_CHAT","when":{"everySeconds":3600},"ask":{"prompt":"Check fares"}}""")
        val spec = JobSpec.parse(raw, source = C)
        val run = Execution(spec, claimId = "r1", jobId = "j1", source = C, targetChatId = C, lease = TriggerLease("r1", 1))
        val skipped = h.worker.scheduled(C, run, "Check fares")
        assertEquals(ResultKind.Stopped, skipped.kind)
        assertTrue(skipped.neutral)
        // An explicit owner continuation reply waits for the busy turn instead of skipping/dropping.
        val reply = Ask(newId(), "Keep checking", emptyList(), How.NEXT)
        val replyRun = run.copy(claimId = "r-reply", reply = reply)
        val replyJob = async { h.worker.scheduled(C, replyRun, reply.text) }
        delay(80L)
        go.complete(Unit)
        assertEquals("Finished without a disposition", replyJob.await().text)
        h.over()
        assertEquals(listOf("start", "Keep checking"), h.told)

        // Unanswered interactive questions are not displaced by background THIS_CHAT runs.
        h.store.edit(C) { c ->
            c.with(
                Entry(
                    parent = c.leaf,
                    kind = Entry.Kind.TOOL,
                    turn = "q-turn",
                    tool = ToolRun("q1", Questions.NAME, WINDOW, Questions.RECEIPT, ToolRun.State.DONE),
                ))
        }
        assertTrue(h.chat.pendingQuestions() != null)
        val displaced = h.worker.scheduled(C, run.copy(claimId = "r-q"), "Check fares")
        assertEquals(ResultKind.Stopped, displaced.kind)
        assertTrue(displaced.neutral)
        assertTrue(h.chat.pendingQuestions() != null)

        // Missing personal chat fails closed and never creates a new chat.
        val missing = JobSpec.parse(raw, source = "deleted-chat")
        val missingRun = Execution(missing, claimId = "r2", jobId = "j2", source = "deleted-chat", targetChatId = "deleted-chat")
        val gone = h.worker.scheduled("deleted-chat", missingRun, "Check fares")
        assertEquals(ResultKind.Failed, gone.kind)
        assertTrue(gone.originMissing)
        assertNull(h.store.chat("deleted-chat"))
    }

    @Test
    fun historyDropsForeignCarryImmediatelyWhenSwitchingModels() {
        val h = Helm()
        val carry = """[{"type":"reasoning.text","text":"prior thought","index":0}]"""
        val q1 = Entry("q1", null, Entry.Kind.OWNER, "first")
        val t1 = Entry("t1", "q1", Entry.Kind.THINKING, "prior thought", turn = "turn1", model = "DeepSeek V4.1 Flash", carry = carry)
        val a1 = Entry("a1", "t1", Entry.Kind.SAY, "answer", turn = "turn1", model = "DeepSeek V4.1 Flash")
        val q2 = Entry("q2", "a1", Entry.Kind.OWNER, "follow up")
        val sameModelChat = Chat(
            id = "c1",
            title = "Switch",
            entries = listOf(q1, t1, a1, q2),
            leaf = "q2",
            model = ModelChoice("DeepSeek V4.1 Flash · OpenRouter", "openrouter", "deepseek/deepseek-v4.1-flash-1214"),
        ).numbered()
        val sameMsgs = h.history.of(sameModelChat).first
        assertEquals(carry, (sameMsgs[1] as ChatMessage.Assistant).carry)

        val switchedChat = sameModelChat.copy(
            model = ModelChoice("Claude Sonnet 5.6 · OpenRouter", "openrouter", "anthropic/claude-sonnet-5.6"),
        )
        val switchedMsgs = h.history.of(switchedChat).first
        assertNull((switchedMsgs[1] as ChatMessage.Assistant).carry)
    }
}
