package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class WorkspacePresentationTest {
    private val root = Workspace("root")
    private val crease = Posture(352, 0, 352, 800, horizontal = false, halfOpen = false, separating = false, occluding = false)

    private fun layout(
        width: Float = 673f, height: Float = 800f, threads: Boolean = false,
        fraction: Float? = null, fold: Posture? = null, density: Float = 1f, inset: Float = 0f,
    ) = resolvePaneLayout(width, height, 664f, threads, fraction, fold, density, inset)

    @Test fun breakpointsUseTheWindowBeforeImeOrStatusBarInsets() {
        assertFalse(layout(360f).split)
        assertFalse(layout(663f).split)
        assertFalse(layout(height = 479f).split)
        assertTrue(layout(664f, 480f, inset = 32f).split)
        val wide = layout()
        assertEquals(PaneRect(0f, 0f, 336f, 800f), wide.primary)
        assertEquals(PaneRect(336f, 0f, 1f, 800f), wide.divider)
        assertEquals(PaneRect(337f, 0f, 336f, 800f), wide.secondary)
    }

    @Test fun threadsResizeOnTheLeftAndCompanionsResizeOnTheRight() {
        val sidebar = layout(threads = true, fraction = SIDEBAR)
        val threadsPane = requireNotNull(sidebar.secondary)
        assertEquals(0f, threadsPane.x, 0f)
        assertEquals(672f * SIDEBAR, threadsPane.width, 0.001f)
        assertEquals(threadsPane.width + 1, sidebar.primary.x, 0.001f)
        val companion = layout(fraction = SIDEBAR)
        assertEquals(0f, companion.primary.x, 0f)
        assertEquals(sidebar.primary.width, companion.primary.width, 0.001f)
        assertEquals(companion.primary.width + 1, companion.secondary!!.x, 0.001f)
        for (threads in listOf(true, false)) {
            val collapsed = layout(threads = threads, fraction = 0f)
            assertEquals(PaneRect(0f, 0f, 673f, 800f), collapsed.primary)
            assertEquals(0f, collapsed.secondary!!.width, 0f)
            assertTrue(collapsed.split) // keep the restore handle
        }
        assertEquals(336f, layout(threads = true, fraction = 2f).primary.width, 0f)
        // Companions can grow past 50% while keeping at least MIN_PRIMARY_DP for the main chat.
        assertEquals(MIN_PRIMARY_DP, layout(threads = false, fraction = 2f).primary.width, 0.001f)
        assertEquals(672f * 0.62f, layout(threads = false, fraction = 0.62f).secondary!!.width, 0.001f)
    }

    @Test fun releaseStaysWhereDroppedOrCollapsesAtEdge() {
        assertEquals(0f, settleFraction(-1f), 0f)
        assertEquals(0f, settleFraction(0.05f), 0f)
        assertEquals(0.16f, settleFraction(0.10f, minOpen = 0.16f, maxOpen = 0.50f), 0f)
        assertEquals(0.31f, settleFraction(0.31f, minOpen = 0.16f, maxOpen = 0.50f), 0f)
        assertEquals(0.42f, settleFraction(0.42f, minOpen = 0.22f, maxOpen = 0.68f), 0f)
        assertEquals(0.61f, settleFraction(0.61f, minOpen = 0.22f, maxOpen = 0.68f), 0f)
        assertEquals(0.68f, settleFraction(0.90f, minOpen = 0.22f, maxOpen = 0.68f), 0f)
    }

    @Test fun flatOffsetCreaseIsASnapTargetAndStaleBoundsAreIgnored() {
        val flat = layout(width = 720f, fold = crease)
        assertFalse(flat.fixed)
        assertEquals(352f, flat.divider!!.x + .5f, .001f)
        assertEquals(719f * SIDEBAR, layout(720f, threads = true, fraction = SIDEBAR, fold = crease).divider!!.x, .001f)
        for (invalid in listOf(crease.copy(bottom = 500), crease.copy(left = 800, right = 800),
            crease.copy(left = 370, right = 340), crease.copy(left = 100, right = 100))) {
            assertEquals(layout(), layout(fold = invalid))
        }
    }

    @Test fun separatingHingeOverridesCollapseAndBothPanesAvoidOcclusion() {
        val hinge = crease.copy(left = 320, right = 340, separating = true, occluding = true)
        val fixed = layout(fraction = 0f, fold = hinge)
        assertTrue(fixed.fixed)
        assertEquals(320f, fixed.primary.width, 0f)
        assertEquals(340f, fixed.secondary!!.x, 0f)
        assertEquals(20f, fixed.divider!!.width, 0f)
        val narrow = layout(fold = hinge.copy(left = 250, right = 270))
        assertFalse(narrow.split)
        assertEquals(PaneRect(270f, 0f, 403f, 800f), narrow.primary)
    }

    @Test fun tabletopUsesWindowPixelsAndLeavesTheConversationBelowTheHinge() {
        val fold = Posture(0, 600, 1200, 624, horizontal = true, halfOpen = true, separating = true, occluding = true)
        for (threads in listOf(true, false)) {
            val table = layout(600f, 660f, threads, SIDEBAR, fold, density = 2f, inset = 24f)
            assertTrue(table.tabletop && table.fixed)
            assertTrue(table.raiseEditor(300f, primaryFocused = true))
            assertFalse(table.raiseEditor(300f, primaryFocused = false))
            assertFalse(table.raiseEditor(100f, primaryFocused = true))
            assertEquals(PaneRect(0f, 0f, 600f, 276f), table.secondary)
            assertEquals(PaneRect(0f, 276f, 600f, 12f), table.divider)
            assertEquals(PaneRect(0f, 288f, 600f, 348f), table.primary)
        }
        assertFalse(layout(600f, fold = fold.copy(right = 400)).split)
    }

    @Test fun idleAndHistoricalChatsStayInThreadsUntilExplicitlyOpened() {
        assertNull(root.resolveCompanion(false, false))
        assertEquals(CompanionPane.Board, root.resolveCompanion(true, false))
        assertEquals(CompanionPane.Screen("root"), root.resolveCompanion(true, true))
        val board = root.openBoard()
        assertEquals(board, board.openBoard())
        assertEquals(CompanionPane.Board, board.resolveCompanion(false, false))
        assertEquals(CompanionPane.Board, board.resolveCompanion(true, true))
        val closed = board.closeCompanion()
        assertNull(closed.resolveCompanion(true, true))
        assertEquals(closed, board.toggleBoard(split = true, boardVisible = true))
        assertEquals(board, closed.toggleBoard(split = true, boardVisible = false))
        assertEquals(CompanionPane.Board, closed.openBoard().resolveCompanion(true, true))
        assertEquals(CompanionPane.Screen("root"), closed.openStage().resolveCompanion(true, true))
    }

    @Test fun incomingScreenDoesNotDisplaceBoardButExplicitScreenWins() {
        assertEquals(CompanionPane.Board, root.resolveCompanion(true, true, boardWasVisible = true))
        assertEquals(CompanionPane.Screen("root"), root.openStage(true).resolveCompanion(true, true, boardWasVisible = true))
        assertEquals(CompanionPane.Screen("root"), root.resolveCompanion(false, true, boardWasVisible = true))
        assertNull(root.closeCompanion().resolveCompanion(true, true, boardWasVisible = true))
        assertEquals(root.selectMember("reader"), Workspace("root", "reader").openStage().navigateBack(true, true))
    }

    @Test fun automaticPanesAndReselectingBoardDoNotAddBackSteps() {
        for (live in listOf(false, true)) assertNull(root.navigateBack(true, live))
        assertNull(root.openBoard().navigateBack(true, false))
        val board = root.openBoard(replacingScreen = true)
        assertEquals(root.openStage(), board.navigateBack(true, true))
        assertNull(board.navigateBack(true, false))
        assertNull(root.openStage().navigateBack(true, true))
    }

    @Test fun selectingSeveralWorkersNeverBuildsAStack() {
        val worker = root.openBoard().selectMember("reader").selectMember("writer")
        assertEquals(worker, worker.selectMember("writer"))
        assertEquals(CompanionPane.Board, worker.resolveCompanion(false, true))
        val coordinator = worker.navigateBack(true, true)!!
        assertEquals("root", coordinator.chatId)
        assertEquals(CompanionPane.Board, coordinator.resolveCompanion(true, true))
        assertNull(coordinator.navigateBack(true, true))
        assertEquals("writer", worker.closeCompanion().chatId)
    }

    @Test fun screenFromBoardRestoresWorkerEvenWhenShowingCoordinatorScreen() {
        val worker = root.selectMember("reader")
        for (id in listOf("reader", "root")) {
            val screen = worker.openStage(fromBoard = true, id = id)
            assertEquals(CompanionPane.Screen(id), screen.resolveCompanion(true, true))
            assertEquals(worker, screen.navigateBack(true, true))
            assertEquals(worker, screen.screenEnded())
            assertEquals("reader", screen.openBoard(replacingScreen = true).chatId)
            assertEquals(CompanionPane.Board, screen.resolveCompanion(false, false))
        }
    }

    @Test fun foldFollowsDeliberateInteractionAndCompactBackUnwindsWorkerBoardCoordinator() {
        assertEquals(Foreground.Conversation, root.compactDestination(true))
        val board = root.openBoard()
        assertEquals(Foreground.Board, board.compactDestination(true))
        val worker = board.selectMember("reader")
        assertEquals(Foreground.Conversation, worker.compactDestination(true))
        assertEquals(board, worker.navigateBack(false, true))
        assertEquals(root, board.navigateBack(false, false))
        assertNull(root.navigateBack(false, true))
        val screen = root.openStage()
        assertEquals(Foreground.Screen, screen.compactDestination(true))
        assertEquals(Foreground.Conversation, screen.compactDestination(false))
        assertEquals(root, screen.navigateBack(false, true))
    }

    @Test fun loadingAndUnreadableMembersKeepBoardAndConfirmedRemovalSelectsCoordinator() {
        val worker = root.selectMember("reader")
        assertEquals(worker, worker.reconcile(null))
        val member = AgentMember("root", "reader", "root", "name", AgentKind.SWARM, "read", MemberState.Killed, 1, null, true)
        assertEquals(worker, worker.reconcile(GroupSummary(members = listOf(member))))
        assertEquals(root.selectMember("root"), worker.reconcile(GroupSummary()))
    }

    @Test fun sideChatOverlaysExactlyOneCompanionAndReturnsThroughEitherPosture() {
        for (under in listOf(root, root.openBoard(), root.openStage(), root.selectMember("child"),
            root.openBoard().openStage(true, "child"), root.closeCompanion())) {
            val side = under.openSide("private")
            assertEquals(CompanionPane.SideChat(under.chatId), side.resolveCompanion(true, true))
            assertEquals(Foreground.Conversation, side.compactDestination(true))
            assertEquals(under, side.navigateBack(split = true, live = true))
            assertEquals(under, side.navigateBack(split = false, live = false))
            assertEquals(under, side.openSide().closeCompanion())
            assertFalse(side.selectMember("other").sideOpen)
        }
    }

    @Test fun incomingAndEndingScreensLeaveSideChatInPlace() {
        val side = root.openSide("one")
        assertEquals(CompanionPane.SideChat("root"), side.resolveCompanion(false, true))
        assertEquals(side, root.openStage().openSide("one").screenEnded())
        assertEquals(CompanionPane.Screen("root"), side.openStage().resolveCompanion(false, true))
        assertEquals(0.48f, settleFraction(.48f, minOpen = 0.22f, maxOpen = 0.68f), .001f)
    }

    @Test fun primaryScreenEdgesTrackOnlyOuterWindowEdges() {
        assertEquals(true to true, layout(360f).primaryScreenEdges(360f))
        assertEquals(false to true, layout(673f, threads = true, fraction = SIDEBAR).primaryScreenEdges(673f))
        assertEquals(true to false, layout(673f, threads = false, fraction = BALANCED).primaryScreenEdges(673f))
        assertEquals(true to true, layout(673f, threads = true, fraction = 0f).primaryScreenEdges(673f))
        assertEquals(true to true, layout(673f, threads = false, fraction = 0f).primaryScreenEdges(673f))
        val tabletop = Posture(0, 600, 1200, 624, horizontal = true, halfOpen = true, separating = true, occluding = true)
        assertEquals(true to true, layout(600f, 660f, fold = tabletop, density = 2f, inset = 24f).primaryScreenEdges(600f))
        val rightHinge = crease.copy(left = 250, right = 270, separating = true, occluding = true)
        assertEquals(false to true, layout(673f, fold = rightHinge).primaryScreenEdges(673f))
        val leftHinge = crease.copy(left = 403, right = 423, separating = true, occluding = true)
        assertEquals(true to false, layout(673f, fold = leftHinge).primaryScreenEdges(673f))
        assertEquals(false to false, layout(0f).primaryScreenEdges(0f))
    }

    @Test fun artifactsUnwindAboveBoardScreenAndSideChat() {
        val target = ArtifactTarget.File("root", ArtifactFileSource.Stored("id"))
        for (base in listOf(root.openBoard(), root.openStage(), root.openSide("private"), root.closeCompanion())) {
            val shown = base.openArtifact(target)
            assertEquals(CompanionPane.Artifact(target), shown.resolveCompanion(true, true, true))
            assertEquals(Foreground.Conversation, shown.compactDestination(true))
            assertEquals(base, shown.closeCompanion())
            for (split in listOf(true, false)) assertEquals(base, shown.navigateBack(split, true))
            assertNull(shown.openSide().artifact)
            assertNull(shown.openBoard().artifact)
            assertNull(shown.openStage().artifact)
            assertNull(shown.selectMember("worker").artifact)
        }
        val chart = ArtifactTarget.Chart("root", "entry", 1)
        assertEquals(root.openArtifact(chart), root.openStage().openArtifact(chart).screenEnded())
        val fromSide = root.openSide("s1").openArtifact(chart)
        assertEquals(CompanionPane.Artifact(chart), fromSide.resolveCompanion(true, true))
        assertEquals(root.openSide("s1"), fromSide.navigateBack(split = false, live = false))
        assertEquals(root.openSide("s1"), fromSide.closeCompanion())
    }

    @Test fun artifactRoutesSurviveSavedState() {
        for (target in listOf(
            ArtifactTarget.File("root", ArtifactFileSource.Linux("folder/a b.txt")),
            ArtifactTarget.File("root", ArtifactFileSource.Stored("id")),
            ArtifactTarget.Chart("root", "entry", 1),
        )) {
            val shown = root.openArtifact(target)
            val bytes = java.io.ByteArrayOutputStream()
            java.io.ObjectOutputStream(bytes).use { it.writeObject(shown) }
            val restored = java.io.ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() }
            assertEquals(shown, restored)
        }
    }
}
