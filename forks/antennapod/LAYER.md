# AntennaPod L: the layer fork

Upstream AntennaPod 3.13.0 (`git subtree`, squashed) with these additions:

- **Layer sync**: subscriptions, episode progress and the queue are kept in
  the layer (see the monorepo's DESIGN.md), so both phones and woodear share
  them.
- **User agent setting**: Settings → Downloads → User agent. Default: no
  User-Agent header, retried once with AntennaPod's if the server refuses.
  Simplecast (NYT, Freakonomics, NPR) then serves the file without ads.
  Applies to feed refreshes, downloads, images and streaming (below).
- **Inserted-audio removal**: ads the host spliced into an MP3 are cut out
  when the stream shows unambiguously where they are (below): from a download
  once it finishes, and from a streamed episode before it is played.
  Settings → Downloads → Remove inserted audio, on by default, covers both.
- **Position-sync guard**: synced positions carry the duration of the file they
  were measured in and only apply to a file of about the same length.
- **Media browser progress**: episode items from the media browser carry
  played state and position (below), for Nightstand and Android Auto.

It installs beside upstream AntennaPod: application id `dev.mandel.antennapod`,
name "AntennaPod L", provider authority `dev.mandel.antennapod.provider`.

## Build

AntennaPod needs JDK 21 and its own Gradle (9.x, AGP 9). From `forks/antennapod`:

    echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # once
    JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :app:assembleFreeDebug
    # → app/build/outputs/apk/free/debug/app-free-debug.apk
    JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew :layer:sync:testFreeDebugUnitTest \
        :layer:adcut:test :net:common:testFreeDebugUnitTest

To measure the cutter on files: `javac -d out layer/adcut/src/main/java/dev/mandel/antennapod/adcut/*.java`,
then `java -cp out dev.mandel.antennapod.adcut.Main [--expected SECONDS] FILE...` (prints the plan)
or `... Main [--expected SECONDS] cut IN OUT`; `--expected` is the feed's duration.
`... Main [--expected SECONDS] stream URL DIR [USER-AGENT]` runs the streaming path
(`StreamCache`) on a URL and writes what the player would be served to `DIR/served.mp3`.

Debug builds are the ones to install. Like every layer app, each APK is
re-signed with the layer key plus its rotation lineage by the
`dev.mandel.layer-signing` plugin (the monorepo's `docs/signing.md`); the
layer's provider only admits apps signed with that key. The build fails if
`~/.config/layer-signing` is missing. The free flavour has no Google services;
play works the same.

## What changed, file by file

New, fork-only:

| Path | What |
|---|---|
| `layer/client/build.gradle` | Builds `android/client` (the shared layer client library) from its sources in place, with this project's AGP 9 and built-in Kotlin. Its own build file targets the main `android/` build (AGP 8, separate Kotlin plugin), so the fork can't include it directly; only this build file is fork-specific, the code isn't copied. |
| `layer/sync/` | The sync bridge (Kotlin, package `dev.mandel.antennapod.layer`): `LayerSync` (passes, triggers, applying changes), `Merge.kt` (three-way merge, sort keys; pure, unit-tested), `Store.kt` (record ids, per-collection base files), `LayerSyncQueue` (hook, below), `Screens` (on-screen sync). |
| `layer/fork.gradle` | Application id, app name, provider authority, minSdk 29 (the client library's), debug signing for release (re-signed by the plugin anyway), and the `:layer:sync` dependency. |
| `net/common/.../UserAgentChoiceInterceptor.java` | The user-agent setting and its fallback (application interceptor + `Apply` network interceptor); test `UserAgentChoiceInterceptorTest` |
| `layer/adcut/` | Inserted-audio removal, plain Java (no Android): `Mp3Stream` (frame parser), `Mp3FrameIndex` (compact frame index for incremental parsing & exact VBR seeking), `InsertedAudio` (the 3-rule heuristic), `StreamingMp3Analyzer` (incremental chunked parser/detector with early duration estimation, provisional spans & guardrail retraction), `EditMap` (immutable bidirectional `origUs ↔ virtualUs` timeline + Undo bypasses + JSON sidecar), `XingTag`, `Id3`, `CutLayout` (used by offline `AdRemover.write`), `AdRemover` (atomic rewrite delegating analysis to `StreamingMp3Analyzer`), `EpisodeStreamStore` (single-fetch sparse 64 KiB block store with `If-Range`/overlap verification & adaptive 0–3 s pre-roll probe), `StreamFile`/`StreamCache` (legacy CLI harness), `Main`; unit tests `AdRemoverTest`, `EditMapTest`, `StreamingMp3AnalyzerTest`, `EpisodeStreamStoreTest`, `StreamFileTest` |
| `net/download/service/.../episode/InsertedAudioStep.java` | Runs `AdRemover` on a finished download and words the download-log line |
| `playback/service/.../internal/InsertedAudioStream.java`, `AdSkipController.java`, `CrossfadeAudioProcessor.java`, `UnsplicingTimeline.java`, `IndexedMp3Extractor.java` | Zero-reload Media3 virtual-timeline streaming unsplicer: `EpisodeStreamStore` `DataSource`, playback-thread `PlayerMessage` ad skipping + 15 ms cosine de-click `BaseAudioProcessor`, `ForwardingTimeline` virtual duration projection, Undo/rewind bypass, and exact `Mp3FrameIndex` `SeekMap`; tests `InsertedAudioStreamTest`, `CrossfadeAudioProcessorTest`, `AdSkipControllerAndTimelineTest` |
| `LAYER.md` | This file. |

Upstream files touched (each a line or a few):

| File | Change |
|---|---|
| `settings.gradle` | `include ':layer:client'`, `include ':layer:sync'`, `include ':layer:adcut'`; `includeBuild('../../tools/layer-signing')` in `pluginManagement` |
| `app/build.gradle` | `apply from: "../layer/fork.gradle"` at the end; plugin `dev.mandel.layer-signing` |
| `app/.../ClientConfigurator.java` | `SynchronizationQueue.setInstance(LayerSync.start(context, new SynchronizationQueueImpl(context)))` (+ import) |
| `net/common/.../AntennapodHttpClient.java` | adds `UserAgentChoiceInterceptor` (application) and `UserAgentChoiceInterceptor.Apply` (network) |
| `storage/preferences/.../UserPreferences.java` | `PREF_USER_AGENT`, `getUserAgentMode()` (default `auto`), `PREF_REMOVE_INSERTED_AUDIO`, `isRemoveInsertedAudio()` |
| `ui/preferences/res/xml/preferences_downloads.xml`, `res/values/arrays.xml` | the user-agent list (with `auto`) and the inserted-audio switch |
| `ui/i18n/res/values/strings.xml` | English strings for both settings and the download-log lines (no translations) |
| `net/download/service/build.gradle`, `.../MediaDownloadedHandler.java` | depends on `:layer:adcut`; runs `InsertedAudioStep` with the feed's duration before size and duration are read, puts its line into the download result |
| `app/.../DownloadLogDetailsDialog.java` | shows a successful download's detail line (what was cut) |
| `ui/chapters/.../ChapterUtils.java` | optional `StreamOpener` hook so chapter loading reuses `EpisodeStreamStore` without a duplicate HTTP GET |
| `playback/service/.../ExoPlayerUtils.java`, `playback/service/build.gradle`, `gradle/libs.versions.toml` | streaming goes through `OkHttpDataSource` on AntennaPod's OkHttp client (without its HTTP cache); adds `media3-datasource-okhttp`; wires `CrossfadeAudioProcessor` into `DefaultRenderersFactory.buildAudioSink`, tightens `DefaultLoadControl` to 5 min, uses 5-min TTL on passthrough redirect resolution, and routes HTTP streams with inserted-audio removal through `InsertedAudioStream` + `IndexedMp3Extractor` |
| `playback/service/.../Media3PlaybackService.java` | attaches `AdSkipController` + `CrossfadeAudioProcessor` + `ChapterUtils.setStreamOpener`, projects `ForwardingPlayer` timeline/position/seek/discontinuity/Undo through `EditMap`, and guards `saveCurrentPosition` until duration is settled |
| `playback/base/.../MediaItemAdapter.java` | progress extras on browse items (next section); `KEY_FEED_DURATION_MS` request extra on streamed items |

## User agent

`UserAgentChoiceInterceptor` modes (`prefUserAgent`):

| Value | Sends | Fallback |
|---|---|---|
| `auto` (default) | no User-Agent header | if a GET/HEAD gets an HTTP status ≥ 400 or a 2xx `text/html` page, sent once more with AntennaPod's agent |
| `default` | `AntennaPod/<version>` | none |
| `none` | no header | none |
| `browser` | desktop Chrome string | none |

The application interceptor tags the request with the chosen agent (a typed
OkHttp tag, kept across redirects); the network interceptor `Apply` sets or
removes the header after OkHttp's bridge would have added `okhttp/…`. Podcast
Index requests keep AntennaPod's agent. Streaming uses the same client, so it
follows the setting too (`ExoPlayerUtils`; the legacy `ExoPlayerWrapper`, used
only by the disabled pre-Media3 player, still sends AntennaPod's agent).

Measured 2026-12-17 (curl, one location; table below): without a User-Agent,
simplecast's stitcher (NYT, Freakonomics, and NPR, whose enclosures redirect to
npr.simplecastaudio.com) serves the ad-free file (= the RSS enclosure length;
its redirect URL carries base64 `p_f_skip=u`). libsyn answers 400
`missing User-Agent` and buzzsprout's CloudFront 403 with an HTML page; the
fallback covers both. Megaphone, acast, anchor, podbean, blubrry and a
podtrac-only host serve the same audio either way; art19 and omny insert ads
for both, just different ones.

## Inserted-audio removal

Hosts that insert ads at download time copy whole MP3 frames of separately
encoded files into the programme. `layer/adcut` finds them from the encoded
stream alone (no decoding) and copies every other byte to a new file: no
re-encode, ID3 tag and trailing tags kept, `.adcut.tmp` beside the file,
fsync, rename. `MediaDownloadedHandler` runs it before it measures size and
duration, so FeedMedia gets the new values; the download log entry (Downloads →
log → entry) says what was cut, e.g. `Removed 4 inserted pieces, 508 s in all:
0:00 +137.6 s (frames 0-5269), …`, or why candidates were left alone. Logcat
tag `InsertedAudio` has every decision with its timing (`download: …` lines; streams
log `stream: …`).

Parser (`Mp3Stream`): skips an ID3v2 tag, finds the first frame as a chain of
three valid headers, follows frame lengths (MPEG 1/2/2.5 Layer III, CRC),
resyncs over junk (it belongs to the next frame), keeps a truncated last frame
and ID3v1/APE as trailing bytes. Refuses Layer I/II, free-format bitrate and
VBRI. Time is the sum of per-frame sample counts (1152 / 576), never bytes, so
VBR is timed exactly. A leading Xing/Info frame isn't audio; after a cut its
frame count, byte count and TOC are rewritten and a LAME tag's CRC recomputed
(the LAME "music CRC" is left as is).

Heuristic (`InsertedAudio`, thresholds in `Rules`). Three rules, each from
a different stitching signature; the first that yields a clean plan wins, and
a rule cuts all of its spans or none. Common limits on every plan:

- at most 25 % of the duration is cut, every span lasts at least 5 s;
- the ID3 tag has no CHAP, CTOC, SYLT or ETCO frame (their times would be
  wrong afterwards); a TLEN frame is rewritten to the new length in place
  (zero-padded digits), or renamed to `XLEN` if it can't be;
- if the feed gives a duration (`itunes:duration`, FeedMedia's duration before
  the download overwrites it), the plan must leave at least that minus 30 s.

1. **Reservoir-free runs** (Omny/Triton). The programme's encoder uses the bit
   reservoir: main_data_begin (mdb) = 0 on 0 % of its frames. The inserted
   pieces were encoded without it: mdb = 0 on ~100 % of their frames. A run is
   ≥ 1 s of frames with the same flags where ≥ 95 % have mdb = 0 (gaps of up
   to 2 frames allowed). Outside the runs, at most 0.1 % of frames may have
   mdb = 0. Boundaries are exact: if the frame after a run continues
   with mdb equal to the last zero frame's spare bytes (its size minus header,
   side info and its own audio data), that last zero frame is the first frame
   of a freshly started programme encode and stays (Cautionary Tales: 217 =
   217; a programme piece continuing an earlier encode points further back,
   129 vs 250 spare). Omny's 4.36 s opening/closing sting has its own flags
   (channel mode/original bit) and uses the reservoir, so it is never part of
   a run. Spans up to 10 min.
2. **Header fingerprint** (simplecast). Fingerprint each frame by the header
   bits one encoder run keeps constant (all but bitrate, padding and mode
   extension). The programme is the fingerprint with the most duration; if
   its frames change bitrate at most 40 times it's constant-bitrate and the
   bitrate joins the fingerprint. Spans are the maximal runs of other frames.
   The programme must hold ≥ 75 %, every span must start at the beginning of
   the audio or with mdb = 0, and a span at the very start must be followed
   by a programme frame with mdb = 0. Spans up to 10 min (The Adventure Zone
   has a 309.9 s ad block).
3. **Reset-bounded pre/post-roll** (Acast, art19). Flags and reservoir use
   match, but every spliced piece starts with a fresh encoder (mdb = 0),
   which a continuous encode practically never writes. "Rare" resets: at most
   0.1 % of frames and at most one per 60 s of audio; resets less than 1 s
   after the previous boundary (trailing silence, where Acast writes ~10) are
   joined into the segment before. Segments ≥ 5 min are programme; so is a
   shorter segment whose encoder signature matches the longest segment's:
   mean mdb within 15 %, and, when ≥ 10 % of the programme's frames carry
   LAME's padding pattern, its padded share within 5 points (or a quarter of
   the programme's). Pieces < 5 s next to the programme (Acast's 2.3 s pads)
   stay. Only what lies before the first and after the last programme
   segment is cut, never mid-rolls, spans ≤ 5 min, and only when the feed's
   duration is known (≥ half the file). The signature can only keep more:
   when ads are encoded like the programme (Off Menu) nothing is cut.

Bit reservoir: inserted pieces always start with main_data_begin = 0, but the
programme frame after a mid-roll usually doesn't (simplecast: 129 bytes). The
host cut the programme at a frame boundary, so that frame's audio data starts
in the programme frame before the ad; removing the ad puts the two back
together and the back-reference is valid again. Nothing needs patching.

Verified against frame-hash ground truth (the ad-free file fetched without a
User-Agent): on all four simplecast/NPR episodes the spans cut are exactly the
inserted spans (The Daily: plus 3 silent frames at one boundary that hash the
same as programme silence), and the cut file equals the ad-free download frame
for frame except one silent 26 ms frame missing at each mid-roll, which the
host's stitched file already lacks.

### Corpus (2026-12-17, first version of the heuristic: fingerprint only)

One episode per host, fetched with no User-Agent and with `AntennaPod/3.13.0`
(a second AntennaPod fetch when the sizes differed; it was byte-identical each
time). "Ads" = seconds not present in the other variant(s), by frame hashes.

| Host | Episode | No UA | AntennaPod UA | Heuristic on the AntennaPod file | False cuts |
|---|---|---|---|---|---|
| simplecast (NYT) | Ezra Klein Show, Obama | 0 s | 246 s, 4 spans | cut exactly the 4 spans | none |
| simplecast (NYT) | The Daily, Jacky Liang | 0 s | 261 s, 4 spans | cut exactly the 4 spans (+3 silent frames) | none |
| simplecast | Freakonomics 699 | 0 s | 508 s, 4 spans | cut exactly the 4 spans | none |
| NPR → simplecast | Planet Money, gift guides | 0 s | 249 s, 4 spans | cut exactly the 4 spans | none |
| omny → Triton | Stuff You Should Know | ~9 min for both; 60 s unique | ~9 min for both; 89 s unique | not cut (TLEN in tag; without that check: refused, a 4.4 s intro/outro in every variant has its own fingerprint) | none |
| art19 | Art of Manliness | ~7 min for both; 60 s unique | ~7 min for both; 45 s unique | nothing found (ads have the programme's fingerprint) | none |
| megaphone | Today, Explained | same file (~159 s over RSS duration, likely ads for all) | same | nothing found | none |
| megaphone (anchor feed) | Astrum Space | same file (~229 s over RSS) | same | refused (single odd frames at each stitched piece) | none |
| libsyn | WW2 Podcast 331 | HTTP 400 | ~210 s over RSS, mid-stream ID3 tags | not cut (TLEN; stream alone finds nothing) | none |
| buzzsprout | Masters and Matches | HTTP 403 (HTML) | no ads | nothing found | none |
| acast | The Bugle | same file | same | nothing found | none |
| anchor (CloudFront) | Daily Scaries | same file | same | nothing found | none |
| podbean | Morning Brew | same file | same | nothing found | none |
| blubrry | Sky Tour (VBR) | same file | same | nothing found | none |
| podtrac → own host | Linux Lads (VBR) | same file | same | nothing found | none |

All files were MPEG-1 Layer III, CBR except the two VBR ones; every ad span
had the programme's bitrate, sample rate and channel mode. The only header
difference anywhere was simplecast's `original` bit (0 on ads, 1 on the
programme). So in practice: on simplecast/NPR, no User-Agent already avoids
the ads, and the cutter is the backstop when the fallback had to send
AntennaPod's agent (or the setting says so). On the other hosts the ads are
indistinguishable from the programme in the stream and are left in.

### Multi-copy validation (2026-12-17, current rules)

Each episode fetched 5 times (no UA, AntennaPod, Apple Podcasts, Overcast,
Chrome UAs); duplicates dropped. Truth: frames are programme where all copies
carry them in the same order (simplecast/Acast: anchor frames; Omny: matched
segments). An ad every copy got in the same slot looks like programme to that
method; every such span the cutter removed was transcribed (faster-whisper):
all were ads (Lowe's, WeatherTech, Vizio, Dude Wipes, ChatGPT, Base44, Apple
gift card, T-Mobile, Wayfair, ...), and the Omny results leave exactly the
feed's duration plus the two 4.36 s stings. The table counts them as inserted.
Seconds are for the AntennaPod-UA copy; "copies" summarises the others.

| Episode (host, rule) | Inserted | Cut | False | Missed | Other copies |
|---|---|---|---|---|---|
| Cautionary Tales (Omny, reservoir) | 468.9 | 468.9 | 0 | 0 | 5/5 exact, stings kept |
| Stuff You Should Know (Omny, reservoir) | 416.5 | 416.4 | 0 | 0 | 5/5 exact |
| Behind the Bastards (Omny, reservoir) | 821.8 | 821.8 | 0 | 0 | 5/5; 1 shared silent frame at one edge |
| Revisionist History (Omny, reservoir; no AP copy, `none`) | 484.5 | 484.5 | 0 | 0 | 4/4 exact |
| Unexplained (Omny, reservoir) | 407.6 | 0 | 0 | 407.6 | 4 refused (25-27 % > 25 %), apple copy cut 739.4/739.4 |
| Cooking Issues (Acast, resets) | 203.4 | 203.4 | 0 | 0 | 4 copies miss 33-98 s (post-roll ad with programme-like mdb) |
| Off Menu (Acast, resets) | 307.9 | 176.1 | 0 | 131.8 | mid-rolls stay; apple copy nothing (ads encoded like programme) |
| Football Ramble (Acast, resets) | 472.9 | 251.8 | 0 | 221.1 | 60-251 s cut, 0 false |
| Totally Football (Acast, resets) | 454.2 | 87.3 | 0 | 366.9 | 60-316 s cut, 0 false |
| The Bugle (Acast) | 0 | 0 | 0 | 0 | 5 identical copies, no DAI |
| Art of Manliness (art19, resets) | 289.7 | 121.0 | 0 | 168.7 | 151-191 s cut, 0 false |
| The Daily (simplecast, fingerprint) | 261.0 | 261.0 | 0 | 0 | 4/4 exact; no-UA copy ad-free |
| Freakonomics (simplecast) | 503.6 | 503.6 | 0 | 0 | 4/4 exact |
| 99% Invisible (simplecast) | 323.3 | 323.3 | 0 | 0 | 3/3 exact |
| JJHO (simplecast) | 372.2 | 372.2 | 0 | 0 | 3/3 exact |
| Sawbones (simplecast) | 319.3 | 319.3 | 0 | 0 | 2/2 exact |
| The Adventure Zone (simplecast) | 424.1 | 424.1 | 0 | 0 | incl. the 309.9 s block |
| Rest Is History (megaphone) | 0 | 0 | 0 | 0 | copies differ by 15-30 s; refused |

Signals by host: Omny ads are reservoir-free with 10-13 % LAME padding; art19
ads carry 45-48 % LAME padding against the programme's 0.1-5.6 %, reset at
each piece and never change flags, so rule 3 applies; megaphone shows no
reservoir-free runs and few resets, and its fingerprint candidates are
single odd frames, so nothing is cut there.

## Streaming

Streamed MP3s are unspliced incrementally on the Media3 playback timeline with
no full-file startup stall and no mid-playback `setMediaItem`/`prepare` reload.

How it works (`EpisodeStreamStore`, `StreamingMp3Analyzer`, `EditMap`,
`AdSkipController`, `CrossfadeAudioProcessor`, `UnsplicingTimeline`,
`IndexedMp3Extractor`, `InsertedAudioStream`):

- **Single canonical sparse store (`EpisodeStreamStore`)**: `InsertedAudioStream`
  opens the store eagerly inside `ApMediaSourceFactory.createMediaSource()` (when
  ad-skip is on and not casting) so `EpisodeStreamStore.peek(url)` already hits
  before `onMediaItemTransition()` calls `ChapterUtils.loadChapters()`,
  eliminating the duplicate DAI HTTP GET and overlapping TCP/TLS/redirects with
  `prepare()`. The first GET (no separate `HEAD` that could mint a different DAI
  stitch) captures `ETag`, `Last-Modified`, `Accept-Ranges`, `Content-Length`,
  and the final redirect URL into `cache/adcut-stream/<key>.bin`, persisting an
  atomic `<key>.adcut.json` sidecar (with `binBytes`, `durationUs`, and final
  `EditMap`) at EOF. On warm-cache replay, `reuseCachedFile()` loads the sidecar
  in `<5 ms` and returns `STREAM` immediately while rebuilding `Mp3FrameIndex`
  lazily in the background (with exact seek-on-demand awaiting via
  `IndexedMp3Extractor`). Passthrough / ad-skip-off HTTP streams also skip the
  serial `RedirectChecker` `HEAD`, letting `OkHttpDataSource` follow redirects
  directly on `GET` and caching the learned final URL for 5 min.
- **Demand-driven lookahead & Range safety**: On unmetered networks the
  sequential fetcher runs at full speed; on metered networks it caps lookahead
  to `max(5 min, 90 s * speed)` ahead of the playhead. Forward seeks on
  Range-capable hosts jump immediately via HTTP `Range` + `If-Range` and 64 KiB
  overlap byte verification; any `200` fallback, `ETag`/length change, or
  overlap mismatch degrades that host to `SEQUENTIAL_ONLY` so bytes from two
  DAI stitches are never mixed.
- **Adaptive 0–3 s pre-roll probe**: After ~1 s of MP3 frames arrive,
  `StreamingMp3Analyzer` classifies the start. A clean programme start
  (`mdb > 0` active and duration consistent with feed), or a reservoir-active
  opening sting (`>= 2 s`, e.g. Omny/iHeart's 4.36 s sting) followed by a
  reservoir-free run, returns `LIKELY_CLEAN` immediately so playback starts on
  the sting while the background fetcher resolves the pre-roll with 0 ms of ad
  heard. Post-roll-only episodes resolve early once 300 s passes with zero
  `mdb == 0` resets or once segment 0 matches the dominant programme segment;
  provisional Rule 3 uses a 120 s programme-piece threshold (validated at exact
  300 s on `finish()`). Only genuine pre-roll candidates hold up to 3 s until
  the pre-roll ends; if still unresolved at 3 s, playback starts immediately and
  soft-skips as soon as the boundary lands. Non-MP3 streams (M4A, Ogg, Layer II,
  VBRI) pass through to AntennaPod's standard cached source.
- **Incremental 3-rule analysis & guardrail retraction**: `StreamingMp3Analyzer`
  parses frames incrementally into `Mp3FrameIndex` (used by `IndexedMp3Extractor`
  for drift-free VBR seeking) and runs Rules 1–3 against an early duration
  estimate (Xing/Info frame count or `Content-Length / bitrate`), emitting
  provisional `EditMap` updates before EOF and cleanly retracting them if a
  later guardrail (25 % cap or `expectedSeconds - 30 s`) trips. Non-destructive
  streaming allows ID3 `CHAP`/`CTOC` files (programme chapters stay aligned on
  the virtual timeline). At EOF, `finish()` runs the exact full-file
  `InsertedAudio.analyze` verdict (100 % parity with downloads).
- **Zero-reload Media3 virtual timeline**: `ExoPlayer` stays on one canonical
  `ProgressiveMediaSource`. `Media3PlaybackService`'s `ForwardingPlayer`
  projects `getDuration`, `getCurrentPosition`, `getBufferedPosition`,
  `getCurrentTimeline` (`UnsplicingTimeline`), `seekTo`, and
  `onPositionDiscontinuity` through `EditMap`. `AdSkipController` schedules a
  single playback-thread `PlayerMessage` at each upcoming ad boundary (with a
  15 ms raised-cosine fade-out/fade-in in `CrossfadeAudioProcessor`), jumps
  post-rolls cleanly to `origDurationMs` (`STATE_ENDED`), aligns resumed
  programme positions past pre-rolls, and supports Undo on `seekBack()` within
  5 s of an auto-skip (marking the span bypassed so it never bounce-skips).
  `saveCurrentPosition()` only writes `FeedMedia.duration` for local files or
  settled, bound, non-bypassed ad-skip streams (never overwriting the feed
  duration with a stitched length from ad-skip-off, passthrough, or refused-cut
  playback), preventing stitched durations from poisoning `LayerSync` or future
  feed-duration checks. Casting is untouched.

## Position-sync guard

Episode records carry `dur`: the duration (ms) of the file `pos` was measured
in, written whenever `pos` is (0 when unknown). A remote position is applied
only if the local duration is within ±60 s of the record's `dur`, or either is
unknown (records written before this change have no `dur`). Otherwise the
local position stays, nothing is written back (so two phones with different
files don't ping-pong), and `LayerSync` logs `kept local position of …`. If
this phone then plays on, its own position goes to the layer with its own
`dur`, as before. Played marks and `playedAt` are not guarded. `dur` is never
applied locally or kept in the base. Logic in `Merge.episode` (unit-tested in
`MergeTest`); older app versions merge `dur` like any other field and ignore it.

## Media browser progress

Every episode the media browser lists (queue, episodes, downloads, a feed's
episodes, continue listening, search) gets these `MediaMetadata` extras,
added in `MediaItemAdapter.fromPlayable` for browse items only:

| Key | Value |
|---|---|
| `androidx.media.MediaItem.Extras.COMPLETION_STATUS` | int: 0 not played, 1 partly played, 2 played (Android Auto) |
| `androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE` | double 0..1 (1 when played; absent when the duration is unknown) |
| `dev.mandel.antennapod.PLAYED` | boolean |
| `dev.mandel.antennapod.POSITION_MS` | long, saved position |
| `dev.mandel.antennapod.DURATION_MS` | long |

Media3 copies `MediaMetadata` extras into the legacy `MediaDescription`
extras, so a framework `android.media.browse.MediaBrowser` client reads them
from `item.getDescription().getExtras()`. Children come at most 100 per page
(upstream's limit); clients page with `MediaBrowser.EXTRA_PAGE` /
`EXTRA_PAGE_SIZE` subscription options.

## Layer sync

### Where it hooks in

AntennaPod's own sync (gpodder.net / Nextcloud) has two halves:
`ISyncService`, a protocol for "changes since timestamp" run by a WorkManager
job, and `SynchronizationQueue`, the hook its database and player call when
something sync-worthy happens.

`ISyncService` is a poor fit for the layer, so it isn't used:

- It's a delta protocol with server timestamps; the layer is merged state
  with per-field last-writer-wins, and offers no "changes since".
- It carries no queue, and episode state only as gpodder PLAY actions in whole
  seconds; "played" is inferred from position near the end, and marking an
  episode unplayed doesn't travel.
- Incoming changes would only apply when its job runs (network constraints,
  20 s to 2 min debounce), not when the layer announces them.
- It is one provider at a time, selected in the sync settings UI, so it would
  replace gpodder.net rather than sit beside it, and need UI changes.

`SynchronizationQueue` is a good fit as a trigger: it's called exactly on
playback pause/stop/end (after the position is saved), on played marks, and on
subscribe/unsubscribe. `LayerSyncQueue` wraps the upstream instance, passes
every call through unchanged (gpodder.net/Nextcloud keep working), and asks
`LayerSync` for a pass. Queue and item changes that don't go through it are
picked up from AntennaPod's EventBus events (`QueueEvent`, `FeedItemEvent`,
`FeedListUpdateEvent`, `FeedUpdateRunningEvent`).

### Collections and shapes

Record ids are the first 16 hex digits of SHA-256, so URLs and GUIDs of any
length fit (`Keys`).

| Collection | Id | Fields |
|---|---|---|
| `antennapod.feed` | hash(feed URL) | `url`, `title`, `archived` (bool). Delete = unsubscribed. |
| `antennapod.ep.<feed id>` | hash("g:"+GUID), else hash("u:"+media URL) | `pos` (ms), `played` (bool), `playedAt` (ms, the history date), `dur` (ms, the file `pos` is in; see Position-sync guard). Never deleted. |
| `antennapod.queue` | `<feed id>.<episode id>` | `sort` (sort key), `title`, `podcast`. Delete = removed from queue. |

- Episodes are one collection per podcast so each `list` stays small (Binder
  calls are limited to 1 MB) and a change to one podcast only re-reads that one.
- Episodes nobody has touched (not played, position 0) have no record.
- `played` and `pos` are separate fields, so "marked played on one phone" and
  "listened further on the other" both survive. The inbox ("new") flag stays
  per device; an episode started elsewhere leaves the inbox here.
- The queue is one record per entry ordered by `sort` (strings over 0-9a-z,
  there is always room between two). Moving an episode rewrites only its own
  key; a reorder keeps the longest run of already-ordered keys.
- Trash names subscriptions by title/URL and queue entries by episode title /
  podcast (`LayerClient.describe`). Restoring one re-subscribes / re-queues it.

### How a pass works

Each pass runs on one background thread: 3 s after a local change (10 s at
most under a stream of changes), 0.3 s after the layer announces a change, and
a full pass at start and after every feed refresh. For each record it merges
three versions: AntennaPod's database (local), the layer (remote), and the
**base**, what both agreed at the end of the last pass, kept per collection in
`files/layer/<collection>.json`.

- A field that differs between local and base was changed here: it is written
  to the layer (only if the layer's value differs).
- Otherwise the layer's value is applied to the database. After that, local
  equals base equals remote, so nothing is written back: changes don't echo.
- A collection with no base file yet (first sync on this device, e.g. a new
  subscription) takes the layer's value wherever the layer has one, so
  importing old data on a second phone can't overwrite newer progress.
- Safety: a subscription missing from the layer only unsubscribes if the layer
  has a tombstone for it, and a missing episode record never resets progress,
  so a reset or empty layer re-seeds from the phone instead of wiping it.
- The episode that is playing keeps its local position.

Writes go out with `LayerClient.batch` (one segment per 200 records). Changes
are applied with AntennaPod's own `DBWriter` calls, which post its usual
events, so lists, queue and player screens update themselves:
`setItemList` (progress), `addQueueItemAt` / `removeQueueItem` /
`moveQueueItem` (queue), `deleteFeed` / `setFeedState` /
`FeedDatabaseWriter.updateFeed` + refresh (subscriptions).

While any AntennaPod screen is on, `Screens` holds a `LayerSession`, so the
layer syncs every 15 s; touches keep it going. In the background, changes go
out through the layer app's push-after-write and come in with its hourly sweep;
`LayerSync` observes the layer's provider app-wide, so they apply whenever
AntennaPod's process is alive (e.g. while playing).

## First run

Every device starts the same way: install AntennaPod L and open it. It
subscribes to everything in the layer, fetches the feeds (one refresh), and
applies positions, played marks and the queue as episodes appear.

**Don't use Database import to bring in upstream AntennaPod's data.** An
upstream database carries device-local state that the layer deliberately
doesn't sync: download records pointing at files in the other app's private
folder (AntennaPod L can't read them, and uninstalling upstream deletes
them), player state, inbox flags, settings. On 2026-12-11 that produced
"media file could not be played" errors on the phone that imported; the
phone built from the layer alone had none. Seed the layer instead, once: the
layer's records are only subscriptions, per-episode state and the queue.
(The first seeding was done by that import before it was reverted; the
records it wrote to the layer were correct. For a future fresh start, write
those records from an export on woodear rather than importing into the app.)

What a device built from the layer won't show: episodes a podcast no longer
lists in its feed. Their state stays in the layer and applies if they
reappear. Feeds a device can't reach (e.g. one served over Tailscale on a
phone without it) leave their queue entries pending on that device.

OPML import also works for subscriptions only (no progress).

## Updating from upstream

From the monorepo root:

    git subtree pull --prefix forks/antennapod https://github.com/AntennaPod/AntennaPod.git <tag> --squash

Conflicts can only be in the upstream files listed above. Then check:

- `SynchronizationQueue` still has the same abstract methods (`LayerSyncQueue`
  must override all of them), and is still called on pause/end and played marks.
- `DBWriter` / `DBReader` / `FeedDatabaseWriter` signatures used by `LayerSync`.
- `common.gradle` / `libs.versions.toml` changes that `layer/*/build.gradle`
  should follow (compileSdk, Java version, AGP Kotlin support).

## Open issues

- Seeking while paused isn't saved by AntennaPod until playback resumes or
  stops, so it isn't synced until then either.
- If the episode is loaded (paused) in the player when another phone's
  position arrives, the database is updated but the player may still hold its
  old position until the episode is reloaded. To verify on device.
- A podcast whose feed URL changes (permanent redirect) looks like an
  unsubscribe plus a new subscription: the other phone re-subscribes under the
  new URL (losing its downloads of that podcast); progress carries over from
  the phone that saw the redirect.
- Inserted-audio removal is MP3 only. It finds simplecast/NPR ads exactly,
  Omny ads exactly (unless they exceed 25 % of the file), and only the
  pre/post-roll of Acast and art19 (mid-rolls stay; when ads are encoded like
  the programme nothing is cut). Megaphone and libsyn ads stay in. Files with
  ID3 chapters are left alone. Streams get the same cut (see Streaming),
  except when casting.
- The position guard only compares durations: two files of the same length
  with ads in different places would still exchange positions.
- No in-app sync status or link to the layer's Trash yet.

## Verified on device (2026-12-11)

- Import on one phone, the other subscribes from the layer and fetches feeds
  (one refresh request; AntennaPod's manual refresh job replaces itself).
- Position handoff both ways. A phone with the episode loaded and paused is
  moved to the newer position through the player's media session
  (`Media3PlaybackService` in 3.13; the old `PlaybackService` is disabled), so
  it resumes there instead of writing its old position back. When both sides
  changed a position, the later `playedAt` wins.
