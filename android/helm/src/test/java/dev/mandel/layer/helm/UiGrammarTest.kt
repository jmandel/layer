package dev.mandel.layer.helm

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UiGrammarTest {
    private val root = File("src/main/java/dev/mandel/layer/helm")
    private fun source(name: String) = root.resolve("$name.kt").readText()

    @Test fun destinationsOwnIdentityAndContent() {
        assertTrue(root.resolve("Ui.kt").isFile)
        for (file in root.walkTopDown().filter { it.extension == "kt" }) {
            val code = file.readText()
            assertFalse(file.name, Regex("""SaveableStateProvider\s*\(\s*(?:key\s*=\s*)?"(?:skill|scheduled)-detail"""").containsMatchIn(code))
            assertFalse(file.name, Regex("""\b(?:FilePreview|TextPreview|onTextPreview|BinaryLinuxFile)\b""").containsMatchIn(code))
        }
    }

    @Test fun controlsHaveFixedHomes() {
        for (name in listOf("SkillsUi", "RoutineWorkspaceUi")) {
            assertFalse(name, Regex("""InlineAction\s*\([^)]*(?:destructive\s*=\s*true|"(?:Reset|Delete|Clear)\b)""")
                .containsMatchIn(source(name)))
        }
        assertFalse(source("SideChatUi").any { it in "＋▴▾" })
        val header = source("ChatReviewUi").substringAfter("fun ChatReviewActions(").substringBefore("\n}")
        assertFalse(Regex("chatScratch|chatLinuxFiles|listDirectory|chatCaptures").containsMatchIn(header))
    }

    @Test fun viewingAScreenIsNeverCalledMovingIt() {
        for (file in root.walkTopDown().filter { it.extension == "kt" }) {
            assertFalse(file.name, "Open on phone" in file.readText())
        }
        for (name in listOf("ChatThread", "DeckUi")) {
            val code = source(name)
            assertTrue(name, "MiniatureAction(" in code)
            assertFalse(name, "MoveToPhone(" in code || "handoffToOwner(" in code)
        }
        val action = source("Ui").substringAfter("fun MiniatureAction(").substringBefore("\n}")
        assertTrue("if (suggestHandoff) MoveToPhone(" in action && "TextButton(onOpen" in action && "\"Open screen\"" in action)
    }

    @Test fun homeRowsHaveOneMarkAndNoButtons() {
        for (file in root.walkTopDown().filter { it.extension == "kt" }) {
            assertFalse(file.name, "ChatIndicatorsRow" in file.readText())
        }
        val home = source("Ui").substringAfter("private fun Home(").substringBefore("internal fun <T> SegPill(")
        val row = source("HomeUi").substringAfter("internal fun ChatRow(").substringBefore("\n}")
        assertTrue("HelmRow(" in row && "ChatOptions(" in row && "ChatRow(" in home)
        for (code in listOf(home, source("HomeUi"))) {
            assertFalse(Regex("""\b(?:ChatMenu|Miniature|StatusBadge|SegPill)\(""").containsMatchIn(code))
        }
        assertTrue("PresenceMark(" in source("HelmComponents").substringAfter("internal fun HelmRow(").substringBefore("\n}"))
    }

    @Test fun colorComesFromHelmsThemeAndQuietTextIsNeverFaded() {
        for (file in root.walkTopDown().filter { it.extension == "kt" }) {
            val code = file.readText()
            if (file.name != "HelmTheme.kt") assertFalse(file.name, Regex("""\bLayerTheme\b""").containsMatchIn(code))
            assertFalse(file.name, Regex("""onSurfaceVariant\.copy\(alpha = 0?\.7""").containsMatchIn(code))
        }
    }

    @Test fun chatAndComposerAreTheirOwnFilesAndTakeTheirColorsFromTheTheme() {
        val ui = source("Ui")
        for (name in listOf("Composer", "SendButton", "SendMenu", "AddSheet", "ToolSheet", "ContextRing", "ContextSheet", "ModelSheet")) {
            val declared = Regex("""fun $name\(""")
            assertTrue(name, declared.containsMatchIn(source("Composer")))
            assertFalse(name, declared.containsMatchIn(ui))
        }
        for (name in listOf("ChatPane", "Thought", "ToolRow", "AnswerActions", "Asked", "Rewrite", "AgentMessageCard")) {
            val declared = Regex("""fun $name\(""")
            assertTrue(name, declared.containsMatchIn(source("ChatThread")))
            assertFalse(name, declared.containsMatchIn(ui))
        }
        for (name in listOf("Composer", "ChatThread", "Deliverables", "WorkRuns", "ActivityUi", "ActivityPresentation")) {
            assertFalse(name, "Color(0x" in source(name))
        }
    }

    @Test fun statusIsAMarkNeverACharacterOrASlidingLine() {
        for (name in listOf("ActivityPresentation", "ActivityUi", "WatchUi", "Composer", "ChatThread", "WorkRuns")) {
            assertFalse(name, source(name).any { it in "●○◇◆›⏺" })
        }
        assertFalse("Hairline(" in source("ChatThread"))
        for (file in root.walkTopDown().filter { it.extension == "kt" }) assertFalse(file.name, "ChatActivityStripe" in file.readText())
    }

    /** The spine, reveal and following all scroll to a place in the path, so nothing may be left out of the list. */
    @Test fun theThreadHasOneItemForEachEntry() {
        val code = source("ChatThread")
        assertTrue("itemsIndexed(path, key = { _, e -> e.id }" in code)
        assertTrue(code.indexOf("itemsIndexed(") > code.indexOf("LazyColumn("))
        assertFalse(Regex("""\bitem\(""").containsMatchIn(code.substringAfter("LazyColumn(").substringBefore("itemsIndexed(")))
    }

    @Test fun receiptsAreInsideTheirEntryAndOutsideTheFold() {
        val code = source("ChatThread")
        val item = code.substringAfter("itemsIndexed(path").substringBefore("items(approvals")
        val fold = item.indexOf("if (work == null || opened)")
        val receipts = item.indexOf("receipts[e.id]")
        assertTrue(fold in 0 until receipts && receipts < item.indexOf("deliveries[e.id]"))
        // The indent of the fold itself, so not within its braces.
        fun indent(at: Int) = at - item.lastIndexOf('\n', at)
        assertTrue(indent(fold) == indent(receipts))
        assertTrue(Regex("""LaunchedEffect\(chat\.id, chat\.leaf[^\n]*receipts""").containsMatchIn(code))
    }

    @Test fun theDockIsOneBarWithATrayThatTakesBackOnlyWhileOpen() {
        val dock = source("ActivityUi")
        assertTrue(Regex("""BackHandler\s*[({]""").findAll(dock).count() == 1)
        assertTrue("if (open) BackHandler {" in dock)
        assertFalse("callSegment(" in source("ChatThread"))
        assertFalse("spring(" in dock)
        val gone = Regex("""\b(?:fitActivityPills|ActivityPillBar|OverflowPill|ActivitySheet|PILL_\w+)\b|ActivityDetail\.All\b""")
        everySource { name, code -> assertFalse(name, gone.containsMatchIn(code)) }
    }

    @Test fun aRowTakesASidewaysDragOnlyByItsOwnRule() {
        assertFalse(".draggable(" in source("HomeUi"))
        assertTrue("classifySwipeIntent(" in source("HomeUi").substringAfter("fun PointerInputScope.detectRowSwipes("))
    }

    @Test fun barsHaveNoLineUntilSomethingScrollsUnderThem() {
        val bar = source("HelmComponents").substringAfter("internal fun DetailBar(").substringBefore("\n}")
        assertFalse("HorizontalDivider(" in bar)
        assertTrue("scrolledLine" in bar)
        assertTrue("scrolledLine { state.canScrollBackward }" in source("ChatThread"))
    }

    private fun everySource(check: (String, String) -> Unit) {
        for (file in root.walkTopDown().filter { it.extension == "kt" }) check(file.name, file.readText())
    }

    @Test fun rawColorsAreOnlyWhereTheThemeCantReach() {
        // Code tokens, and what's drawn over someone else's picture.
        val allowed = setOf("Markdown.kt", "Live.kt")
        everySource { name, code -> if (name !in allowed) assertFalse(name, "Color(0x" in code) }
    }

    @Test fun textIsQuietByRoleAndCardsAreHelms() {
        everySource { name, code ->
            if (name != "HelmTheme.kt") assertFalse(name, "LayerTheme(" in code)
            assertFalse(name, Regex("""onSurface.*\.copy\(alpha""").containsMatchIn(code))
            assertFalse(name, Regex("""(?<!\w)Card\(""").containsMatchIn(code))
        }
    }

    @Test fun signsAreDrawnNotTyped() {
        val typed = Regex(""""[^"\n]*[◇◆●○›↓⟋][^"\n]*"""")
        everySource { name, code -> typed.find(code)?.let { fail("$name types ${it.value}") } }
    }

    @Test fun sectionLabelsAreInSentenceCase() {
        val shouted = Regex("""(?:SectionHeader|HelmSectionTitle|Bento|HelmGroup)\(\s*"[A-Z]{2,}[A-Z ·]*"""")
        everySource { name, code -> shouted.find(code)?.let { fail("$name shouts ${it.value}") } }
    }

    @Test fun pageAndScreenSayWhoHasThemTheSameWay() {
        for (name in listOf("web/BrowserUi", "Ui")) {
            assertTrue(name, listOf("ownershipFrame(", "OwnershipLabel(", "OwnershipButton(").all { it in source(name) })
        }
    }

    @Test fun wordsAloneGoInTheCompactComposer() {
        for (name in listOf("CallUi", "SideChatUi")) assertTrue(name, "CompactComposer(" in source(name))
        assertFalse("OutlinedTextField(" in source("CallUi"))
    }

    @Test fun searchStaysInHomesHeader() {
        val home = source("Ui").substringAfter("private fun Home(").substringBefore("internal fun <T> SegPill(")
        assertTrue("remember(tab," in home)
        assertTrue("Search" in source("HomeUi").substringAfter("fun HomeHeader("))
    }

    /** The root decides where Back goes. A pane that always takes it would take it from a deeper one. */
    @Test fun panesTakeBackOnlyForWhatIsTransient() {
        assertFalse("BackHandler(" in source("CallUi"))
        val skill = source("SkillsUi")
        assertFalse("BackHandler" in skill.substringAfter("fun SkillDetailScreen(").substringBefore("private fun SkillEditor("))
        val ui = source("Ui")
        val root = ui.indexOf("BackHandler(active != null)")
        assertTrue(root in 0 until ui.indexOf("motion.other("))
        assertTrue(ui.indexOf("motion.other(") < ui.indexOf("WorkspacePanes("))
        assertTrue("BackHandler(LocalNavigation.current.nav.open == null && " in ui)
    }

    /** What a row opens is a destination, so Back returns to the row. Sheets are for picking something and for a glance. */
    @Test fun sheetsAreOnlyForPickersAndGlances() {
        val allowed = setOf("CallVoiceSheet.kt", "ArtifactViewer.kt", "Composer.kt", "CallUi.kt", "DeckUi.kt", "ActivityUi.kt")
        everySource { name, code -> if (name !in allowed) assertFalse(name, "ModalBottomSheet(" in code) }
        // The dock's only one says why a watch stopped. Watches and the plan are beside the chat.
        assertTrue(Regex("""ModalBottomSheet\(""").findAll(source("ActivityUi")).count() == 1)
        everySource { name, code -> assertFalse(name, Regex("""\b(?:WatchSheet|ChecklistSheet|ActivitySheets)\b""").containsMatchIn(code)) }
    }

    /** With its run beside it, a routine takes two Backs to leave. Only a notification wants that, by routineLink. */
    @Test fun aRunFromAListIsOpenedByItself() {
        val pair = Regex("""ActiveDest\.Routine\([^)]*RoutineDetail\.Trigger""")
        everySource { name, code -> if (name != "Nav.kt") assertFalse(name, pair.containsMatchIn(code)) }
    }

    /** Two of them would register the same saved state twice, and lose the scroll and focus of what stays. */
    @Test fun theWorkspaceIsComposedOnce() {
        assertTrue(Regex("""\bWorkspacePanes\(""").findAll(source("Ui")).count() == 1)
        for (name in listOf("Ui", "WorkspaceUi")) assertFalse(name, "AnimatedContent" in source(name))
        assertTrue(Regex("""SaveableStateProvider\(""").findAll(source("WorkspaceUi")).count() == 1)
    }

    /**
     * Kotlin's FunctionReferenceImpl.equals() ignores captured local variables, so passing ::localFn into a
     * Composable or rememberUpdatedState causes Compose to treat stale closures as unchanged across recompositions.
     */
    @Test fun composablesDoNotPassCapturingFunctionReferences() {
        val classesDir = File("build/tmp/kotlin-classes/debug")
        assertTrue("Expected compiled debug classes at ${classesDir.absolutePath}", classesDir.isDirectory)
        val loader = UiGrammarTest::class.java.classLoader!!
        val composer = androidx.compose.runtime.Composer::class.java
        val offenders = mutableListOf<String>()
        for (file in classesDir.walkTopDown().filter { it.extension == "class" && '$' in it.name }) {
            val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
            if ("kotlin/jvm/internal/FunctionReferenceImpl" !in bytes &&
                "kotlin/jvm/internal/AdaptedFunctionReference" !in bytes) continue
            val className = file.relativeTo(classesDir).path.removeSuffix(".class").replace(File.separatorChar, '.')
            val cls = Class.forName(className, false, loader)
            val captures = cls.declaredFields.map { it.name }.filter { it.startsWith("$") }
            if (captures.isEmpty()) continue
            val outerName = className.substringBefore('$')
            val outer = Class.forName(outerName, false, loader)
            val isComposableFile = outer.declaredMethods.any { m -> composer in m.parameterTypes }
            if (isComposableFile) offenders += "$className captures $captures"
        }
        assertTrue(
            "Capturing ::localFn references in Composables freeze stale state under Compose equals() — use { fn(...) }:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }
}
