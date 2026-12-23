(function() {
  if (window.__scrollObserverV4) return;
  window.__scrollObserverV4 = true;
  var sentSig = new Map();
  var lastPath = location.pathname || '';
  var lastProfileSig = '';
  var pending = new Map();
  var pendingProfile = null;
  var parseMisses = 0;
  var flushTimer = null;

  function send(payload) {
    try {
      if (window.layerScrollBridge && typeof window.layerScrollBridge.postMessage === 'function') {
        window.layerScrollBridge.postMessage(JSON.stringify(payload));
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
      v: 4,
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

  function tweetMedia(leg) {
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
    return mediaOut;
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

    var quote = null;
    var qTw = tw.quoted_status_result && unwrapTweet(tw.quoted_status_result.result);
    if (qTw && qTw.legacy) {
      var qAuthor = unwrapUser(qTw.core && qTw.core.user_results);
      if (qAuthor && qAuthor.handle) {
        var qNote = qTw.note_tweet && qTw.note_tweet.note_tweet_results && qTw.note_tweet.note_tweet_results.result && qTw.note_tweet.note_tweet_results.result.text;
        var qText = cleanTweetText(qNote || qTw.legacy.full_text || '', qTw.legacy).text;
        var qId = String(qTw.rest_id || qTw.legacy.id_str || '');
        quote = {
          id: qId,
          createdAt: toIso(qTw.legacy.created_at),
          media: tweetMedia(qTw.legacy),
          avatarUrl: qAuthor.avatarUrl,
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
      parentId: leg.in_reply_to_status_id_str || '',
      rootId: leg.conversation_id_str || '',
      isFollowing: !!author.isFollowing,
      replyTo: leg.in_reply_to_screen_name || '',
      text: parsedText.text,
      links: parsedText.links,
      media: tweetMedia(leg),
      quote: quote,
      card: null,
      counts: counts
    };
  }

  function queueItem(item) {
    if (!item || !item.id) return false;
    // An equal-length DOM excerpt is not equivalent to a full note or a linked reply.
    var sig = JSON.stringify([item.text, item.media, item.quote, item.counts, item.repostedBy,
      item.parentId, item.rootId, item.isFollowing]);
    if (sentSig.get(item.id) === sig) return false;
    sentSig.set(item.id, sig);
    pending.set(item.id, item);
    return true;
  }

  function walkGraphqlEntries(node, isDetail, depth) {
    if (!node || typeof node !== 'object' || depth > 24) return;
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
    // Entry IDs can also be nested inside moduleItems, not just the entries array.
    if (isDetail && /^(discover|related|promoted-|who-to-follow)/i.test(node.entryId || '')) return;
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

  function handleGraphqlJson(url, text, requestedPath) {
    // Late SPA responses belong to the previous route, never the newly visible status.
    if (requestedPath !== location.pathname) return;
    if (/\/status\/\d+/.test(requestedPath) && !/\/(TweetDetail|UserByScreenName)\b/i.test(url)) return;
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
      var url = input instanceof URL ? input.href : (typeof input === 'string' ? input : (input && input.url) || '');
      var requestedPath = location.pathname;
      var p = origFetch.apply(this, arguments);
      if (url && INTERESTING_URL.test(url)) {
        p.then(function(res) {
          if (res && res.ok && typeof res.clone === 'function') {
            res.clone().text().then(function(t) { handleGraphqlJson(url, t, requestedPath); }).catch(function() {});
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
      this.__scrollUrl = url != null ? String(url) : '';
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function() {
      var url = this.__scrollUrl || '';
      var requestedPath = location.pathname;
      if (url && INTERESTING_URL.test(url)) {
        this.addEventListener('load', function() {
          try {
            if (this.status < 200 || this.status >= 300) return;
            var body = this.responseType === 'json' ? JSON.stringify(this.response) : this.responseText;
            if (typeof body === 'string') handleGraphqlJson(url, body, requestedPath);
          } catch (e) {}
        }, { once: true });
      }
      return origSend.apply(this, arguments);
    };
  }
