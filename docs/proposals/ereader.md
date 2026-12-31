# Leaf

**Stage 1 · approved · 23 December 2026**

Unfold a Pixel 11 Pro Fold into a spread. Press a name and ask **Who is this?** The passage stays
under your thumb. The other half becomes a margin showing the character’s first appearance and last
encounter. Hold either quote to peek and lift to return. Close the margin and the spread comes back
at the same sentence. Fold the phone and keep reading.

**Leaf** means one sheet in a book. The v1 reader works offline with DRM-free EPUBs and PDFs on any
supported phone. Three decisions shape the build.

- Keep Layer’s toolchain. Pin Readium 3.1.1 and use PDFium for fixed PDF pages. Prove portrait
  spreads and text anchors first.
- Let Margin see only the text through the current reading locator. Default to quotations for story
  questions.
- Sync the library, marks and each device’s place through Layer. Bring the matching book file to
  each device separately.

## What ships

### Library

- **Continue** is a horizontal strip of in-progress books with the last chapter or PDF page and
  percent. Below it, a cover grid shows the selected shelf. Start at two columns on a 360 dp phone,
  four at 673 dp. Fit the whole cover in a stable 2:3 slot with a title/author fallback. Keep titles
  readable outside the art. A thin progress line and accessible text convey progress. Mark finished
  explicitly or offer it at the end.
- Tap a local cover to read. Long press for Details, shelve, tag, edit metadata, export or remove.
  Synced books without a copy open Details with **Locate file** or, for a known catalog item,
  **Download**. Keep notes available. Search title, author and tags. Filter by shelf, tag, format,
  reading state and availability. Sort by recent, added, title, author or progress. Break ties by
  book ID. Freeze ordering under the thumb and restore the first visible ID after resizing.
- Put Add, Catalogs and Settings in the top rail. Add offers Files and catalog discovery. Skip
  bottom navigation. Collapse header, filters and search 1:1 with scroll. Pin active search. Catalog
  lists gain a detail pane at `TwoPaneMin`. On a fresh install show **Open a book** and **Browse
  catalogs** after hydration.

Follow [Layer's visual language](../VISUAL_LANGUAGE.md) and [UX rules](../UX_MANIFESTO.md). Use
`LayerTheme`, opaque `Surface`, `LayerTopBar`, `PillSearch`, `LayerIconButton`, `LayerIcons`,
`TileShape`, `Space`, `screenGutter` (16/24 dp at 600), `TouchMin` (48 dp) and tabular counters.
System sans for UI. Dynamic M3 with the shared API 30 fallback. Primary for actions, secondary
container for selections, tertiary for automatic work. Draw missing 24 dp masks locally with rounded
2 dp strokes. No decorative cards, shadows, gradients or icon fonts. Reserve a mineral teal
`#38645F` field and one white open-book silhouette with a leaf-shaped spine cutout for the launcher.
Same even-odd path for adaptive and monochrome, radius 30 on 108.

### Reader

A quiet page by default. Center tap reveals Back, title, bookmark and a thumb rail for Contents,
Search, Appearance and Margin. Show chapter progress and a scrubber with preview and **Return**.
Contents combines nested TOC, bookmarks and marks with color filters. Search across the whole book,
group results by chapter/page, jump with a temporary hit decoration, step previous/next and return
to the original locator. **Preview never advances resume or Margin.** Offer **Read here** at a jump.
Back dismisses selection, sheet or preview before leaving the book.

| Window after insets | Reading surface | Margin, contents or search |
|---|---|---|
| Cover, ordinary phone, narrow split or compact landscape | Single page. Fit PDF to page or width, pinch and pan | Bottom sheet with the anchor still in view, full-height if needed |
| Flat, at least 664 dp wide and 480 dp high | Two equal leaves, 16 dp central gap, 24 dp outside rails | Reflow to one page beside a tonal pane. Keep the selected passage on its original side |
| Vertical book posture or separating hinge | Use actual hinge bounds plus clearance. Center the spread on the fold with symmetric usable halves | Keep controls and text clear of the seam. If either leaf has under 280 dp usable or columns cannot clear the hinge, put one page in the larger pane and tools opposite |
| Horizontal separating fold or tabletop | One page above the fold | Controls, notes and results below it, scroll independently of the book |

Use
[WindowManager](https://developer.android.com/develop/ui/compose/layouts/adaptive/foldables/learn-about-foldables)
as in Helm. Feed window bounds, insets, font scale and `WindowInfoTracker.windowLayoutInfo` /
`FoldingFeature` orientation, state, occlusion and separation into a pure layout function. Flat
screens may report no feature. Respect a single-page override and reduce to one when font scale
exceeds 1.5× in a sub-800 dp window. Use one navigation stack like
[Pods](../../android/pods/src/main/java/dev/mandel/layer/pods/ui/SplitLayout.kt). Keep list state,
query, note draft, active leaf and return stack across changes.

- **Turns.** Outer 30% each way with `DirectionalNavigationAdapter` for paged EPUB, center for
  chrome, native swipe, reverse visual edges for RTL. Links, selection, zoom and accessibility
  gestures win. Optional volume down/up for next/previous only with reader focus, chrome closed, no
  selection, text input, TalkBack or audio control conflict. Ignore repeats, consume matching
  key-up. Provide labeled next/previous actions and keyboard support.
- **Appearance.** Live preview in one sheet. Paper, Sepia, Dark and AMOLED (black canvas with soft
  white ink). Start with system light/dark. EPUB publisher face or system serif/sans, 75–225% size,
  0.5–2× margins, 1–2× leading, alignment, hyphenation and reset. Apply via `EpubPreferences` and
  its editor, disabling publisher styles when necessary. Save defaults locally with resets per book.
  Fixed pages keep their art, use the chosen surround and fit/zoom controls. Never recolor diagrams
  automatically.
- **Marks.** Tap bookmark for the active locator. Long press text for Highlight, Note, Lookup, Copy
  and Ask. Four named translucent inks (gold, mint, sky, rose), selected check, note glyph and
  accessible labels. Tap a mark to edit, recolor or delete with exact Undo. Store the full selection
  locator, short quote, prefix/suffix and precise range. Reapply EPUB `Decoration.Style.Highlight`
  via `applyDecorations` in separate persistent and search groups. On failed reattachment retain the
  quote and offer **Re-anchor**. Never guess between duplicates.
- **Continuity.** Capture `currentLocator`, focused selection or `firstVisibleElementLocator()` plus
  a validated text anchor before reflow. Restore via `go`, verify the anchor is visible, then accept
  new location events. Ignore initialization and layout callbacks for sync. Keep an opaque
  page-colored backing and previous render until ready. Use sibling bars and apply insets once. No
  crossfade, forced orientation or page-curl simulation.

## Engine and dependency decision

**Use Readium 3.1.1 on this branch.** The
[current stable release](https://repo.maven.apache.org/maven2/org/readium/kotlin-toolkit/readium-shared/maven-metadata.xml)
is **3.4.0**. Verification covered the
[release matrix](https://github.com/readium/kotlin-toolkit/blob/3.4.0/README.md), Maven POMs, AAR
metadata, sources and the following Gradle resolutions on 23 December. All coordinates below use
group `org.readium.kotlin-toolkit` and a single version across modules.

| Maven Central artifact | Role |
|---|---|
| [readium-shared](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-shared/3.4.0) | Publication, Locator JSON, positions, cover, content and search interfaces |
| [readium-streamer](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-streamer/3.4.0) | Publication opener, parsers and EPUB services |
| [readium-navigator](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-navigator/3.4.0) | Fragment navigators, preferences, selection, decorations, input |
| [readium-opds](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-opds/3.4.0) | OPDS 1.2 Atom and 2.0 JSON parsers |
| [readium-adapter-pdfium](https://repo.maven.apache.org/maven2/org/readium/kotlin-toolkit/readium-adapter-pdfium/3.4.0/readium-adapter-pdfium-3.4.0.pom) | Bundles `readium-adapter-pdfium-document` and `readium-adapter-pdfium-navigator`. Evaluated, omit both |
| [readium-lcp](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-lcp/3.4.0), [readium-navigator-media-tts](https://central.sonatype.com/artifact/org.readium.kotlin-toolkit/readium-navigator-media-tts/3.4.0) | Optional, defer both |

| Version | Result with SDK 36, min 30, AGP 8.5.2, Gradle 8.9, Kotlin/Compose plugin 2.3.21 |
|---|---|
| 3.4.0 | Min 24 fits. All four core AARs require compile 37. Kotlin stdlib 2.4.20, AndroidX Core 1.19.0 requires AGP ≥9.1.0. Upstream Gradle 9.7 is a source-build detail. A suite upgrade needs separate review |
| 3.3.0 / 3.2.0 | Compile 36, min 23, Kotlin 2.3.20. Metadata fails on Browser 1.10.0 and Core 1.18.0 (AGP ≥8.9.1), among others |
| 3.1.2 | Core 1.16.0 and lifecycle-runtime-compose 2.9.0 require AGP ≥8.6 |
| 3.1.1 | Min 21 navigator, Kotlin 2.1.20 dependency. Passes debug and release AAR metadata and debug duplicate-class checks with the proposed PDF engine and copies of `:client` and `:design` |

These were isolated dependency checks, with no reader code, APK, signing or runtime test. The repo's
existing [SDK support warning](https://developer.android.com/build/releases/about-agp) remains. AGP
8.5.2 was tested through 34, official 36 support starts at 8.9.1. Keep the root R8 8.13.25 override.
No metadata suppression, AndroidX downgrades or global toolchain edits. Revisit the pin with the
next suite upgrade. [Later fixes](https://github.com/readium/kotlin-toolkit/blob/3.4.0/CHANGELOG.md)
include vertical-text annotations and EPUB resource loading. Test vertical writing in Readium's
scrolling mode and gate unsupported controls by capability.

### Integration contract

1. Open a private file with `AssetRetriever`,
   `DefaultPublicationParser(context, httpClient, assetRetriever, pdfFactory)` and
   `PublicationOpener.open`. Reject restricted or wrong-profile publications. Precompute
   `positionsByReadingOrder()` on IO before mounting (the
   [3.1.1 fragment](https://github.com/readium/kotlin-toolkit/blob/3.1.1/readium/navigator/src/main/java/org/readium/r2/navigator/epub/EpubNavigatorFragment.kt)
   calls it synchronously). Keep one active reading session. Close iterators, fragments, document
   handles and publication in ownership order.
2. Host the fragment from `EpubNavigatorFactory.createFragmentFactory` in a stable
   `FragmentContainerView` within Compose. Use a small host fragment to own the child factory. On
   process recreation discard stale navigator children before resume, reopen from SQLite and attach
   fresh. Readium's dummy restored fragment cannot resume. Keep experimental opt-ins inside the
   adapter.
3. Reflow uses `scroll=false`, `ColumnCount.ONE/TWO`. Fixed EPUB uses `Spread.NEVER/ALWAYS` with
   publisher constraints. **Check portrait mode.** The
   [3.1.1 AAR](https://repo.maven.apache.org/maven2/org/readium/kotlin-toolkit/readium-navigator/3.1.1/readium-navigator-3.1.1.aar)
   gates the user column rule in `ReadiumCSS-after.css` at 60 em or a narrower landscape range.
   Verify actual computed columns at 673 dp portrait. If needed set
   `Configuration.readiumCssRsProperties` with `RsProperties.overrides` for root `column-count` and
   `--RS__colWidth: auto`, plus `colGap` for hinge clearance, rebuilding at the captured anchor.
   Readium and WebView own all flow, breaks and turns. Never split text, count glyphs to fit a page
   or run paired EPUB WebViews.
4. **PDF needs a separate text path.** Readium's stock adapter lacks the EPUB search, selection and
   decoration contract. In 3.4.0 its
   [runtime dependencies](https://repo.maven.apache.org/maven2/org/readium/kotlin-toolkit/readium-adapter-pdfium-navigator/3.4.0/readium-adapter-pdfium-navigator-3.4.0.pom)
   include `com.github.marain87:AndroidPdfViewer:3.2.8` and
   `com.github.marain87:PdfiumAndroid:1.9.8`. Both resolved on JitPack and returned 404 on Central.
   The 3.1.1 common AAR includes 4 KB-aligned arm64 libraries. Instead use Readium's
   [PDF extension points](https://github.com/readium/kotlin-toolkit/blob/3.1.1/docs/guides/pdf.md)
   with
   [io.legere:pdfiumandroid:2.0.1](https://central.sonatype.com/artifact/io.legere/pdfiumandroid/2.0.1)
   from Central. Min 24, compile 36, Kotlin 2.3.21. Both arm64 and x86_64 libraries showed 16 KB
   LOAD alignment with `readelf`. Version 2.0.3 requires compile 37.
5. Implement `PdfDocumentFactory` / `PdfDocument` for metadata, outline, count and first-page cover,
   and `PdfEngineProvider` / `PdfDocumentFragment` under `PdfNavigatorFactory`. PDFium renders
   existing physical pages. Foundation `HorizontalPager` displays single pages or pairs from
   Readium's positions, including an odd last leaf. Turn one spread via `go(targetLocator)`. Report
   the focused zero-based `pageIndex`, persist `positions()[i]` with one-based `page=i+1`. Serialize
   native calls off-main, use seekable descriptors, bounded tiles and a cancelable neighbor cache.
   Map touch through the inverse zoom/crop/rotation transform. Use `openTextPage()`,
   `textPageGetText`, character hit testing and range rectangles for search, selection, TalkBack and
   mark overlays. Persist page and native character ranges with quote validation. This adapter is
   the biggest engineering cost. Prove it before building the library.
6. Use EPUB `Publication.search` and its iterator for navigable hits and
   [Publication.content()](https://github.com/readium/kotlin-toolkit/blob/3.1.1/docs/guides/content.md)
   text elements for a local retrieval index. PDF searches the same local index with exact hits
   mapped back to page ranges. Show partial results with indexing progress. For image-only pages and
   fixed layouts without reliable text selection, offer page notes and bookmarks, hide unavailable
   text actions and explain why. Defer OCR.

## Margin AI

Keep **Explain with citations · model-generated** one prominent tap from verified quotes on the same Margin sheet.

**The guarantee applies to what Leaf sends.** A model may already know the ending. The default
**Who** and **Recap so far** results therefore show only verified earlier quotations, selected by
the model and displayed in reading order. Offer a separately labeled generated explanation with
cited sources. **Explain this passage or proof**, **Define** and **Translate in context** generate
prose. Tell the reader that generated prose can speculate. Never label model knowledge
spoiler-proof.

### Where the reader has stopped

Use a half-open text prefix `[start, cut)` in this exact file and extraction version. Order EPUB by
reading-order **occurrence**, text element ordinal and UTF-16 boundary in that element. Order PDF by
physical page then verified native character boundary. Keep reversible maps between raw text and
normalized search offsets. Round incomplete graphemes down. Percent, EPUB position numbers, page
count estimates, furthest progress, screen pixels and remote positions cannot authorize text.

| Entry | Last permissible input |
|---|---|
| Open Margin while reading | Before the first verified visible element in reading order. If the page starts mid-paragraph, stop before that paragraph. Exclude the other leaf. For PDF stop before the focused page. Show “Through page 8” on page 9 |
| Select text and tap Ask | On the live page only, the user sets the current locator by choosing **Ask through selection**. Resolve both endpoints and freeze the verified end. Include the selection, exclude the next character. Show the last words beside **Through here**. Never use the far edge of a spread |
| Earlier mark | Clamp to the earlier of its end and the live reading cut. A stored mark, peek, search hit or footnote cannot advance the cut. To move, first choose **Read here** |
| Uncertain location | Only complete earlier resources/pages if their order is certain. For an unresolved selection, disable Ask and offer reselect. With no safe evidence make zero requests |

A Readium selection may contain only text context and approximate locations. Match the live range to
the indexed element using its resource, CSS selector, exact quote and neighboring text **locally**.
For reflow use a fixed read-only `evaluateJavascript` probe for DOM range endpoints when needed,
validating against the same sanitized publication and current navigation generation. Require a
unique, order-preserving mapping through inline tags and whitespace. Reject repeated ambiguous hits,
stale DOM, non-linear inserts and unprovable PDF column order. On a complex PDF allow the exact
verified selection alone if its surroundings cannot be ordered. Skip scripts, hidden material,
endnotes outside the prefix and text with uncertain order. A jump via **Read here** makes earlier
text eligible, even if the reader skipped it.

### How an answer is built

1. Capture `(bookId, extractionVersion, navigationGeneration, cut, task, route)` on Ask. Invalidate
   and cancel on navigation, selection change, close, background, consent change or reindex. Check
   the snapshot again when dispatching, including after cloud preview, and on every result. Discard
   stale output. Cancel cannot recall a submitted request.
2. Only the pure `Prefix` component may construct `Evidence`. It takes source spans, checks identity
   and bounds, intersects with the prefix and re-reads raw text. Split the straddling element
   **before** matching, ranking or building snippets. Use FTS4 for candidate row IDs in complete
   earlier blocks, then score only allowed text. No whole-book term statistics, automatic snippets
   or cross-boundary overlap. Renumber evidence per request. Pass only these IDs and excerpts to the
   request builder. Exclude locator JSON (especially `text.after`), titles, TOC, jacket copy, notes,
   hidden annotations, screenshots, files, tools and previous turns.
3. Index 256–512 word blocks by spine item or PDF page with a byte ceiling for unbroken text.
   Prioritize the current and preceding resources. Commit resumable batches. Show coverage gaps and
   offer local excerpts while indexing. No inference on import.
   - **Who** combines nearby paragraphs with first and most recent mentions. **Explain** favors
     preceding definitions and selected steps. For a 20-page PDF search eligible pages and send the
     best matching spans.
   - **Recap** combines the current chapter prefix with earlier passages in order. For a 1,000-page
     novel cache source span IDs for completed chapters, recursively grouping eight at a time.
     Choose sentences by repeated names and terms within each unit. Key by edition, extraction
     version and unit range. If a node crosses the cut descend into its children. A rewind shrinks
     the eligible set immediately. Never reuse generated summaries in prompts.
4. Query `LayerInference.isAvailable` and `capabilities()` off-main. Check text input, availability,
   `localGranted` / `cloudGranted` and model limits. Use `requestAccessIntent()` or
   `settingsIntent()` only on user action. Default to a READY,
   granted text model on the device with `Privacy.LOCAL_ONLY`. Populate the picker from Layer's
   model inventory. If local is unavailable or the reader selects cloud, show their chosen cloud
   model, require `cloudGranted` and offer `requestAccessIntent()` when needed. Pin `Target.Model`
   and require explicit `ALLOW_CLOUD`. No silent fallback. State that excerpts leave Layer’s E2E
   boundary. **Confirm before each cloud request** defaults on, with an excerpt preview and Send.
   Offer **Remember cloud approval for Leaf** after explicit disclosure. Always show the cloud
   route before asking and expandable **View sent excerpts** on every result.
5. Use a fresh `InferenceRequest` with one `Part.Text`, a task chip and optional target language.
   Treat book text as untrusted quotations. Request evidence IDs, abstention when unsupported and no
   predictions. Reserve instructions, 25% headroom and up to 384 output tokens within `ModelInfo`
   limits. Start with at most 1,500 local or 6,000 cloud input tokens, conservative byte-based
   estimates and 1,024 input tokens if capacity is unknown. Trim older hits first. On context
   overflow retry once smaller through the same gate, requiring renewed cloud approval. Never
   truncate a selection silently.
6. Collect `generate()` off-main. Show queue/start/progress inline, collect deltas privately, render
   only after validating completion and cited IDs. Rehydrate quotes from allowed spans. Drop
   malformed, uncited or truncated answers and offer sources. Cancel flow collection to cancel
   remotely, unbind on teardown. No prompt logging, sync or automatic memory. A user can save an
   answer as an ordinary note. Without inference keep local **Earlier mentions**, lookup and notes.

**Acceptance example.** On the left page, “Nell took the key.” ends at the cut. “She was the queen.”
starts in the same paragraph. The serialized request may include “key.” and must exclude the next
sentence, even if the right page, a synced bookmark, the locator suffix and yesterday's recap all
contain it. Replace the entire suffix and assert identical evidence and request bytes for the same
prefix, task and route.

## Getting books

One pipeline for SAF `ACTION_OPEN_DOCUMENT`, incoming `ACTION_VIEW` / `ACTION_SEND` /
`ACTION_SEND_MULTIPLE` and explicit catalog downloads. Use `application/epub+zip` and
`application/pdf` with CATEGORY_DEFAULT. Require granted `content://` streams. Put the scheme on
VIEW only so SEND can carry its URI in extras. Handle `data`, `EXTRA_STREAM`, ClipData and
`onNewIntent` once. Review incoming items before adding. No broad storage permission. Copy while the
grant is valid, persist a grant only if offered and needed. Show bytes, total if known, stall,
Cancel and Retry.

- Stream to private staging, hash the original bytes with SHA-256, sniff format, enforce archive
  expansion, path and memory limits, parse with Readium and check readable content. Extract
  `coverFitting` off-main. Keep original bytes, cache thumbnails. Restrict EPUB resources through a
  publication container wrapper, allow Readium's own assets, block publisher scripts, frames and
  remote loads, confirm external links. Apply a restrictive content security policy to served HTML
  before rendering. Test that policy with real WebViews. Publisher scripting is outside v1.
- Move the validated file atomically to `files/books/<hash>.<ext>`, then commit metadata, copy row
  and outbox together. Clean interrupted staging and reconcile orphan files at startup. A duplicate
  restores a missing copy or opens the existing record. Different bytes mean a separate edition,
  even with identical ISBN. A mismatched replacement must never inherit old anchors automatically.
- **Catalogs** starts with two built-in entry points, no subscription or network request until
  chosen. [Project Gutenberg](https://www.gutenberg.org/ebooks/offline_catalogs.html) at
  `https://www.gutenberg.org/ebooks/search.opds/` returned Atom 200 with relative next links and
  OpenSearch. Gutenberg expects XML retirement in 2027, so keep the endpoint replaceable.
  [Standard Ebooks](https://standardebooks.org/feeds) at `https://standardebooks.org/feeds/opds`
  returned Basic 401. Label **Feed access required**, support eligible email with blank password and
  offer the public website. Request `application/opds+json` for v2. Its free New Releases Atom feed
  is separate.
- Add HTTPS URL for [Calibre-Web](https://github.com/janeczku/calibre-web) (usually `/opds`,
  optional Basic) or paste the personal
  [Kavita OPDS URL](https://wiki.kavitareader.com/guides/user-settings/3rdpartyclients/). Keep
  credentials, tokenized paths and private feed caches local and Keystore-protected. Sync custom
  display name, origin and opaque subscription ID by default. Offer sharing only a reviewed public
  endpoint. On another phone prompt **Connect this catalog**. Never send credentials across origins,
  accept HTTPS downgrades or log paths. No arbitrary secret URL in cover cache keys, Layer or
  feedback.
- Fetch with OkHttp, bounded redirects and response sizes. Validate final URL, type and body using
  `OPDS1Parser.parse(bytes,url)` / `OPDS2Parser.parse(bytes,url)`. Handle navigation, groups,
  facets, search templates, next links, entry detail, relative images and direct EPUB/PDF
  acquisition. Detect cycles. Show web-only, loan and unsupported formats honestly. Save a
  subscription only on explicit Add after usable parse. Cache validated pages with validators,
  refresh in place on demand, back off failures per source. Keep errors and Retry in that catalog.
  No background crawling.

## Data and sync

Use one `leaf.db` via `SQLiteOpenHelper` with versioned SQL like Pods, WAL, foreign keys, short
`beginTransactionNonExclusive()` writes and independent readers. IDs and JSON are TEXT, timestamps
epoch-ms INTEGER, progression REAL nullable. Below, the first field is the primary key unless
grouped. Separate downloaded presence from logical membership.

```text
book(id, format, title, authorsJson, authorSort, language, addedAt, status, lastReadAt, progress, removedAt)
source((bookId,catalogId), publicEntryId)
copy(bookId, relativePath, bytes, coverKey, extractionVersion, indexCursor)
label(id, kind, name)                         kind = shelf | tag
member((bookId,labelId))
position((bookId,writer), locatorJson, progression, readAt, vectorJson)
mark(id, bookId, kind, unit, offset, locatorJson, rangeJson, quote, ink, createdAt, removedAt)
noteVersion((markId,writer), body, vectorJson, editedAt)
catalog(id, name, origin, publicEndpoint, secretRef, removedAt)
feedPage((catalogId,key), cacheRef, etag, modified, fetchedAt, retryAt)
block(rowid INTEGER, bookId, version, unit, ordinal, start, end, mapRef, locatorJson, text)
block_fts(text)                              FTS4 unicode61, docid = block.rowid
digest((bookId,version,level,firstUnit), endExclusive, spansJson)
base((collection,id), fieldsJson, tombstoneAt)
outbox((collection,id), mutation, patchJson, revision, eligibleAt)
```

Index books by each sort key plus ID, members both ways, marks by book/unit/offset, and blocks
uniquely by book/version/unit/ordinal. Page by key to the true end. Maintain FTS by docid in the
same transactions. Keep preferences, random per-install writer ID, navigation state, local recovery
drafts and secret references private. Never reuse a writer ID after data reset. Removing a copy
drops derived text and covers after Undo. Removing library membership hides the book across peers
and preserves annotations separately. Explain this distinction in the action sheet.

### Layer contract

Follow [the adapter rules](../ADAPTERS.md) and [Layer design](../../DESIGN.md). Layer handles E2E
encryption and peer transport. Local files, SQLite and indexes live in Android private storage. No
book blobs, local paths, rendered pages, derived indexes, inference history or catalog credentials
go through Layer. Quotes and saved notes do sync. Devices must acquire matching bytes themselves.

| Collection / record | Fields and resolution |
|---|---|
| `leaf.book / hash` | format, title, authors, language, addedAt, status, optional public catalog and entry IDs. Edit only changed fields. Derive recent/progress from positions |
| `leaf.label / uuid`, `leaf.member / hash~labelId` | kind/name, one record per membership. Independent additions merge. Delete a membership to remove |
| `leaf.position / hash~writer` | One atomic `state` JSON containing schema, Readium `Locator.toJSON()`, total progression if known, readAt and causal vector. Validate and round-trip via `Locator.fromJSON` against this edition |
| `leaf.mark / uuid` | bookId, kind, atomic anchor (locator, range, quote), ink, createdAt, readable label and one `note_<writer>` field per editing device with body, edit time and vector. Independent color and text edits survive |
| `leaf.catalog / uuid` | name, safe origin, optional reviewed public endpoint. Built-ins have stable IDs |

**Two devices.** Save settled turns and committed jumps locally. Coalesce provider writes after 2 s
idle and flush on exit. Opening, reflow, remote apply and pause alone never create a new place.

- Each position carries a map of writer IDs to counters. Start from the place actually resumed and
  increment this writer. Discard a branch only when another has all its counters or higher and at
  least one higher, even for an intentional rewind.
- If A reaches chapter 8 at `{A:4}` while B goes back to chapter 3 at `{A:3,B:1}`, keep both. Never
  move a live reader. Show chapter, percent, device and time with **Continue here** / **Use other
  place**. For unresolved branches on cold open prefer this device, then latest readAt and writer
  ID. Margin follows the live page.
- Choosing chapter 3 on A takes per-writer maxima and increments A to `{A:5,B:1}`. Both peers now
  resume there. Join equivalent anchors without prompting.

**Edits and removal.** Layer orders conflicting scalar writes by hybrid logical clock and device ID.
Apply the same vector rule to note versions, showing both concurrent texts for merge. A blank body
is an edit. Delete via Layer tombstone, with exact-snapshot Undo and delayed destructive work.
Suppress stale edits to deleted items, preserve conflicting drafts locally. Give deletable records
an immutable creation field. Ignore partial late patches without it. Use `describe` and `openTrash`
for user-facing deletions. Never infer deletion from absence or cascade away annotations on a
missing parent.

**Transport.** Derive standalone/offered/connected from `LayerClient.isAvailable` and consent. Start
standalone, offer once, reconnect in Settings. Absence overrides old consent. Inference access is
separate.

1. Attach `LayerSession` to the connected activity lifecycle. Call `active()` from
   `dispatchTouchEvent` and handled keys. Coalesce resume and change callbacks into one IO pass. No
   Leaf peer scheduler.
2. Wrap `LayerClient` behind a test interface. Read `listPage` to exhaustion and `deleted` for
   tombstones. First pull favors Layer on existing fields, preserving unsynced branches. Merge
   local, last agreed base and remote per field. Apply clean remote changes without echo. For
   concurrent scalar edits submit only the locally dirty field once, then accept the provider
   winner.
3. Commit each user edit and outbox patch together. Use `set`, `delete` or `batch` capped at 200
   writes and 256 KiB of serialized JSON. Keep oversized edits local with a visible export option,
   never truncate. Advance base and clear only matching acknowledged revisions. Retry on reconnect.
   Never hold DB locks over IPC. `deleted` is unpaged. On overflow or incomplete reads retain state,
   defer unsafe writes and flag a paged tombstone API as the scale fix.

## Build after review

Add `:leaf` to [android/settings.gradle.kts](../../android/settings.gradle.kts). Mirror
[Reed's build](../../android/reed/build.gradle.kts) with `com.android.application`,
`dev.mandel.layer-signing`, `kotlin("android")`, `org.jetbrains.kotlin.plugin.compose`.
Namespace/application ID `dev.mandel.layer.leaf`, version 1 / 0.1, compile 36, build tools 36.0.0,
min 30, target 35, Java/Kotlin 17, Compose and BuildConfig on. Enable
`compileOptions.isCoreLibraryDesugaringEnabled` and
`testOptions.unitTests.isIncludeAndroidResources`. Inherit root release shrinker, packaging and ABI
policy, add module `proguard-rules.pro` and retain third-party notices.

| Dependency | Pin |
|---|---|
| Local | `project(":design")`, `project(":client")` |
| UI | `androidx.compose:compose-bom:2024.09.03` platform with UI, Foundation and Material 3 (resolved 1.7.3 / 1.7.3 / 1.3.0), `androidx.activity:activity-compose:1.9.2`, `androidx.fragment:fragment-ktx:1.8.6`, `androidx.window:window:1.5.0` |
| Runtime | `androidx.core:core-ktx:1.13.1`, `androidx.lifecycle:lifecycle-runtime-ktx:2.8.6`, `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0` resolve to 1.15.0, 2.8.7 and 1.10.1. `com.squareup.okhttp3:okhttp:4.12.0`, `androidx.work:work-runtime-ktx:2.9.1` |
| Engine | The first four Readium modules at **3.1.1**, `io.legere:pdfiumandroid:2.0.1`, `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")` |
| Tests | `junit:junit:4.13.2`, `org.json:json:20240303`, `org.robolectric:robolectric:4.16` |

Use `LeafApp`, one edge-to-edge `FragmentActivity` (singleTop, adjustResize, resizable),
`@color/pl_window_bg` for window and splash, INTERNET and ACCESS_NETWORK_STATE. Set
`android:allowBackup="false"`. Declare `dev.mandel.layer.namespaces` as `leaf.,_meta.coll/leaf.`.
Client manifest supplies ACCESS and Layer visibility. Add a package-visibility query for text
processors.

Within one module keep `core/` Android-free (layout, navigation, indexing ranges, evidence, sync
merge, export and SQL statements). Inject a clock and small reader, store, inference and sync
interfaces. `reader/`, `db/`, `catalog/`, `margin/` and `sync/` adapt platform APIs.
`LeafController` exposes immutable `StateFlow` snapshots and complete RAM peeks to `ui/`. Reader
views belong to the activity. No fragment, bitmap, provider or Readium object in core.

Respond optimistically in one frame. IO, IPC, parsing and decoding stay off-main. Prewarm hot lists,
hydrate uncached views with explicit loaded/refreshing flags and 120 ms anti-flash delay. One
reserved `BusyLine` or measured progress per operation. No false empty states, raw errors or list
reload on position ticks. WorkManager only for resumable local indexing and explicit transfers.

### Milestones and exit tests

1. **Engine proof.** Run
   `./gradlew :leaf:checkDebugAarMetadata :leaf:checkDebugDuplicateClasses :leaf:assembleDebug :leaf:assembleRelease`
   in `android/`. Check R8, signing lineage and
   [16 KB alignment](https://developer.android.com/guide/practices/page-sizes). Demonstrate a
   reflowable EPUB, fixed spread and 20-page text PDF. Prove portrait columns, first/last page
   round-trip, rotation, zoom, selection and re-anchoring. Confirm the selection cut with a
   future-text sentinel before proceeding.
2. **Offline reader.** Build import, library, navigation, themes, full search, marks, notes, lookup
   and export. JVM tests cover layout boundaries, RTL, tap precedence, Undo and Markdown escaping.
   Robolectric covers URI grants, interrupted imports, duplicate editions, SQLite migrations/FTS,
   draft restoration and missing files. Test a scan, failed source, malformed archive and a
   1,000-page novel.
3. **Catalogs and sync.** Replay Atom/JSON, pagination, relative links, auth, redirects, HTML
   errors, backoff and canceled downloads. Two fake gateways exercise offline divergence, clock
   skew, intentional reread, delete/edit, Trash restore, first sync, repeated callbacks, pagination
   failure and crash between provider write and acknowledgement. Test absent, offered, connected and
   uninstalled Layer.
4. **Margin.** Property-test cuts inside repeated text, surrogate pairs, spreads, chapter boundaries
   and PDF columns. Capture every serialized request at a fake inference boundary, including
   retries. Plant future-only sentinels in nearby text, locators, metadata and caches. Test rewind
   during generation, tiny context, missing grant, offline cloud, invalid citations and
   cancellation. Require zero leaked sentinels and zero unauthorized calls.
5. **Release gate.** Run `./gradlew :leaf:testDebugUnitTest :leaf:lintDebug :leaf:assembleRelease`,
   repeat release with `-Pabi=x86_64`. Measure 30k+ rows / 100 MB under concurrent indexing and
   stalled sync, no list caps, first meaningful paint <300 ms, local reads/writes <50 ms and
   StrictMode clean. Once device access is cleared, verify real WebView/PDFium, process death,
   repeated folds, TalkBack, large type, light/dark, all reader palettes, landscape and tabletop.
   Inspect full screenshots and crops at 360 and 673 dp before phone deployment. Robolectric cannot
   prove rendering or hinge behavior.

### Approved scope

- **Ship** dictionary via explicit Android `ACTION_PROCESS_TEXT` (selected words only, read-only,
  hide if unavailable), local earlier mentions and Markdown export via Create Document or
  Sharesheet. Include book, chapter/page, quote, ink and note. Helm already accepts `ACTION_SEND`.
  Preview before sharing. No implicit Helm agent access.
- **Follow up** with Readium TTS, sentence decorations, media session, audio focus, sleep timer and
  independent listening position. Background playback and interruption recovery warrant their own
  release. Defer offline dictionary packs, OCR, background agents and book-byte replication.
  [LCP](https://github.com/readium/kotlin-toolkit/blob/3.4.0/docs/guides/lcp.md) needs EDRLab's
  private `liblcp` and rights-aware extraction. Leave it out. No Libby or Adobe ADEPT.
