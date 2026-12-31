# Scroll · Release verification

The signed x86_64 release ran on API 37 in a temporary user on `emulator-5590`. The installed APK matched the verified artifact byte for byte by SHA-256. The cover used 1080 × 2400 at 480 dpi. The open layout used 1766 × 2208 at 420 dpi. These are window-size overrides on the same virtual device.

| View | 360 dp cover | 673 dp open |
| --- | --- | --- |
| Light | [Feed](cover-light-feed.png) · [Saved search](cover-light-saved.png) · [Accounts](cover-light-accounts.png) | [Thread](open-light-thread.png) · [Saved](open-light-saved.png) · [Accounts](open-light-accounts.png) |
| Dark | [Feed](cover-dark-feed.png) · [Saved](cover-dark-saved.png) · [Accounts](cover-dark-accounts.png) | [Thread](open-dark-thread.png) · [Saved](open-dark-saved.png) |
| Reader | [Light](cover-light-reader.png) · [Dark](cover-dark-reader.png) · [Pan at 2.5×](cover-dark-pan.png) | [Light](open-light-reader.png) · [Dark](open-dark-reader.png) · [Zoom](open-dark-zoom.png) |
| Pixel Launcher | [Vellum](launcher.png) · [Themed light](launcher-themed-light.png) · [Themed dark](launcher-themed-dark.png) | [Original comparison](../scroll-icon-sheet.png) |

The profile contained 660 synthetic posts and 659 saves. A debug install seeded the private SQLite database and media cache before upgrading to the signed release. No fixture entry point ships in Scroll. The image, author text, OCR and saved explanation are fixtures. The [archive-only hit](archive-651.png) searches for “basalt” in persisted OCR for post 651, outside the first 100 timeline rows.

## Builds

- The original 32 Reed tests passed. The Scroll suite passed 49 tests, including paged import, removal markers, partial access, interruption, stale acknowledgements, maximum position, archive pagination, UI and Fold cases. A local HTTP interceptor covered Bluesky login, likes, reposts, follows, undo operations, replies and logout.
- The client passed 21 tests and Layer passed 237. `:app:assembleDebug` succeeded after rebuilding the Go bindings. The Go race suite passed for `./access ./feedback ./mobile`.
- `:scroll:lintDebug` completed with 0 errors and 12 warnings about dependency versions, target API, backup configuration and the mipmap qualifier. The shared lint analyzer also logged Kotlin 2.3 versus 2.0 metadata diagnostics.
- The two `:scroll:assembleRelease` runs used `-Pabi=x86_64` and `-Pabi=arm64-v8a`. Both passed v3 verification against the [Layer signing certificate](../../signing.md), `zipalign -c -P 16 4`, and ELF checks of all native LOAD segments. R8 markers are present in DEX and the mapping files. Verified outputs and maps are local under `android/scroll/build/verified/`.

| APK | SHA-256 |
| --- | --- |
| `scroll-arm64-v8a.apk` | `287d0384eb833d9b01fcb3ecec93b9f5bc562530d9b6d16cf5bdfff582909339` |
| `scroll-x86_64.apk` | `ff6b93d2961276b44fb3ed11b928f2058edab0b0d215803e4a88645ae53f37e0` |

## Behavior and limits

- At 599 dp the reader stayed stacked. At 600 dp it split. The feed stayed single-pane at 663 dp and split at 664 dp. Landscape, source switching, [profile](profile.png), [removal](removed.png) and [Undo](undo.png) were also checked. The launcher screenshots use Pixel's app drawer and its Minimal style. A low-storage cache eviction in the temporary profile exposed a blank tile during testing. The final build offers **Retry image** and still displays the archived OCR result.
- X loaded its live sign-in UI on the [cover](x-cover.png) and [open display](x-open.png) in one process. No credentials were entered. Live authenticated reads and writes, actual recognition and inference on supported hardware, and signed-in companion sync remain unverified. The isolated Layer install was unjoined. No physical device was used.
- The emulator reported **1,150 ms** for the cold activity launch. During six alternating vertical swipes, Android's frame summary recorded 226 frames, 113 janky, with **26 ms median and 65 ms p95**. In the 120 retained unflagged samples, the UI-thread interval from `HandleInputStart` to `SyncQueued` measured 1.3 ms median and 5.0 ms p95. That interval excludes input queueing and display latency. The 16 ms end-to-end goal and 300 ms cold-start goal remain open. The trace, frame data, startup log and additional screenshots are in `/tmp/scroll-proofs/` on the build host.
- A host SQLite stress run used the same schema, 30,679 saved posts, a 122 MiB database and concurrent metadata writes. Median time across 12 runs was 0.09 ms for the first 60 rows and 318 ms for a rare OCR substring near the end of the archive. Search runs on IO. Worst-case substring search still scans the archive. These figures exclude Android rendering and decoding.

## Retirement gate

Keep Reed installed until real saved keys reconcile and any local-only data has been accounted for. Scroll requests read-only access to `reed.saved/` and `reed.position/` from **Accounts → Import from Reed** when access is missing. It owns only the Scroll namespaces. The migration tests use a fake provider, including 550 records, access denial, failed pages, interrupted saves, second-device imports after removal and non-regressing device positions. A live multi-device reconciliation still needs a joined Layer installation. App-private sessions, unsynced bookmarks and exact scroll offsets do not cross package boundaries. Existing Reed attachment queues should be checked before deploying the new capture allowlist.
