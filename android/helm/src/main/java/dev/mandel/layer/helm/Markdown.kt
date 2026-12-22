package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** The Markdown models write: headings, lists, tables, code, emphasis and links. */
sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block
    data class Item(val marker: String, val depth: Int, val text: String) : Block
    data class Code(val text: String) : Block
    data class Table(val rows: List<List<String>>) : Block
    data object Rule : Block
}

private val ITEM = Regex("^(\\s*)([-*+•]|\\d+[.)])\\s+(.*)$")
private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
private val TABLE_RULE = Regex("^\\s*\\|?[\\s:|-]*-[\\s:|-]*$")

/** Works on text that's still arriving: an unclosed code block runs to the end. */
fun parseMarkdown(text: String): List<Block> {
    val out = ArrayList<Block>()
    val lines = text.lines()
    val para = StringBuilder()
    fun flush() { if (para.isNotBlank()) out += Block.Paragraph(para.toString().trim()); para.clear() }
    var i = 0
    while (i < lines.size) {
        val l = lines[i]
        val item = ITEM.find(l)
        val heading = HEADING.find(l)
        when {
            l.trimStart().startsWith("```") -> {
                flush()
                val code = lines.drop(i + 1).takeWhile { !it.trimStart().startsWith("```") }
                out += Block.Code(code.joinToString("\n"))
                i += code.size + 1
            }
            l.isBlank() -> flush()
            heading != null -> { flush(); out += Block.Heading(heading.groupValues[1].length, heading.groupValues[2]) }
            l.trim().matches(Regex("(-{3,}|\\*{3,}|_{3,})")) -> { flush(); out += Block.Rule }
            '|' in l && i + 1 < lines.size && '|' in lines[i + 1] && TABLE_RULE.matches(lines[i + 1]) -> {
                flush()
                val rows = (listOf(l) + lines.drop(i + 2).takeWhile { '|' in it }).map { r -> r.trim().trim('|').split('|').map { it.trim() } }
                out += Block.Table(rows)
                i += rows.size
            }
            item != null -> {
                flush()
                val m = item.groupValues[2]
                out += Block.Item(if (m[0].isDigit()) m else "•", item.groupValues[1].length / 2, item.groupValues[3])
            }
            // A line under a list item belongs to it.
            para.isEmpty() && out.lastOrNull() is Block.Item && l.startsWith("  ") -> {
                val last = out.removeAt(out.lastIndex) as Block.Item
                out += last.copy(text = last.text + " " + l.trim())
            }
            else -> para.append(if (para.isEmpty()) "" else "\n").append(l)
        }
        i++
    }
    flush()
    return out
}

private val INLINE = Regex("`([^`]+)`|\\*\\*(.+?)\\*\\*|\\[([^]]+)]\\((https?://[^)\\s]+)\\)|(?<![\\w*])\\*([^*\\s][^*]*)\\*(?![\\w*])|(https?://[^\\s)>]+)")

fun inline(text: String, code: Color, link: Color): AnnotatedString = buildAnnotatedString {
    var at = 0
    for (m in INLINE.findAll(text)) {
        append(text.substring(at, m.range.first))
        val g = m.groupValues
        val links = TextLinkStyles(SpanStyle(color = link))
        when {
            g[1].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = code)) { append(g[1]) }
            g[2].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inline(g[2], code, link)) }
            g[3].isNotEmpty() -> withLink(LinkAnnotation.Url(g[4], links)) { append(g[3]) }
            g[5].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(g[5]) }
            else -> withLink(LinkAnnotation.Url(g[6], links)) { append(g[6]) }
        }
        at = m.range.last + 1
    }
    append(text.substring(at))
}

@Composable
fun Markdown(text: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val blocks = remember(text) { parseMarkdown(text) }
    @Composable
    fun styled(s: String) = remember(s, scheme) { inline(s, scheme.surfaceContainerHighest, scheme.primary) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (b in blocks) when (b) {
            is Block.Heading -> Text(styled(b.text), style = if (b.level <= 2) type.titleMedium else type.titleSmall, modifier = Modifier.padding(top = 4.dp))
            is Block.Paragraph -> Text(styled(b.text), style = type.bodyLarge)
            is Block.Item -> Row(Modifier.padding(start = (b.depth * 16).dp)) {
                Text(b.marker, Modifier.widthIn(min = 20.dp), style = type.bodyLarge, color = scheme.onSurfaceVariant)
                Text(styled(b.text), style = type.bodyLarge)
            }
            is Block.Code -> CodeBox(b.text)
            is Block.Table -> Column(Modifier.horizontalScroll(rememberScrollState())) {
                val columns = b.rows.maxOf { it.size }
                val width = List(columns) { c -> (b.rows.maxOf { it.getOrElse(c) { "" }.length } * 8 + 20).coerceIn(56, 220) }
                b.rows.forEachIndexed { i, r ->
                    Row {
                        for (c in 0 until columns) Text(
                            styled(r.getOrElse(c) { "" }), Modifier.width(width[c].dp).padding(end = 12.dp, top = 6.dp, bottom = 6.dp),
                            style = type.bodyMedium, fontWeight = if (i == 0) FontWeight.Medium else null,
                        )
                    }
                    if (i == 0) HorizontalDivider(Modifier.width(width.sum().dp), color = scheme.outlineVariant)
                }
            }
            Block.Rule -> HorizontalDivider(color = scheme.outlineVariant)
        }
    }
}

@Composable
fun CodeBox(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) = Text(
    text,
    modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .then(if (maxLines == Int.MAX_VALUE) Modifier.horizontalScroll(rememberScrollState()) else Modifier).padding(12.dp),
    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = maxLines, softWrap = false,
)
