# Leaf

Android reader for DRM-free EPUB and PDF. See the [approved design](../../docs/proposals/ereader.md).
The application ID is `dev.mandel.layer.leaf`. Build from `android/` with the suite SDK and signing setup.

```sh
./gradlew --max-workers=4 :leaf:checkDebugAarMetadata :leaf:checkDebugDuplicateClasses \
    :leaf:assembleDebug :leaf:testDebugUnitTest :leaf:lintDebug :leaf:assembleRelease
./leaf/verify-release.sh arm64-v8a
./gradlew --max-workers=4 -Pabi=x86_64 :leaf:assembleRelease
./leaf/verify-release.sh x86_64
```

The second build replaces the normal Gradle output. The verification script checks the APK
signature, 16 KB ZIP and ELF alignment, packaged ABI and Readium service identities in
the R8 mapping. Readium registers services by simple class name. If two interfaces shrink
to the same name, a book can import successfully but fail to open. The script copies each result into
`leaf/build/verified/`. It needs SDK build tools 36.0.0, unzip, readelf and sha256sum.

## Implementation notes

- `LeafDb` stores each logical record with its last agreed fields and pending revision. Shelf and
  tag membership keys combine the edition digest and a digest of the label. A leading # marks
  tags. Note versions live on the mark. The local copy table and FTS index never go to Layer.
  Files match by SHA-256. To recover a missing copy, locate the matching file or acquire it
  again from Catalogs. Layer Trash restores records. Local copy removal is separate.
- `Reader` hosts a fresh navigator fragment when switching between one and two leaves.
  EPUB jumps (including search preview and Return) also start a fresh pager at the requested
  locator. Readium 3.1.1 can otherwise load a locator on a page whose view has been destroyed.
  The PDF adapter renders bounded page bitmaps, with native text rectangles and Compose zoom.
  PDF search scans pages incrementally. EPUB search uses the publication service.
- EPUB typography defaults to the publisher. Changing the palette, size, margins or spread
  preserves it. Choosing a typeface, line height, alignment or hyphenation enables Readium's
  advanced settings. Reset layout restores the defaults. A standalone `img.cover` spans
  both columns in paged mode.
- Hold an EPUB image to view it across the window. Pinch or double-tap to zoom, drag to pan,
  and hold again or use Back to close. The reader stays mounted. Only image resources in the
  local publication, inline SVG and image data URIs are eligible. AndroidSVG has no external
  resolver. Encoded images are limited to 32 MiB (4 MiB for SVG and inline data). Large rasters
  are subsampled when their decoded size exceeds the bitmap budget.
- `Boundary` freezes the live EPUB range before selection closes. Page-only context stops before
  the first visible text run. Selection context keeps up to 65,536 preceding UTF-16 units in
  the current resource. Ambiguous spine references disable Ask. PDF includes only complete prior
  pages and the exact selected text when available. The current unit never enters the FTS query.
- Earlier units are indexed on demand, newest first. Each unit commits independently. Recap
  samples eligible units at regular intervals. Who uses first and recent matching blocks. Both
  default to local quotations. Only tapping the generated action invokes Layer inference.
  Source-number validation checks citation references. A model can still make false statements
  or reveal knowledge acquired outside the supplied excerpts.
- Imports and indexing run in-process. On interruption, restart the import or reopen Margin
  to continue from the last indexed unit. Unsaved note drafts last for the open book session.
  Catalog connections and cached feeds are device-local and Keystore-protected. Only reviewed
  public URLs with common feed paths can be shared.
- The host scale test writes 60,000 text blocks across 1,000 units while provider IPC is stalled.
  It measures concurrent library reads and position writes. It does not measure Android startup,
  frame timing or a 60,000-title library.

## Live acceptance pass

Use an isolated device only after coordinating access. Test the minified builds as well as debug.

1. Import a multi-chapter reflowable EPUB, a fixed-layout EPUB, a 20-page text PDF and a scan.
   Exercise incoming shares, duplicate import, cancellation, missing copies and mismatched editions.
   In particular, open Gutenberg's illustrated *Pride and Prejudice* at the cover, jump to
   Chapter I from Contents, Return, then repeat and choose Read here.
2. Inspect screenshots at 360 and 673 dp, tall portrait, landscape, book and tabletop postures,
   all four palettes, large type and TalkBack. Check actual ReadiumCSS columns, fold clearance,
   right-leaf selections and the return anchor after repeated resizes. Hold an illustration in
   each column, zoom and pan to all edges, then close by long press and by Back. Check that the
   same text remains visible, and that short link taps, swipes and text selection still work.
   Test external links and confirm publisher scripts and remote resources stay blocked.
   For the illustrated EPUB check, use `Childhoods-Pocket.epub` with **Reset layout** first.
   A saved Start alignment enables Readium's advanced settings. Check the centered cover,
   stanza spacing in *The Voice of Spring* and both columns of *Nursery Rhymes* in Paper,
   Sepia and Dark. In Pictures, hold the wolf, pinch and pan, then dismiss. Compare the
   reading area before and after dismissal, excluding system bars. A short tap on the same
   image should open *Little Red Riding-Hood*.
3. Exercise native page rendering, first and last spreads, rotation, zoom, text selection,
   rectangles and reattachment. Verify search preview, Return, Read here and volume controls.
4. Put a unique future sentence immediately after a selection and on the facing page. Verify the
   displayed excerpts and provider input with a controlled model. Rewind, fold, background and
   cancel. Exercise local-only, cloud-only, denied access, both confirmation settings and revocation.
5. Check live feeds, auth and redirects. Use two connected Layer installations for conflicting
   positions, notes, delete and restore. Repeat with one device offline. Measure StrictMode,
   cold start, memory and process recreation with release-sized libraries.
