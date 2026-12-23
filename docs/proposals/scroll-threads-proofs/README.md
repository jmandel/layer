# Scroll thread reading on Fold

These are unedited screenshots from the signed x86_64 release built at `9587712f3c`. The installed APK matched the build by SHA-256. The emulator used a temporary profile and a synthetic SQLite cache with a local poster. I seeded the cache through the debug package before installing the release over it. The release has no fixture entry point. No account sign-in or live social network session was used.

| Screen | Feed | Thread | Article | Mid-thread | Earlier | Tree | Collapsed | Continue | Drill | Back |
|---|---|---|---|---|---|---|---|---|---|---|
| 360 dp light | [feed](cover-light-feed.png) | [thread](cover-light-thread.png) | [article](cover-light-article.png) | [mid](cover-light-mid.png) | [earlier](cover-light-earlier.png) | [tree](cover-light-tree.png) | [collapsed](cover-light-collapsed.png) | [continue](cover-light-continue.png) | [drill](cover-light-drill.png) | [back](cover-light-back.png) |
| 360 dp dark | [feed](cover-dark-feed.png) | [thread](cover-dark-thread.png) | [article](cover-dark-article.png) | [mid](cover-dark-mid.png) | [earlier](cover-dark-earlier.png) | [tree](cover-dark-tree.png) | [collapsed](cover-dark-collapsed.png) | [continue](cover-dark-continue.png) | [drill](cover-dark-drill.png) | [back](cover-dark-back.png) |
| 673 dp light | [feed](unfolded-light-feed.png) | [thread](unfolded-light-thread.png) | [article](unfolded-light-article.png) | [mid](unfolded-light-mid.png) | [earlier](unfolded-light-earlier.png) | [tree](unfolded-light-tree.png) | [collapsed](unfolded-light-collapsed.png) | [continue](unfolded-light-continue.png) | [drill](unfolded-light-drill.png) | [back](unfolded-light-back.png) |
| 673 dp dark | [feed](unfolded-dark-feed.png) | [thread](unfolded-dark-thread.png) | [article](unfolded-dark-article.png) | [mid](unfolded-dark-mid.png) | [earlier](unfolded-dark-earlier.png) | [tree](unfolded-dark-tree.png) | [collapsed](unfolded-dark-collapsed.png) | [continue](unfolded-dark-continue.png) | [drill](unfolded-dark-drill.png) | [back](unfolded-dark-back.png) |

## What to check

- Mira's six posts share one feed row. Open it and use the page icon to switch to Article. The image, [individual bookmarks](unfolded-light-bookmark.png) and [link preview](unfolded-light-end.png) stay available.
- Open the third post from Saved. It starts at the top with “2 earlier”. Tap that control to see the root above it.
- Cal's discussion leads with Ari's question and Cal's answer, marked Author. Collapse it with the header chevron. The pill counts five descendants. Expand it again and scroll down to Continue thread at the third indent.
- Continue focuses Eli with four earlier posts. Back restores the original viewport. All four screenshot pairs match pixel for pixel within the app. The dark cover pair differs only in the Android status bar. The unfolded feed stays in place while the selected row highlight changes. [Tapping a reply](unfolded-light-reply.png) also supports [Back](unfolded-light-reply-back.png).

## Checks and limits

The cover used 1080 × 2400 at 480 dpi. The unfolded display used 1766 × 2208 at 420 dpi. The temporary profile and package were removed, and the emulator returned to user 0 with its original display and light theme.

All 64 Scroll JVM tests passed. They include a delayed Bluesky response, blocked and missing nodes, follow signals, X route batches, feed forks, collapse, depth limits and back-stack restoration. Network hydration was simulated in tests. The emulator used already cached data. X grouping depends on observable parent links and immediate route context. Feed rollup requires explicit same-author parent links. Saved keeps each post independently accessible.

Debug lint reported 0 errors and 12 existing warnings. Both APKs passed v3 signer verification, R8 mapping and DEX checks, 16 KB ZIP alignment and native ELF segment alignment.

| Release APK | SHA-256 |
|---|---|
| `scroll-arm64-v8a.apk` | `9aaa8b1f6707a6655d70f91212bf7b2d874afbeb8b733a1c27111cb639acdfc3` |
| `scroll-x86_64.apk` | `7e5c3afa59aa3bac224cadb9dfe7d8c84929d1524f6d18cee973861b32d8abb9` |
