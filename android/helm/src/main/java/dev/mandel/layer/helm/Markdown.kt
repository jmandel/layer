package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import kotlinx.coroutines.delay

/** The Markdown models write: headings, lists, tables, code, emphasis and links. */
sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block
    data class Item(val marker: String, val depth: Int, val text: String) : Block
    data class Code(val text: String, val language: String? = null, val closed: Boolean = true) : Block
    data class Table(val rows: List<List<String>>) : Block
    data object Rule : Block
}

private val ITEM = Regex("^(\\s*)([-*+•]|\\d+[.)])\\s+(.*)$")
private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
private val FENCE = Regex("""^\s*(`{3,}|~{3,})\s*(\S*).*""")
private val TABLE_RULE = Regex("^\\s*\\|?[\\s:|-]*-[\\s:|-]*$")

/** Works on text that's still arriving: an unclosed code block runs to the end. */
fun parseMarkdown(text: String): List<Block> = parseMarkdown(text, null)

internal fun parseMarkdown(text: String, blockLines: MutableList<Int>?): List<Block> {
    val out = ArrayList<Block>()
    val lines = text.lines()
    // Slice fenced content from the source. Joining lines would normalize CRLF and mixed endings.
    val starts by lazy {
        var offset = 0
        IntArray(lines.size) { i ->
            val start = offset
            offset += lines[i].length
            if (text.getOrNull(offset) == '\r') offset++
            if (text.getOrNull(offset) == '\n') offset++
            start
        }
    }
    val para = StringBuilder()
    fun flush() { if (para.isNotBlank()) out += Block.Paragraph(para.toString().trim()); para.clear() }
    var i = 0
    while (i < lines.size) {
        val startLine = i
        val l = lines[i]
        val item = ITEM.find(l)
        val heading = HEADING.find(l)
        val fence = FENCE.matchEntire(l)
        when {
            fence != null -> {
                flush()
                val (marker, language) = fence.destructured
                val first = ++i
                while (i < lines.size) {
                    val line = lines[i].trim()
                    if (line.length >= marker.length && line.all { it == marker.first() }) break
                    i++
                }
                // Omit only the delimiter line breaks. An open fence includes everything so far.
                val code = if (first == i) "" else text.substring(starts[first], starts[i - 1] + lines[i - 1].length)
                out += Block.Code(code, language.ifEmpty { null }, closed = i < lines.size)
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
        // A paragraph starts before it is flushed. Continuations keep the item's original line.
        if (blockLines != null && blockLines.size < out.size + (if (para.isEmpty()) 0 else 1))
            blockLines.add(startLine)
        i++
    }
    flush()
    return out
}

/** Emphasis needs a word right inside its marks and none right outside, so that 2*3*4, snake_case and a footnote's *$5 stay as they are. */
private val INLINE = Regex(
    listOf(
        """`(?<code>[^`]+)`""",
        """\\(?<literal>[!-/:-@\[-`\{-~])""",
        """!?\[(?<label>[^\]]*)]\((?=[^)]*[:/.#])(?<to>(?:[^()\s]|\([^()\s]*\))+)(?:\s+"[^"]*")?\)""",
        """(?<url>https?://[^\s)>]+)""",
        """(?<!\d)(?<s>\*{2,3})(?=\S)(?<stars>.+?)(?<=\S)\k<s>(?!\d)""",
        """(?<!\w)(?<l>_{2,3})(?=\S)(?<lines>.+?)(?<=\S)\k<l>(?!\w)""",
        """(?<![\w*])\*(?<star>[^*\s]|[^*\s][^*]*[^*\s])\*(?![\w*])""",
        """(?<!\w)_(?<line>[^_\s]|[^_\s][^_]*[^_\s])_(?!\w)""",
    ).joinToString("|"),
).toPattern()

internal data class MarkdownColors(val link: Color, val code: Color, val chip: Color)

/** Use the actual paper behind the text, including a Material You question bubble. */
internal fun markdownColors(paper: Color, bubble: Boolean): MarkdownColors {
    val luminance = paper.luminance()
    val dark = luminance < 0.179f
    val blue = if (dark) Color(0xFF9CC6FF) else Color(0xFF1449B5)
    // High-contrast system palettes can change the container tone. Keep as much blue
    // as possible while meeting 4.5:1 against this particular background.
    val link = (0..10).firstNotNullOf { step ->
        val ink = if (step == 0) blue else lerp(blue, if (dark) Color.White else Color.Black, step / 10f)
        val other = ink.luminance()
        ink.takeIf { (maxOf(luminance, other) + 0.05f) / (minOf(luminance, other) + 0.05f) >= 4.5f }
    }
    return if (dark) MarkdownColors(link, Color(0xFFC9D9FF), if (bubble) Color(0xFF20283B) else Color(0xFF293246))
    else MarkdownColors(link, Color(0xFF334979), if (bubble) Color(0xFFF5F7FF) else Color(0xFFE4EBFA))
}

internal val LocalChatFileOpener = androidx.compose.runtime.compositionLocalOf<((String) -> Unit)?> { null }

internal fun inline(text: String, code: Color, link: Color, inLink: Boolean = false, onFileLink: ((String) -> Unit)? = null): AnnotatedString = buildAnnotatedString {
    var at = 0
    val m = INLINE.matcher(text)
    fun part(name: String): String? = m.group(name)
    while (m.find()) {
        append(text.substring(at, m.start()))
        fun linked(label: AnnotatedString, to: String) {
            val style = SpanStyle(color = link, textDecoration = TextDecoration.Underline, fontWeight = FontWeight.Medium)
            val id = parseHelmFileLink(to)
            val annotation = when {
                id != null && onFileLink != null -> LinkAnnotation.Clickable(to, TextLinkStyles(style)) { onFileLink(id) }
                to.startsWith("https://") || to.startsWith("http://") -> LinkAnnotation.Url(to, TextLinkStyles(style))
                else -> null
            }
            if (annotation == null) append(label) else withLink(annotation) { append(label) }
        }
        val to = part("to")
        val url = part("url")
        val bold = part("stars") ?: part("lines")
        val italic = part("star") ?: part("line")
        when {
            part("code") != null -> withStyle(
                SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.94.em, color = if (inLink) link else code),
            ) { append(part("code")) }
            part("literal") != null -> append(part("literal"))
            to != null -> {
                val label = inline(part("label")!!, code, link, inLink = true)
                if (!inLink && label.isNotEmpty()) linked(label, to) else append(label)
            }
            url != null -> {
                val target = url.trimEnd('.', ',', ';', ':', '!', '?')
                if (inLink) append(target) else linked(AnnotatedString(target), target)
                append(url.substring(target.length))
            }
            bold != null -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inline(bold, code, link, inLink, onFileLink)) }
            italic != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(inline(italic, code, link, inLink, onFileLink)) }
        }
        at = m.end()
    }
    append(text.substring(at))
}

private val QUOTE = Regex("(?m)^\\s*(>\\s?)+")
private val TICK = Regex("^\\[[ xX]]\\s+")

/** [text] as it reads without its Markdown, for where only plain text fits: a line in a list, a notification. No blank lines. */
fun plain(text: String): String {
    fun bare(s: String) = inline(s, Color.Unspecified, Color.Unspecified).text
    return parseMarkdown(text.replace(QUOTE, "")).mapNotNull { b ->
        when (b) {
            is Block.Heading -> bare(b.text)
            is Block.Paragraph -> bare(b.text)
            is Block.Item -> bare(b.text.replace(TICK, ""))
            is Block.Code -> if (isVegaLiteLanguage(b.language)) extractVegaSummary(b.text) else b.text
            is Block.Table -> b.rows.joinToString("\n") { r -> r.filter { it.isNotEmpty() }.joinToString(", ") { bare(it) } }
            Block.Rule -> null
        }
    }.flatMap { it.lines() }.filter { it.isNotBlank() }.joinToString("\n") { it.trim() }
}

/** Draw one rounded backdrop per visual line. Keep real text in the paragraph so
 * wrapping, link hit testing and selection all use the same character offsets. */
private fun TextLayoutResult.chips(padding: Float, inset: Float) = buildList {
    for (span in layoutInput.text.spanStyles) {
        if (span.item.fontFamily != FontFamily.Monospace || span.start == span.end) continue
        for (line in getLineForOffset(span.start)..getLineForOffset(span.end - 1)) {
            val start = maxOf(span.start, getLineStart(line))
            val end = minOf(span.end, getLineEnd(line, visibleEnd = true))
            if (start >= end) continue
            // Android's selection path can extend to the next line at a soft wrap.
            // Bound the chip to the glyphs here and keep adjacent punctuation clear.
            val first = getBoundingBox(start)
            val last = getBoundingBox(end - 1)
            val before = if (start == getLineStart(line) || layoutInput.text.getOrNull(start - 1)?.isWhitespace() == true) padding else 0f
            val after = if (end == getLineEnd(line, visibleEnd = true) || layoutInput.text.getOrNull(end)?.isWhitespace() == true) padding else 0f
            val rtl = first.left > last.left
            val left = minOf(first.left, last.left) - if (rtl) after else before
            val right = maxOf(first.right, last.right) + if (rtl) before else after
            add(Rect(left, getLineTop(line) + inset, right, getLineBottom(line) - inset))
        }
    }
}

@Composable
private fun RichText(text: String, colors: MarkdownColors, style: TextStyle, modifier: Modifier = Modifier) {
    val open = LocalChatFileOpener.current
    val content = remember(text, colors, open) {
        val styled = inline(text, colors.code, colors.link, onFileLink = open)
        // Give the chip room by widening existing spaces. Never insert padding into copied text.
        if (styled.spanStyles.none { it.item.fontFamily == FontFamily.Monospace }) styled
        else buildAnnotatedString {
            append(styled)
            val gap = SpanStyle(letterSpacing = 0.16.em)
            for (span in styled.spanStyles) if (span.item.fontFamily == FontFamily.Monospace) {
                if (styled.getOrNull(span.start - 1) == ' ') addStyle(gap, span.start - 1, span.start)
                if (styled.getOrNull(span.end) == ' ') addStyle(gap, span.end, span.end + 1)
            }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        content, style = style, onTextLayout = { layout = it },
        modifier = modifier.drawWithCache {
            val boxes = layout?.chips(3.dp.toPx(), 1.dp.toPx()).orEmpty()
            val radius = CornerRadius(4.dp.toPx())
            onDrawBehind {
                for (box in boxes) drawRoundRect(colors.chip, box.topLeft, box.size, radius)
            }
        },
    )
}

@Composable
fun Markdown(text: String, onCopy: (String) -> Unit, modifier: Modifier = Modifier, bubble: Boolean = false) {
    Markdown(remember(text) { parseMarkdown(text) }, onCopy, modifier, bubble)
}

@Composable
internal fun Markdown(blocks: List<Block>, onCopy: (String) -> Unit, modifier: Modifier = Modifier, bubble: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val paper = if (bubble) scheme.secondaryContainer else scheme.surface
    val colors = remember(paper, bubble) { markdownColors(paper, bubble) }
    val type = MaterialTheme.typography
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((blockIndex, b) in blocks.withIndex()) when (b) {
            is Block.Heading -> RichText(b.text, colors, if (b.level <= 2) type.titleMedium else type.titleSmall, Modifier.padding(top = 4.dp))
            is Block.Paragraph -> RichText(b.text, colors, type.bodyLarge)
            is Block.Item -> Row(Modifier.padding(start = (b.depth * 16).dp)) {
                Text(b.marker, Modifier.widthIn(min = 20.dp), style = type.bodyLarge, color = scheme.onSurfaceVariant)
                RichText(b.text, colors, type.bodyLarge)
            }
            is Block.Code -> if (isVegaLiteLanguage(b.language) && LocalChartHost.current != null) {
                androidx.compose.foundation.text.selection.DisableSelection {
                    VegaChartCard(b.text, blockIndex, closed = b.closed)
                }
            } else CodeBox(b.text, colors = colors) {
                CodeHeader(b.language, colors) { onCopy(b.text) }
            }
            is Block.Table -> Column(Modifier.horizontalScroll(rememberScrollState())) {
                val columns = b.rows.maxOf { it.size }
                val width = List(columns) { c -> (b.rows.maxOf { it.getOrElse(c) { "" }.length } * 8 + 20).coerceIn(56, 220) }
                b.rows.forEachIndexed { i, r ->
                    Row {
                        for (c in 0 until columns) RichText(
                            r.getOrElse(c) { "" }, colors,
                            if (i == 0) type.bodyMedium.copy(fontWeight = FontWeight.Medium) else type.bodyMedium,
                            Modifier.width(width[c].dp).padding(end = 12.dp, top = 6.dp, bottom = 6.dp),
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
private fun CodeHeader(language: String?, colors: MarkdownColors, onCopy: () -> Unit) {
    var copies by remember { mutableIntStateOf(0) }
    val copied = copies > 0
    LaunchedEffect(copies) {
        if (copies > 0) {
            delay(1_500)
            copies = 0
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            language.orEmpty(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.code.copy(alpha = 0.8f),
        )
        val tint = if (copied) colors.link else colors.code
        TextButton(
            onClick = { onCopy(); copies++ },
            modifier = Modifier.heightIn(min = TouchMin).semantics { liveRegion = LiveRegionMode.Polite },
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) {
            Icon(painterResource(if (copied) LayerIcons.Check else LayerIcons.Copy), null, Modifier.size(18.dp), tint)
            Text(if (copied) "Copied" else "Copy", Modifier.padding(start = 8.dp), color = tint)
        }
    }
}

@Composable
internal fun CodeBox(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    colors: MarkdownColors = markdownColors(MaterialTheme.colorScheme.surface, bubble = false),
    header: (@Composable () -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth().clip(TileShape).background(colors.chip)) {
        if (header != null) DisableSelection { header() }
        Text(
            text,
            Modifier.fillMaxWidth()
                .then(if (maxLines == Int.MAX_VALUE) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                .padding(start = 12.dp, end = 12.dp, top = if (header == null) 12.dp else 0.dp, bottom = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = colors.code,
            fontFamily = FontFamily.Monospace, maxLines = maxLines, softWrap = false,
        )
    }
}

/** Keep selected text literal, including indentation and any Markdown inside the quote. */
@Composable
internal fun SideQuestion(text: String, copy: (String) -> Unit, reveal: (() -> Unit)?) {
    val blocks = remember(text) {
        val lines = text.lines()
        buildList<Pair<Boolean, String>> {
            var i = 0
            while (i < lines.size) {
                val quoted = lines[i].startsWith("> ")
                val from = i
                while (i < lines.size && lines[i].startsWith("> ") == quoted) i++
                add(quoted to lines.subList(from, i).joinToString("\n") { if (quoted) it.drop(2) else it })
            }
        }
    }
    val accent = MaterialTheme.colorScheme.primary
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((index, block) in blocks.withIndex()) {
            val (quote, body) = block
            if (quote) {
                val jump = if (index == 0 && reveal != null) Modifier.clickable(onClickLabel = "Show in main", onClick = reveal) else Modifier
                Text(body, jump.fillMaxWidth().background(accent.copy(alpha = .06f)).drawBehind {
                    drawLine(accent, Offset.Zero, Offset(0f, size.height), 5.dp.toPx())
                }.padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (body.isNotBlank()) Markdown(body, copy, bubble = true)
        }
    }
}
