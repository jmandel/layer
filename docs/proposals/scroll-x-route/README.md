# Scroll X thread regression check

The report at `99b81133c4` showed only the bookmarked focus. The earlier cache screenshots covered Compose and skipped the X browser path. This check starts with one post, runs the packaged observer in Chromium, and requires real WebView messages to supply all other rows.

## What failed

- A status batch containing profile data lost every post even though the observer had already marked those IDs as sent. The original Reed controller on main also had that filter and treated the HTML shell finishing as the end of loading.
- Scroll could start the deferred route with loading off and then resume home. Its lazy route also lacked an explicit first-layout guarantee. The checks below establish the corrected dimensions. They cannot establish the dimensions on the reporting phone.
- The DOM scan stopped at ordinary conversation headings. The GraphQL observer missed URL objects and deeply nested modules. A focus-only DOM batch followed by a separate author run lost the connection to the focus. The fix retains known reply links, prefers explicit graph edges over position, and serializes route parsing.
- Detail loading now waits for context or 4.5 seconds after the first matching page finish, with a 20-second fallback for an unfinished document. Late batches still apply. Empty X threads offer **Check for replies**.

## Android results

API 37 on `emulator-5590`, Chromium WebView 159.0.8154.107, isolated temporary emulator user. These images are from debug instrumentation. The test uses local HTML and JSON in a request-intercepting WebView client. No live X account, credentials, or external requests are needed to supply fixture data. The test does not establish the response currently served for the reported post.

| Case | Host and route, px | Bridge batches | Parsed posts | Author stream | Discussion |
|---|---:|---:|---:|---:|---:|
| [360 dp, lazy first open](cover.png) | 1080 × 2200 | 3 | 5 | 3 | 2 |
| [673 dp, tap before bridge attachment](unfolded.png) | 1766 × 2006 | 3 | 5 | 3 | 2 |

The first DOM batch contains just the focus. [Loading remains visible](loading.png) after the shell. The next batch contains two self-replies after a normal heading. A delayed TweetDetail module supplies a question and the author's nested answer. Both runs checked the Article threshold, excluded recommendations, cleared the route to a blank document on Back, and loaded the thread again.

## Repeat

Run from the repository root with a fresh emulator profile. The debug-only instrumentation uses the real ScrollRoot, XHost, route WebView, observer assets, message listener, XStore and ThreadPane. The cold case delays bridge attachment until after the tap and simulates the session-ready notification.

```sh
node --test android/scroll/src/test/js/x-observer.test.cjs
(cd android && ./gradlew :scroll:testDebugUnitTest :scroll:lintDebug :scroll:assembleDebug)
serial=emulator-5590
user_id=$(adb -s "$serial" shell am get-current-user)
adb -s "$serial" install -r --user "$user_id" android/scroll/build/outputs/apk/debug/scroll-debug.apk
for cold in false true; do
  adb -s "$serial" shell am instrument -w --user "$user_id" -e cold "$cold" dev.mandel.layer.scroll/.XRouteCheck
done
```

Both runs should print `result=PASS`, `busyAfterShell=true`, and `reopened=true`. The test saves the latest screenshot to the debug application's files directory as `webview-thread.png`. Feedback includes the route state, generation, counts and measured size without X post text, URLs or handles.

## Quote navigation

On the 360 dp cover, the check clicks the visible quote card through Android accessibility and sends the Android Back key. It fails on external navigation or a mismatched focus. The Bluesky case opens the offline quote. A separate JVM test verifies the AT-URI request and hydration against a simulated getPostThread response. The X case waits for Chromium to load the quoted author's three-post thread from local fixtures.

| Network | Before | After tapping the card | After Back |
|---|---|---|---|
| Bluesky | [Quote](quotes/bsky-quote.png) | [Quoted post](quotes/bsky-open.png) | [Original thread](quotes/bsky-back.png) |
| X | [Quote](quotes/x-quote.png) | [Quoted thread](quotes/x-open.png) | [Original thread](quotes/x-back.png) |

With the debug build and emulator variables above, run the following check and look for `bskyQuoteAndBack=true` and `xQuoteAndBack=true`.

```sh
adb -s "$serial" shell am instrument -w --user "$user_id" -e quotes true dev.mandel.layer.scroll/.XRouteCheck
```
