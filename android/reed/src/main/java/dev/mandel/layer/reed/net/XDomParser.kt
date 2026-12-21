package dev.mandel.layer.reed.net

import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.AuthorProfile
import dev.mandel.layer.reed.model.Counts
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
    val path: String = "",
    val scrollY: Int = 0,
    val profile: AuthorProfile? = null,
)

/**
 * Pure parser for JSON batches emitted by Reed's passive X DOM observer, plus
 * the minimal observer script injected only on `https://x.com`.
 *
 * Supports home timelines, status threads (stopping before "Discover more" recs),
 * and user profiles (bio, counts, follow state), with per-URL signature dedupe.
 */
object XDomParser {
    const val EXTRACTOR_VERSION = 2

    fun parseBatch(raw: String, nowMs: Long = System.currentTimeMillis()): XDomBatch {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return XDomBatch(emptyList(), 0, false)
        val loggedOut = root.optBoolean("loggedOut", false)
        val parseMisses = root.optInt("parseMisses", 0)
        val path = root.optString("path")
        val scrollY = root.optInt("scrollY", 0)
        val profile = root.optJSONObject("profile")?.let { parseProfileJson(it) }
        val arr = root.optJSONArray("posts") ?: return XDomBatch(emptyList(), parseMisses, loggedOut, path, scrollY, profile)

        val out = ArrayList<Post>(arr.length())
        var lastOriginalSortMs: Long? = null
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
            // Anchor repost sortAtMs to the nearest original post above it in DOM order so
            // deep reposts captured during auto-scroll never jump to the top of the feed.
            val sortAtMs = if (repostedBy != null) {
                when {
                    lastOriginalSortMs != null -> (lastOriginalSortMs - 1L).coerceAtLeast(createdMs)
                    scrollY <= 80 -> nowMs
                    else -> createdMs
                }
            } else {
                lastOriginalSortMs = createdMs
                createdMs
            }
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
                    postKey = "x:quote:$qHandle:${qText.hashCode()}",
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
            val counts = o.optJSONObject("counts")?.let { c ->
                val r = c.optInt("r", 0)
                val rp = c.optInt("rp", 0)
                val l = c.optInt("l", 0)
                if (r > 0 || rp > 0 || l > 0) Counts(replies = r, reposts = rp, likes = l) else null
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
                counts = counts,
            )
        }
        return XDomBatch(
            posts = out,
            parseMisses = parseMisses,
            loggedOut = loggedOut,
            path = path,
            scrollY = scrollY,
            profile = profile,
        )
    }

    private fun parseProfileJson(o: JSONObject): AuthorProfile? {
        val handle = o.optString("handle").trim().removePrefix("@")
        if (handle.isBlank()) return null
        return AuthorProfile(
            network = Network.X,
            id = handle.lowercase(),
            handle = handle,
            name = o.optString("name").ifBlank { handle },
            avatarUrl = o.optString("avatarUrl").takeIf { it.startsWith("http") },
            description = o.optString("description").trim(),
            followersCount = parseCompactNumber(o.optString("followers")),
            followsCount = parseCompactNumber(o.optString("following")),
            followersLabel = o.optString("followers").trim().takeIf { it.isNotBlank() },
            followingLabel = o.optString("following").trim().takeIf { it.isNotBlank() },
            followingKnown = o.optBoolean("isFollowing", false),
            followedBy = o.optBoolean("followedBy", false),
        )
    }

    internal fun parseCompactNumber(raw: String): Int {
        val clean = raw.trim().uppercase().replace(",", "")
        if (clean.isEmpty()) return 0
        val mult = when {
            clean.endsWith("M") -> 1_000_000.0
            clean.endsWith("K") -> 1_000.0
            else -> 1.0
        }
        val num = clean.trimEnd('M', 'K').toDoubleOrNull() ?: return 0
        return (num * mult).toInt().coerceAtLeast(0)
    }

    /**
     * Passive observer injected only on `https://x.com` via `WebViewCompat`.
     * Reads only articles and profile headers X has already rendered in the user's
     * own session — zero forged API requests, zero anti-bot bypass, zero automated actions.
     */
    val OBSERVER_JS: String = """
(function() {
  if (window.__reedObserverV${EXTRACTOR_VERSION}) return;
  window.__reedObserverV${EXTRACTOR_VERSION} = true;
  var sentSig = new Map();
  var lastPath = location.pathname || '';
  var lastProfileSig = '';
  var pending = new Map();
  var pendingProfile = null;
  var parseMisses = 0;
  var flushTimer = null;

  function send(payload) {
    try {
      if (window.reed && typeof window.reed.postMessage === 'function') {
        window.reed.postMessage(JSON.stringify(payload));
      }
    } catch (e) {}
  }

  function resetIfNavigated() {
    var cur = location.pathname || '';
    if (cur !== lastPath) {
      lastPath = cur;
      sentSig.clear();
      pending.clear();
      lastProfileSig = '';
      pendingProfile = null;
      parseMisses = 0;
    }
  }

  function flush() {
    flushTimer = null;
    resetIfNavigated();
    var path = location.pathname || '';
    var loggedOut = path.indexOf('/i/flow/') === 0 || path.indexOf('/i/jf/onboarding') === 0 || path.indexOf('/login') === 0 || path.indexOf('/account/access') === 0;
    if (!pending.size && !pendingProfile && !loggedOut && !parseMisses) return;
    var posts = Array.from(pending.values());
    pending.clear();
    var prof = pendingProfile;
    pendingProfile = null;
    send({
      v: ${EXTRACTOR_VERSION},
      path: path,
      scrollY: Math.round(window.scrollY || 0),
      loggedOut: loggedOut,
      parseMisses: parseMisses,
      posts: posts,
      profile: prof
    });
    parseMisses = 0;
  }

  function scheduleFlush() {
    if (!flushTimer) flushTimer = setTimeout(flush, 350);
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

  function parseAriaCount(art, testid) {
    var btn = art.querySelector('[data-testid="' + testid + '"]');
    if (!btn) return 0;
    var label = btn.getAttribute('aria-label') || btn.textContent || '';
    var m = /([\d,.]+)\s*([KM])?/i.exec(label);
    if (!m) return 0;
    var num = parseFloat(m[1].replace(/,/g, ''));
    if (isNaN(num)) return 0;
    var suf = (m[2] || '').toUpperCase();
    if (suf === 'M') num *= 1000000;
    else if (suf === 'K') num *= 1000;
    return Math.round(num);
  }

  function extractProfile() {
    var path = location.pathname || '';
    if (!/^\/[A-Za-z0-9_]{1,30}\/?$/.test(path)) return;
    if (/^\/(home|explore|notifications|messages|search|settings|compose|i)\b/i.test(path)) return;
    var nameEl = document.querySelector('[data-testid="UserName"]');
    if (!nameEl) return;
    var info = parseUserBlock(nameEl);
    var handle = path.replace(/\//g, '') || info.handle;
    var descEl = document.querySelector('[data-testid="UserDescription"]');
    var desc = descEl ? (descEl.innerText || descEl.textContent || '').trim() : '';
    var avatarImg = document.querySelector('a[href$="/photo"] img, [data-testid^="UserAvatar-Container"] img');
    var avatarUrl = avatarImg ? (avatarImg.getAttribute('src') || '') : '';
    var flwLink = document.querySelector('a[href$="/verified_followers"], a[href$="/followers"]');
    var flgLink = document.querySelector('a[href$="/following"]');
    var followers = flwLink ? ((flwLink.textContent || '').trim().split(/\s+/)[0] || '') : '';
    var following = flgLink ? ((flgLink.textContent || '').trim().split(/\s+/)[0] || '') : '';
    var unfollowBtn = document.querySelector('[data-testid$="-unfollow"]');
    var followBtn = document.querySelector('[data-testid$="-follow"]');
    var isFollowing = !!unfollowBtn && !followBtn;
    var followedBy = !!document.querySelector('[data-testid="userFollowIndicator"]');
    var prof = {
      handle: handle,
      name: info.name || handle,
      avatarUrl: avatarUrl,
      description: desc,
      followers: followers,
      following: following,
      isFollowing: isFollowing,
      followedBy: followedBy
    };
    var sig = JSON.stringify(prof);
    if (sig !== lastProfileSig) {
      lastProfileSig = sig;
      pendingProfile = prof;
      scheduleFlush();
    }
  }

  function extractArticle(art) {
    var timeEl = art.querySelector('a[href*="/status/"] time[datetime]');
    if (!timeEl) {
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

    var counts = {
      r: parseAriaCount(art, 'reply'),
      rp: parseAriaCount(art, 'retweet') || parseAriaCount(art, 'unretweet'),
      l: parseAriaCount(art, 'like') || parseAriaCount(art, 'unlike')
    };

    var sig = text.length + '|' + media.length + '|' + (quote ? quote.text.length : 0) + '|' + counts.r + '|' + counts.rp + '|' + counts.l + '|' + repostedBy;
    if (sentSig.get(id) === sig) return;
    sentSig.set(id, sig);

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
      card: card,
      counts: counts
    });
    scheduleFlush();
  }

  function scanPage() {
    resetIfNavigated();
    extractProfile();
    var isStatus = /\/status\/\d+/.test(location.pathname || '');
    var cells = document.querySelectorAll('[data-testid="cellInnerDiv"]');
    if (cells.length) {
      for (var i = 0; i < cells.length; i++) {
        // On status threads, stop before X's "Discover more" recommendations heading.
        if (isStatus && cells[i].querySelector('h2') && !cells[i].querySelector('article[data-testid="tweet"]')) {
          break;
        }
        var art = cells[i].querySelector('article[data-testid="tweet"]');
        if (art) extractArticle(art);
      }
      return;
    }
    var arts = document.querySelectorAll('article[data-testid="tweet"]');
    for (var j = 0; j < arts.length; j++) extractArticle(arts[j]);
  }

  var scanTimer = null;
  function scheduleScan() {
    if (!scanTimer) scanTimer = setTimeout(function() { scanTimer = null; scanPage(); }, 180);
  }

  function boot() {
    if (!document.body) return;
    scanPage();
    var obs = new MutationObserver(scheduleScan);
    obs.observe(document.body, { childList: true, subtree: true });
    window.addEventListener('scroll', scheduleScan, { passive: true });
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
