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
        // Only trust the quoted post's own timestamp/permalink, never a link in its body.
        var qTime = qContainer.querySelector('time[datetime]');
        var qAnchor = qTime && qTime.closest('a[href*="/status/"]');
        var qHref = (qAnchor && qContainer.contains(qAnchor) && qAnchor.getAttribute('href')) ||
          qContainer.getAttribute('href') || '';
        if (/^\/[^/]/.test(qHref)) qHref = 'https://x.com' + qHref;
        quote = {
          createdAt: qTime ? qTime.getAttribute('datetime') : '',
          name: qUser.name,
          handle: qUser.handle,
          text: qTextEl ? (qTextEl.innerText || qTextEl.textContent || '').trim() : '',
          url: qHref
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
        var art = cells[i].querySelector('article[data-testid="tweet"]');
        if (isStatus && !art) {
          var heading = cells[i].querySelector('h2, [role="heading"]');
          if (heading && /^(discover more|more tweets|more from|related|you might like)\b/i.test(
              (heading.textContent || '').trim())) break;
        }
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
