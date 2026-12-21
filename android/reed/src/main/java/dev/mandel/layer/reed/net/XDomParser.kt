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
 * Pure parser for JSON batches emitted by Reed's passive X observer, plus
 * the origin-scoped observer script injected only on `https://x.com`.
 *
 * Captures X's own authenticated first-party GraphQL responses (`HomeTimeline`,
 * `HomeLatestTimeline`, `TweetDetail`, `UserTweets`, `UserByScreenName`) via
 * read-only `fetch`/`XHR` response cloning — delivering 25-40 full tweets in
 * one ~300ms burst — with the passive DOM `MutationObserver` as a fallback.
 * Zero forged requests, zero anti-bot bypass, zero automated actions.
 */
object XDomParser {
    const val EXTRACTOR_VERSION = 3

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
            val createdMs = parseTimestampMs(o.optString("createdAt"))
            if (createdMs <= 0L) continue
            val explicitSortMs = parseTimestampMs(o.optString("sortAt"))
            val repostByName = o.optString("repostedBy").trim().takeIf { it.isNotBlank() }
            val repostedBy = repostByName?.let {
                Author(network = Network.X, id = it, handle = it, name = it)
            }
            // Prefer exact retweet timestamp from GraphQL when available; otherwise anchor
            // DOM-only reposts to the nearest original post above them in DOM order.
            val sortAtMs = if (repostedBy != null) {
                when {
                    explicitSortMs > 0L -> explicitSortMs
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
                        val aspect = if (m.has("aspect")) m.optDouble("aspect", 0.0).toFloat().takeIf { it > 0.1f } else null
                        add(
                            MediaItem(
                                url = src,
                                thumbUrl = src,
                                alt = m.optString("alt").takeIf { it.isNotBlank() && it != "Image" },
                                aspect = aspect,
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

    private fun parseTimestampMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { if (it > 1_000_000_000_000L) return it }
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
    }

    private fun parseProfileJson(o: JSONObject): AuthorProfile? {
        val handle = o.optString("handle").trim().removePrefix("@")
        if (handle.isBlank()) return null
        val followersInt = o.optInt("followersCount", -1)
        val followingInt = o.optInt("followingCount", -1)
        val followersStr = o.optString("followers").trim()
        val followingStr = o.optString("following").trim()
        return AuthorProfile(
            network = Network.X,
            id = handle.lowercase(),
            handle = handle,
            name = o.optString("name").ifBlank { handle },
            avatarUrl = o.optString("avatarUrl").takeIf { it.startsWith("http") },
            description = o.optString("description").trim(),
            followersCount = if (followersInt >= 0) followersInt else parseCompactNumber(followersStr),
            followsCount = if (followingInt >= 0) followingInt else parseCompactNumber(followingStr),
            postsCount = o.optInt("postsCount", 0),
            followersLabel = followersStr.takeIf { it.isNotBlank() },
            followingLabel = followingStr.takeIf { it.isNotBlank() },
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
     * Passive observer injected at document-start strictly on `https://x.com` via `WebViewCompat`.
     * 1. Passively clones read-only GraphQL timeline/thread/profile JSON responses that X's own
     *    web app fetches (zero forged requests, zero header/token manipulation).
     * 2. Keeps the DOM `MutationObserver` + passive scroll listener as a seamless fallback.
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

  function flushNow() {
    if (flushTimer) { clearTimeout(flushTimer); flushTimer = null; }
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
    if (!flushTimer) flushTimer = setTimeout(flushNow, 220);
  }

  // ---- 1. Passive read-only GraphQL response observer ----

  var INTERESTING_URL = /\/graphql\/[^\/]+\/(HomeTimeline|HomeLatestTimeline|TweetDetail|UserTweets|UserTweetsAndReplies|UserByScreenName)\b/i;

  function unwrapTweet(raw) {
    if (!raw || typeof raw !== 'object') return null;
    if (raw.__typename === 'TweetWithVisibilityResults' && raw.tweet) return raw.tweet;
    if (raw.legacy && (raw.rest_id || raw.legacy.id_str)) return raw;
    return null;
  }

  function unwrapUser(u) {
    if (!u || typeof u !== 'object') return null;
    if (u.result) u = u.result;
    if (!u || typeof u !== 'object') return null;
    var leg = u.legacy || {};
    var core = u.core || {};
    var handle = core.screen_name || leg.screen_name || '';
    var name = core.name || leg.name || handle;
    var avatar = (u.avatar && u.avatar.image_url) || leg.profile_image_url_https || '';
    return {
      handle: handle,
      name: name,
      avatarUrl: avatar,
      description: leg.description || '',
      followersCount: typeof leg.followers_count === 'number' ? leg.followers_count : -1,
      followingCount: typeof leg.friends_count === 'number' ? leg.friends_count : -1,
      postsCount: typeof leg.statuses_count === 'number' ? leg.statuses_count : 0,
      isFollowing: !!(leg.following || (u.relationship_perspectives && u.relationship_perspectives.following)),
      followedBy: !!(leg.followed_by || (u.relationship_perspectives && u.relationship_perspectives.followed_by))
    };
  }

  function toIso(tsStr) {
    if (!tsStr) return '';
    var ms = Date.parse(tsStr);
    return isNaN(ms) ? '' : new Date(ms).toISOString();
  }

  function cleanTweetText(rawText, leg) {
    var text = (rawText || '').replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>');
    var links = [];
    var urls = (leg && leg.entities && leg.entities.urls) || [];
    for (var i = 0; i < urls.length; i++) {
      var u = urls[i];
      if (!u || !u.url) continue;
      var disp = u.display_url || u.expanded_url || u.url;
      var exp = u.expanded_url || u.url;
      if (text.indexOf(u.url) >= 0) {
        text = text.split(u.url).join(disp);
        links.push({ label: disp, href: exp });
      }
    }
    var media = (leg && leg.extended_entities && leg.extended_entities.media) || (leg && leg.entities && leg.entities.media) || [];
    for (var m = 0; m < media.length; m++) {
      if (media[m] && media[m].url) text = text.split(media[m].url).join('');
    }
    var mentions = (leg && leg.entities && leg.entities.user_mentions) || [];
    for (var k = 0; k < mentions.length; k++) {
      var sn = mentions[k] && mentions[k].screen_name;
      if (sn) links.push({ label: '@' + sn, href: 'https://x.com/' + sn });
    }
    var tags = (leg && leg.entities && leg.entities.hashtags) || [];
    for (var h = 0; h < tags.length; h++) {
      var tg = tags[h] && tags[h].text;
      if (tg) links.push({ label: '#' + tg, href: 'https://x.com/hashtag/' + tg });
    }
    return { text: text.trim(), links: links };
  }

  function tweetObjToItem(outerRaw) {
    var outer = unwrapTweet(outerRaw);
    if (!outer || !outer.legacy) return null;
    var outerUser = unwrapUser(outer.core && outer.core.user_results);
    var rtInner = outer.legacy.retweeted_status_result && unwrapTweet(outer.legacy.retweeted_status_result.result);
    var repostedBy = '';
    var sortAt = '';
    var tw = outer;
    if (rtInner && rtInner.legacy) {
      repostedBy = (outerUser && (outerUser.name || outerUser.handle)) || '';
      sortAt = toIso(outer.legacy.created_at);
      tw = rtInner;
    }
    var leg = tw.legacy;
    var id = String(tw.rest_id || leg.id_str || '');
    var author = unwrapUser(tw.core && tw.core.user_results);
    if (!id || !author || !author.handle) return null;
    var createdAt = toIso(leg.created_at);
    if (!createdAt) return null;

    var noteText = tw.note_tweet && tw.note_tweet.note_tweet_results && tw.note_tweet.note_tweet_results.result && tw.note_tweet.note_tweet_results.result.text;
    var parsedText = cleanTweetText(noteText || leg.full_text || '', leg);

    var mediaOut = [];
    var rawMedia = (leg.extended_entities && leg.extended_entities.media) || (leg.entities && leg.entities.media) || [];
    for (var i = 0; i < rawMedia.length; i++) {
      var m = rawMedia[i];
      if (!m || !m.media_url_https) continue;
      var oi = m.original_info || {};
      var aspect = (oi.width > 0 && oi.height > 0) ? (oi.width / oi.height) : 0;
      var isVid = m.type === 'video' || m.type === 'animated_gif';
      mediaOut.push({
        url: m.media_url_https,
        alt: m.ext_alt_text || (isVid ? 'Video' : ''),
        aspect: aspect,
        isVideo: isVid
      });
    }

    var quote = null;
    var qTw = tw.quoted_status_result && unwrapTweet(tw.quoted_status_result.result);
    if (qTw && qTw.legacy) {
      var qAuthor = unwrapUser(qTw.core && qTw.core.user_results);
      if (qAuthor && qAuthor.handle) {
        var qNote = qTw.note_tweet && qTw.note_tweet.note_tweet_results && qTw.note_tweet.note_tweet_results.result && qTw.note_tweet.note_tweet_results.result.text;
        var qText = cleanTweetText(qNote || qTw.legacy.full_text || '', qTw.legacy).text;
        var qId = String(qTw.rest_id || qTw.legacy.id_str || '');
        quote = {
          name: qAuthor.name,
          handle: qAuthor.handle,
          text: qText,
          url: qId ? ('https://x.com/' + qAuthor.handle + '/status/' + qId) : ''
        };
      }
    }

    var counts = {
      r: leg.reply_count || 0,
      rp: (leg.retweet_count || 0) + (leg.quote_count || 0),
      l: leg.favorite_count || 0
    };

    return {
      id: id,
      url: 'https://x.com/' + author.handle + '/status/' + id,
      createdAt: createdAt,
      sortAt: sortAt,
      name: author.name || author.handle,
      handle: author.handle,
      avatarUrl: author.avatarUrl || '',
      repostedBy: repostedBy,
      replyTo: leg.in_reply_to_screen_name || '',
      text: parsedText.text,
      links: parsedText.links,
      media: mediaOut,
      quote: quote,
      card: null,
      counts: counts
    };
  }

  function queueItem(item) {
    if (!item || !item.id) return false;
    var sig = item.text.length + '|' + item.media.length + '|' + (item.quote ? item.quote.text.length : 0) + '|' + item.counts.r + '|' + item.counts.rp + '|' + item.counts.l + '|' + item.repostedBy;
    if (sentSig.get(item.id) === sig) return false;
    sentSig.set(item.id, sig);
    pending.set(item.id, item);
    return true;
  }

  function walkGraphqlEntries(node, isDetail, depth) {
    if (!node || typeof node !== 'object' || depth > 14) return;
    if (Array.isArray(node)) {
      for (var i = 0; i < node.length; i++) {
        var el = node[i];
        // Skip promoted ads and "Discover more" recommendation modules on status threads.
        if (el && typeof el === 'object') {
          var eid = typeof el.entryId === 'string' ? el.entryId : '';
          if (eid.indexOf('promoted-') === 0 || eid.indexOf('who-to-follow') === 0) continue;
          if (isDetail && (eid.indexOf('discover') >= 0 || eid.indexOf('related') >= 0)) break;
        }
        walkGraphqlEntries(el, isDetail, depth + 1);
      }
      return;
    }
    if (node.promotedMetadata) return;
    if (node.tweet_results && node.tweet_results.result) {
      var item = tweetObjToItem(node.tweet_results.result);
      if (item) queueItem(item);
      return;
    }
    var keys = Object.keys(node);
    for (var k = 0; k < keys.length; k++) {
      var key = keys[k];
      if (key === 'quoted_status_result' || key === 'retweeted_status_result' || key === 'user_results') continue;
      walkGraphqlEntries(node[key], isDetail, depth + 1);
    }
  }

  function handleGraphqlJson(url, text) {
    if (!text || text.charAt(0) !== '{') return;
    try {
      var json = JSON.parse(text);
      resetIfNavigated();
      if (/UserByScreenName/i.test(url)) {
        var u = json && json.data && json.data.user && unwrapUser(json.data.user.result);
        if (u && u.handle) {
          var sig = JSON.stringify(u);
          if (sig !== lastProfileSig) {
            lastProfileSig = sig;
            pendingProfile = u;
          }
        }
      } else {
        var isDetail = /TweetDetail/i.test(url);
        walkGraphqlEntries(json.data || json, isDetail, 0);
      }
      if (pending.size || pendingProfile) flushNow();
    } catch (e) {}
  }

  // Wrap fetch (read-only response.clone) before X's bundle initializes.
  if (typeof window.fetch === 'function') {
    var origFetch = window.fetch;
    window.fetch = function(input, init) {
      var url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
      var p = origFetch.apply(this, arguments);
      if (url && INTERESTING_URL.test(url)) {
        p.then(function(res) {
          if (res && res.ok && typeof res.clone === 'function') {
            res.clone().text().then(function(t) { handleGraphqlJson(url, t); }).catch(function() {});
          }
        }).catch(function() {});
      }
      return p;
    };
  }

  // Wrap XMLHttpRequest (read-only load listener) for any XHR-based GraphQL calls.
  if (typeof XMLHttpRequest === 'function') {
    var origOpen = XMLHttpRequest.prototype.open;
    var origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function(method, url) {
      this.__reedUrl = typeof url === 'string' ? url : '';
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function() {
      var url = this.__reedUrl || '';
      if (url && INTERESTING_URL.test(url)) {
        this.addEventListener('load', function() {
          try {
            if (this.status >= 200 && this.status < 300 && typeof this.responseText === 'string') {
              handleGraphqlJson(url, this.responseText);
            }
          } catch (e) {}
        });
      }
      return origSend.apply(this, arguments);
    };
  }

  // ---- 2. Passive DOM observer fallback ----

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
    if (sentSig.has(id)) return;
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

    if (queueItem({
      id: id,
      url: 'https://x.com/' + handle + '/status/' + id,
      createdAt: createdAt,
      sortAt: '',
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
    })) {
      scheduleFlush();
    }
  }

  function scanPage() {
    resetIfNavigated();
    extractProfile();
    var isStatus = /\/status\/\d+/.test(location.pathname || '');
    var cells = document.querySelectorAll('[data-testid="cellInnerDiv"]');
    if (cells.length) {
      for (var i = 0; i < cells.length; i++) {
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
