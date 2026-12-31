@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.margin

import android.net.Uri
import dev.mandel.layer.leaf.core.Boundary
import dev.mandel.layer.leaf.reader.Reader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.publication.Locator

// Capture before ActionMode closes. The DOM Range supplies
// both endpoints even for a name repeated several times in the same paragraph.
private const val probe = """
(function () {
    const s = window.getSelection(), range = document.createRange(), body = document.body;
    if (!body || !s || location.origin !== 'https://readium') return null;
    const selected = !s.isCollapsed && s.rangeCount === 1;
    let stop;
    if (selected) {
        stop = s.getRangeAt(0);
        if (!body.contains(stop.commonAncestorContainer)) return null;
    }
    const walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT);
    const block = 'p,li,pre,blockquote,figcaption,td,dd,dt,[role=paragraph]';
    const paragraph = selected && stop.startContainer.parentElement?.closest(block);
    const visible = r => r.width > 0 && r.height > 0 && r.right > 0 && r.bottom > 0 &&
        r.left < innerWidth && r.top < innerHeight;
    let earlier = '', nearby = '', chapter = '', heading, node, seen = false;
    while (node = walker.nextNode()) {
        if (selected && stop.comparePoint(node, 0) >= 0) { seen = true; break; }
        const parent = node.parentElement;
        if (!parent || parent.closest('script,style,noscript,template,rt,[hidden],[aria-hidden=true],aside,nav,.toc,.footnote,.footnotes,.endnote,.endnotes,' +
            '[role=doc-toc],[role=doc-footnote],[role=doc-endnote],[role=doc-noteref],' +
            '[epub\\:type~=footnote],[epub\\:type~=endnote],[epub\\:type~=noteref],[epub\\:type~=toc]')) continue;
        const title = parent.closest('h1,h2,h3,h4,h5,h6,[role=heading]');
        const same = paragraph && parent.closest(block) === paragraph;
        if (selected && !title && !same) continue;
        range.selectNodeContents(node);
        if (selected && stop.startContainer === node) range.setEnd(node, stop.startOffset);
        const rects = Array.from(range.getClientRects());
        if (!rects.length || getComputedStyle(parent).visibility !== 'visible') continue;
        if (!selected && rects.some(visible)) { seen = true; break; }
        const text = range.toString();
        if (title) {
            if (heading !== title) { heading = title; chapter = ''; }
            chapter = (chapter + text).slice(0, 160);
        }
        if (!selected) earlier = (earlier + text + ' ').slice(-65536);
        // Reject nodes spanning a page edge rather than guessing where the line broke.
        if (same && !title && !parent.closest('a,sup')) {
            nearby = rects.every(visible) ? (nearby + text).slice(-240) : '';
        }
        if (selected && stop.startContainer === node) { seen = true; break; }
    }
    return {path: location.pathname, earlier: seen ? earlier : '',
        chapter: seen ? chapter.trim() : '', nearby: seen ? nearby : '',
        selection: selected ? stop.toString() : ''};
})()
"""

suspend fun Reader.boundary(selected: Locator? = null): Boundary? {
    val nav = navigator ?: return null
    val at = nav.currentLocator.value
    if (pdf != null) return at.locations.position?.let { Boundary(it - 1) }
    val epub = nav as? EpubNavigatorFragment ?: return null
    if (selected != null && selected.href != at.href) return null
    val raw = epub.evaluateJavascript(probe) ?: return null
    val result = withContext(Dispatchers.Default) {
        val href = at.href.removeFragment()
        val links = pub.readingOrder.map { it.url().removeFragment() }
        val unit = links.indexOf(href)
        if (unit < 0 || links.lastIndexOf(href) != unit) return@withContext null
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return@withContext null
        val path = data.getString("path")
        if (!path.startsWith("/publication/") || Uri.decode(path.removePrefix("/publication/")) != Uri.decode(href.toString()))
            return@withContext null
        val quote = data.getString("selection")
        if (quote.trim() != selected?.text?.highlight.orEmpty().trim()) return@withContext null
        val chapter = data.getString("chapter").ifBlank { at.title.orEmpty() }
        Boundary(unit, data.getString("earlier"), quote, chapter, data.getString("nearby"))
    }
    return result.takeIf { navigator === nav && at == nav.currentLocator.value }
}
