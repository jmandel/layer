package dev.mandel.layer.helm

import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.*
import org.junit.Test

class NavTest {
    private val chat = ActiveDest.Chat("root")
    private val worker = ChatDetail.Worker("worker")
    private val sides = ChatDetail.SideChats("worker", worker)
    private val thread = ChatDetail.SideThread("worker", "thread", sides)
    private val artifact = ChatDetail.Artifact(ArtifactTarget.Chart("worker", "entry", 1), thread)
    private val folder = ChatDetail.Files("a/b")
    private val trigger = ActiveDest.Routine("job", RoutineDetail.Trigger("trigger"))
    private val start = Nav(HomeTab.ROUTINES).open(trigger)
    private val destinations = listOf(
        chat, trigger, ActiveDest.Routine("job"), ActiveDest.Skill("new"),
        ActiveDest.NewSkill("new"), ActiveDest.Settings,
    ) + listOf(
        ChatDetail.Board, worker, folder, ChatDetail.Files(), ChatDetail.Files(""),
        ChatDetail.Tasks("root", "preview", folder), ChatDetail.Tasks("root"),
        ChatDetail.Info, sides, thread, ChatDetail.SideThread("worker", "quote", worker),
        ChatDetail.Browser("root"), ChatDetail.Browser("worker", "tab", thread),
        ChatDetail.Browser("root", up = ChatDetail.Files()), ChatDetail.Call("root", "call"), ChatDetail.Call("root", "call", ChatDetail.Files()),
        ChatDetail.Screen("root"), ChatDetail.Screen("worker", 123, thread),
        ChatDetail.Screen("worker", 123, ChatDetail.Board), artifact,
        ChatDetail.Artifact(ArtifactTarget.File("root", ArtifactFileSource.Stored("id"))),
        ChatDetail.Artifact(ArtifactTarget.File("root", ArtifactFileSource.Linux("a/b/c")), folder),
    ).map { chat.copy(detail = it) } + listOf(
        RoutineDetail.Playbook, RoutineDetail.File("script.js"), RoutineDetail.NewFile,
    ).map { trigger.copy(detail = it) }

    @Test fun browserTracksItsSourceTabAndParent() {
        val browser = ChatDetail.Browser("worker", "tab", thread)
        val nav = Nav().open(chat)
        assertEquals("worker", browser.source("root"))
        assertEquals("browser/worker/tab", browser.entityKey(chat))
        assertEquals(nav.showDetail(thread), nav.showDetail(browser).back())
        assertEquals(nav, nav.showDetail(ChatDetail.Browser("root")).back())
    }

    @Test fun whatWasOpenedFromFilesGoesBackThere() {
        val chatOnly = Nav().open(chat)
        val files = ChatDetail.Files()
        for (dest in listOf(ChatDetail.Call("root", "call", files), ChatDetail.Browser("root", "tab", files))) {
            assertEquals(chatOnly.showDetail(files), chatOnly.showDetail(dest).back())
        }
        assertEquals(chatOnly, chatOnly.showDetail(ChatDetail.Call("root", "call")).back())
    }

    @Test fun triggerContinuationRestoresItsExactParent() {
        val next = start.follow(chat.copy(replyToTriggerId = "trigger"))
        assertEquals("trigger", (next.open!!.active as ActiveDest.Chat).replyToTriggerId)
        assertEquals(start, next.back())
        assertEquals(start, next.showDetail(artifact).closeDetail().back())
        assertEquals(Nav(HomeTab.ROUTINES), next.back()!!.back()!!.back())
    }

    @Test fun onlyOneReturnSlotAndHomeSelectionIsIndependent() {
        val a = Nav().open(chat)
        val b = a.follow(trigger)
        assertEquals(a, b.follow(chat))
        assertEquals(a, b.open(chat))
        assertEquals(trigger, b.follow(ActiveDest.Settings).open!!.cameFrom)
        assertEquals(b.open, b.selectHome(HomeTab.SKILLS).open)
        assertEquals(HomeTab.SKILLS, b.selectHome(HomeTab.SKILLS).home)
        assertEquals(null, b.open(ActiveDest.Settings).open!!.cameFrom)
        assertEquals(null, Nav().back())
    }

    @Test fun workerArtifactUnwindsThroughExactSourceAndPinsBothChats() {
        val nav = start.follow(chat).showDetail(artifact)
        assertEquals(setOf("root", "worker"), nav.chatIds())
        assertEquals(setOf("root", "worker"), nav.follow(ActiveDest.Settings).chatIds())
        assertEquals("worker", artifact.source("root"))
        assertEquals(listOf(artifact, thread, sides, worker, ChatDetail.Board), nav.open!!.active.chain.toList())
        assertEquals(start.follow(chat), nav.closeDetail())
        assertEquals(start.follow(chat).showDetail(thread), nav.back())
        assertEquals(start.follow(chat).showDetail(ChatDetail.Info), nav.showDetail(ChatDetail.Info))
    }

    @Test fun foldersAndTasksUnwindThroughRootAndOverview() {
        val previews = ChatDetail.Tasks("root", "preview", folder)
        val nav = Nav().open(chat).showDetail(previews)
        assertEquals(listOf(previews, folder, ChatDetail.Files("a"), ChatDetail.Files(""), ChatDetail.Files()),
            nav.open!!.active.chain.toList())
        assertNotEquals(ChatDetail.Files().entityKey(chat), ChatDetail.Files("").entityKey(chat))
        assertNotEquals(ActiveDest.NewSkill("new").entityKey, ActiveDest.Skill("new").entityKey)
    }

    @Test fun projectionNeverMutatesOrSelectsByTouch() {
        assertEquals(Projection(Pane.Home), Nav().project(false))
        assertEquals(Projection(Pane.Home, Pane.Dashboard), Nav().project(true))
        for (dest in destinations) {
            val nav = Nav().open(dest)
            val folded = if (dest.detail == null) Pane.Active else Pane.Detail
            val second = if (dest.detail == null) Pane.Home else Pane.Detail
            assertEquals(Projection(folded), nav.project(false))
            assertEquals(Projection(Pane.Active, second), nav.project(true))
            assertEquals(Projection(folded), nav.project(false))
        }
    }

    @Test fun editorExitsCommitOnceAndOnlyAfterConfirmation() {
        for (dest in listOf(
            ActiveDest.Skill("slug"), ActiveDest.NewSkill("draft"),
            trigger.copy(detail = RoutineDetail.Playbook), trigger.copy(detail = RoutineDetail.NewFile),
            trigger.copy(detail = RoutineDetail.File("script.js")),
        )) {
            val original = Nav().open(dest)
            val navigation = OwnerNavigation(original) {}
            navigation.dirty = true
            var committed = 0
            val exit = requireNotNull(original.back())
            navigation.dispatch(exit) { committed++ }
            assertEquals(original, navigation.nav)
            assertNotNull(navigation.pending)
            navigation.confirm(false)
            assertTrue(navigation.dirty)
            assertEquals(0, committed)
            navigation.dispatch(start) { committed++ }
            navigation.confirm(true)
            navigation.confirm(true)
            assertEquals(start, navigation.nav)
            assertEquals(1, committed)
            assertFalse(navigation.dirty)
        }
    }

    @Test fun mismatchedDetailCannotBeAttached() {
        assertThrows(IllegalArgumentException::class.java) { start.showDetail(worker) }
        assertThrows(IllegalArgumentException::class.java) { Nav().open(chat).showDetail(RoutineDetail.Playbook) }
    }

    @Test fun everyDestinationRoundTripsAndEveryBackChainTerminates() {
        for (dest in destinations) {
            val nav = Nav(HomeTab.SKILLS, Open(dest, chat.copy(detail = artifact, replyToTriggerId = "trigger")))
            val bytes = ByteArrayOutputStream()
            ObjectOutputStream(bytes).use { it.writeObject(nav) }
            var restored = ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as Nav }
            assertEquals(nav, restored)
            assertEquals(dest.entityKey, restored.open!!.active.entityKey)
            val seen = mutableSetOf<Nav>()
            while (true) {
                assertTrue(seen.add(restored))
                restored = restored.back() ?: break
            }
            assertEquals(Nav(HomeTab.SKILLS), restored)
        }
    }
}
