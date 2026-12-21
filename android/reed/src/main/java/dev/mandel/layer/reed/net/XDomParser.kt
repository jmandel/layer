package dev.mandel.layer.reed.net

import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.LinkCard
import dev.mandel.layer.reed.model.MediaItem
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.QuotePost
import dev.mandel.layer.reed.model.Span
import dev.mandel.layer.reed.model.SpanKind
import org.json.JSONObject
import java.time.Instant

data class XDomBatch(
    val posts: List<Post>,
    val parseMisses: Int,
    val loggedOut: Boolean,
)

/**
 * Pure parser for JSON batches emitted by Reed's passive X DOM observer, plus
 * the minimal observer script injected only on `https://x.com`.
 */
object XDomParser {
    const val EXTRACTOR_VERSION = 1

    fun parseBatch(raw: String, nowMs: Long = System.currentTimeMillis()): XDomBatch {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return XDomBatch(emptyList(), 0, false)
        val loggedOut = root.optBoolean("loggedOut", false)
        val parseMisses = root.optInt("parseMisses", 0)
        val arr = root.optJSONArray("posts") ?: return XDomBatch(emptyList(), parseMisses, loggedOut)
        val out = ArrayList<Post>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val handle = o.optString("handle").trim().removePrefix("@")
            if (id.isBlank() || handle.isBlank()) continue
            val url = o.optString("url").ifBlank { "https://x.com/$handle/status/$id" }
            val createdMs = runCatching { Instant.parse(o.optString("createdAt")).toEpochMilli() }.getOrDefault(0L)
            if (createdMs <= 0L) continue
            val repostByName = o.optString("repostedBy").trim().takeIf { it.isNotBlank() }
            val repostedBy = repostByName?.let {
                Author(network = Network.X, id = it, handle = it, name = it)
            }
            val sortAtMs = if (repostedBy != null) nowMs else createdMs
            val author = Author(
                network = Network.X,
                id = handle.lowercase(),
                handle = handle,
                name = o.optString("name").ifBlank { handle },
                avatarUrl = o.optString("avatarUrl").takeIf { it.startsWith("http") },
            )
            val text = o.optString("text")
            val spans = buildList {
                val links = o.optJSONArray("links")
                if (links != null) {
                    for (j in 0 until links.length()) {
                        val l = links.optJSONObject(j) ?: continue
                        val label = l.optString("label")
                        val href = l.optString("href")
                        if (label.isBlank() || href.isBlank()) continue
                        val idx = text.indexOf(label)
                        if (idx >= 0) {
                            val kind = when {
                                label.startsWith("@") -> SpanKind.MENTION
                                label.startsWith("#") -> SpanKind.TAG
                                else -> SpanKind.LINK
                            }
                            add(Span(idx, idx + label.length, kind, href))
                        }
                    }
                }
            }.sortedBy { it.start }
            val media = buildList {
                val imgs = o.optJSONArray("media")
                if (imgs != null) {
                    for (j in 0 until imgs.length()) {
                        val m = imgs.optJSONObject(j) ?: continue
                        val src = m.optString("url")
                        if (!src.startsWith("http")) continue
                        add(
                            MediaItem(
                                url = src,
                                thumbUrl = src,
                                alt = m.optString("alt").takeIf { it.isNotBlank() && it != "Image" },
                                isVideo = m.optBoolean("isVideo", false),
                            ),
                        )
                    }
                }
            }
            val quote = o.optJSONObject("quote")?.let { q ->
                val qHandle = q.optString("handle").trim().removePrefix("@")
                val qText = q.optString("text").trim()
                if (qHandle.isBlank() && qText.isBlank()) null
                else QuotePost(
                    postKey = "x:quote:${qHandle}:${qText.hashCode()}",
                    author = Author(
                        network = Network.X,
                        id = qHandle.lowercase(),
                        handle = qHandle,
                        name = q.optString("name").ifBlank { qHandle },
                    ),
                    text = qText,
                    url = q.optString("url"),
                )
            }
            val card = o.optJSONObject("card")?.let { c ->
                val cUrl = c.optString("url")
                val cTitle = c.optString("title")
                if (cUrl.isBlank() && cTitle.isBlank()) null
                else LinkCard(
                    url = cUrl.ifBlank { url },
                    title = cTitle.ifBlank { cUrl },
                    description = c.optString("description"),
                    thumbUrl = c.optString("thumbUrl").takeIf { it.startsWith("http") },
                )
            }
            out += Post(
                postKey = "x:$id",
                network = Network.X,
                nativeId = id,
                url = url,
                author = author,
                text = text,
                spans = spans,
                createdAtMs = createdMs,
                sortAtMs = sortAtMs,
                repostedBy = repostedBy,
                replyToHandle = o.optString("replyTo").trim().removePrefix("@").takeIf { it.isNotBlank() },
                media = media,
                quote = quote,
                card = card,
            )
        }
        return XDomBatch(posts = out, parseMisses = parseMisses, loggedOut = loggedOut)
    }

    /**
     * Passive observer injected only on `https://x.com` via `WebViewCompat`.
     * Reads only articles X has already rendered in the user's own session — zero
     * forged API requests, zero anti-bot bypass, zero automated actions.
     */
    val OBSERVER_JS: String = """
(function() {
  if (window.__reedObserverV${EXTRACTOR_VERSION}) return;
  window.__reedObserverV${EXTRACTOR_VERSION} = true;
  var pending = new Map();
  var parseMisses = 0;
  var flushTimer = null;

  function send(payload) {
    try {
      if (window.reed && typeof window.reed.postMessage === 'function') {
        window.reed.postMessage(JSON.stringify(payload));
      }
    } catch (e) {}
  }

  function flush() {
    flushTimer = null;
    var path = location.pathname || '';
    var loggedOut = path.indexOf('/i/flow/') === 0 || path.indexOf('/i/jf/onboarding') === 0 || path.indexOf('/login') === 0 || path.indexOf('/account/access') === 0;
    if (!pending.size && !loggedOut && !parseMisses) return;
    var posts = Array.from(pending.values());
    pending.clear();
    send({ v: ${EXTRACTOR_VERSION}, loggedOut: loggedOut, parseMisses: parseMisses, posts: posts });
    parseMisses = 0;
  }

  function scheduleFlush() {
    if (!flushTimer) flushTimer = setTimeout(flush, 300);
  }

  function parseUserBlock(el) {
    if (!el) return { name: '', handle: '' };
    var spans = el.querySelectorAll('span');
    var name = '';
    var handle = '';
    for (var i = 0; i < spans.length; i++) {
      var t = (spans[i].textContent || '').trim();
      if (!t || t === '·') continue;
      if (t.charAt(0) === '@' && t.length > 1 && t.indexOf(' ') < 0) {
        if (!handle) handle = t.slice(1);
      } else if (!name && !spans[i].querySelector('span')) {
        name = t;
      }
    }
    return { name: name || handle, handle: handle };
  }

  function extractArticle(art) {
    var timeEl = art.querySelector('a[href*="/status/"] time[datetime]');
    if (!timeEl) {
      // Skip promoted/ad cards silently; count unexpected missing timestamps as drift misses.
      var txt = (art.textContent || '');
      var isAd = art.querySelector('[data-testid="placementTracking"]') || /\b(Promoted|Ad)\b/.test(txt.slice(-80));
      if (!isAd) {
        parseMisses++;
        scheduleFlush();
      }
      return;
    }
    var statusLink = timeEl.closest('a[href*="/status/"]');
    var href = statusLink ? (statusLink.getAttribute('href') || '') : '';
    var m = /\/([^\/]+)\/status\/(\d+)/.exec(href);
    if (!m) { parseMisses++; scheduleFlush(); return; }
    var handleFromUrl = m[1];
    var id = m[2];
    var createdAt = timeEl.getAttribute('datetime') || '';
    var userInfo = parseUserBlock(art.querySelector('[data-testid="User-Name"]'));
    // Always trust the canonical status URL handle over display-name text (prevents @handle spoofing).
    var handle = handleFromUrl || userInfo.handle;
    var avatarImg = art.querySelector('[data-testid="Tweet-User-Avatar"] img');
    var avatarUrl = avatarImg ? (avatarImg.getAttribute('src') || '') : '';

    var socialCtx = art.querySelector('[data-testid="socialContext"]');
    var repostedBy = '';
    if (socialCtx) {
      var st = (socialCtx.textContent || '').trim();
      if (/repost|retweet/i.test(st)) {
        repostedBy = st.replace(/\s*(reposted|retweeted).*$/i, '').trim();
      }
    }

    var textEl = art.querySelector('[data-testid="tweetText"]');
    var text = textEl ? (textEl.innerText || textEl.textContent || '').trim() : '';
    var links = [];
    if (textEl) {
      var anchors = textEl.querySelectorAll('a[href]');
      for (var i = 0; i < anchors.length; i++) {
        var a = anchors[i];
        var lHref = a.getAttribute('href') || '';
        if (lHref.charAt(0) === '/') lHref = 'https://x.com' + lHref;
        links.push({ label: (a.textContent || '').trim(), href: lHref });
      }
    }

    var media = [];
    var photos = art.querySelectorAll('[data-testid="tweetPhoto"] img');
    for (var p = 0; p < photos.length; p++) {
      var src = photos[p].getAttribute('src') || '';
      if (src.indexOf('http') === 0) {
        media.push({ url: src, alt: photos[p].getAttribute('alt') || '', isVideo: false });
      }
    }
    if (!media.length) {
      var video = art.querySelector('[data-testid="videoPlayer"] video, [data-testid="previewInterstitial"] img');
      if (video) {
        var poster = video.getAttribute('poster') || video.getAttribute('src') || '';
        if (poster.indexOf('http') === 0) media.push({ url: poster, alt: 'Video', isVideo: true });
      }
    }

    var quote = null;
    var quoteBox = art.querySelector('div[role="link"] [data-testid="User-Name"]');
    if (quoteBox) {
      var qContainer = quoteBox.closest('div[role="link"]');
      if (qContainer) {
        var qUser = parseUserBlock(quoteBox);
        var qTextEl = qContainer.querySelector('[data-testid="tweetText"]');
        quote = {
          name: qUser.name,
          handle: qUser.handle,
          text: qTextEl ? (qTextEl.innerText || qTextEl.textContent || '').trim() : '',
          url: ''
        };
      }
    }

    var card = null;
    var cardEl = art.querySelector('[data-testid="card.wrapper"]');
    if (cardEl) {
      var cardA = cardEl.querySelector('a[href]');
      var cardImg = cardEl.querySelector('img');
      card = {
        url: cardA ? (cardA.getAttribute('href') || '') : '',
        title: (cardEl.innerText || '').trim().split('\n').slice(0, 2).join(' · '),
        description: '',
        thumbUrl: cardImg ? (cardImg.getAttribute('src') || '') : ''
      };
    }

    pending.set(id, {
      id: id,
      url: 'https://x.com/' + handle + '/status/' + id,
      createdAt: createdAt,
      name: userInfo.name || handle,
      handle: handle,
      avatarUrl: avatarUrl,
      repostedBy: repostedBy,
      text: text,
      links: links,
      media: media,
      quote: quote,
      card: card
    });
    scheduleFlush();
  }

  function scan(root) {
    if (!root || !root.querySelectorAll) return;
    if (root.matches && root.matches('article[data-testid="tweet"]')) extractArticle(root);
    var arts = root.querySelectorAll('article[data-testid="tweet"]');
    for (var i = 0; i < arts.length; i++) extractArticle(arts[i]);
  }

  function boot() {
    if (!document.body) return;
    scan(document.body);
    var obs = new MutationObserver(function(muts) {
      for (var i = 0; i < muts.length; i++) {
        var added = muts[i].addedNodes;
        for (var j = 0; j < added.length; j++) {
          if (added[j].nodeType === 1) scan(added[j]);
        }
      }
    });
    obs.observe(document.body, { childList: true, subtree: true });
    scheduleFlush();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot, { once: true });
  } else {
    boot();
  }
})();
""".trimIndent()
}
