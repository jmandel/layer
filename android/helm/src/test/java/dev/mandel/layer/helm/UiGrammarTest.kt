package dev.mandel.layer.helm

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
}
