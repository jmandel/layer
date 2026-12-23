@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.margin

import android.net.Uri
import dev.mandel.layer.leaf.core.Boundary
import dev.mandel.layer.leaf.reader.Reader
import org.json.JSONObject
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.publication.Locator

// Capture before ActionMode closes or the second column reflows. The DOM Range supplies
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
    let earlier = '', node, seen = false;
    while (node = walker.nextNode()) {
        const parent = node.parentElement;
        if (!parent || parent.closest('script,style,noscript,template,rt,[hidden],[aria-hidden=true],aside')) continue;
        if (selected && stop.comparePoint(node,0) >= 0) { seen = true; break; }
        range.selectNodeContents(node);
        if (!range.getClientRects().length || getComputedStyle(parent).visibility !== 'visible') continue;
        if (!selected && Array.from(range.getClientRects()).some(r =>
            r.width > 0 && r.height > 0 && r.right > 0 && r.bottom > 0 && r.left < innerWidth && r.top < innerHeight)) {
            seen = true;
            break;
        }
        if (selected && stop.startContainer === node) {
            earlier += node.data.substring(0,stop.startOffset);
            seen = true;
            break;
        }
        earlier = (earlier + node.data + ' ').slice(-65536);
    }
    return {path: location.pathname, earlier: seen ? earlier.slice(-65536) : '',
        selection: selected ? stop.toString() : ''};
})()
"""

suspend fun Reader.boundary(selected: Locator? = null): Boundary? {
    val nav = navigator ?: return null
    val at = nav.currentLocator.value
    if (pdf != null) return at.locations.position?.let { Boundary(it - 1) }
    val epub = nav as? EpubNavigatorFragment ?: return null
    val links = pub.readingOrder.map { it.url().removeFragment() }
    val href = at.href.removeFragment()
    val unit = links.indexOf(href)
    if (unit < 0 || links.lastIndexOf(href) != unit || selected != null && selected.href != at.href) return null
    val raw = epub.evaluateJavascript(probe)
    if (navigator != nav || at != nav.currentLocator.value) return null
    val data = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
    val path = data.getString("path")
    if (!path.startsWith("/publication/") || Uri.decode(path.removePrefix("/publication/")) != Uri.decode(href.toString()))
        return null
    val quote = data.getString("selection")
    if (quote.trim() != selected?.text?.highlight.orEmpty().trim()) return null
    return Boundary(unit, data.getString("earlier"), quote)
}
