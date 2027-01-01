# Helm Spatial Navigation & Workspace Design (Model C)

This document specifies Helm's 3-column spatial navigation architecture (**Model C: `Context | Active | Detail`**) implementing [UX_MANIFESTO.md §15](UX_MANIFESTO.md#15-spatial-navigation-discipline).

## 1. Three Semantic Columns

Every screen in Helm belongs to exactly one semantic column:

| Column | Role | Destinations |
|---|---|---|
| **Context** | Persistent top-level browser | `Home` (`Chats`, `Routines`, `Skills`, search, filters) |
| **Active** | Primary working entity | `Dashboard` (at rest when nothing is selected), `Chat(rootId)`, `Routine(id)`, `Watch(chatId, id)`, `Result(job, id)`, `Skill(slug)`, `NewSkill(draftId)`, `Settings` |
| **Detail** | Secondary inspector / sub-view owned by Active | Under `Chat`: `Board`, `Worker(chatId)`, `Files(folder)`, `Call`, `Browser`, `Tasks`, `Watches`, `Plan`, `Info`, `SideChats`, `SideThread`, `Screen`, `Artifact`. Under `Routine`: `Trigger(id)`, `Playbook`, `File(path)`, `NewFile`. |

### The One Navigation Rule

**What a list row opens is a destination, and Back returns to the row in one step.** That holds however deep the destination is: a handoff in an agent's screen, opened from the Deck, goes back to the Deck and not through the agent, the board and the chat. Two exceptions:

- A **notification** has no row to return to, so Back goes up through what its page belongs to.
- **Sheets** are for picking something (a model, files, a voice) and for a glance (Runtime, why a watch stopped). Nothing a row opens is a sheet. `UiGrammarTest` has the list of files that may have one.

The same thing can be both by itself and beside its owner, with the same content: a watch is `Watch` from Home or the Deck and in `Watches` beside its chat; a run is `Result` from Home or the Deck and `Trigger` beside its routine. By itself it links to its owner (**Open chat**, **Open routine**).

### Window Projection

Navigation state is completely posture-free. Layout projects the exact same state onto the available window:

| State | Unfolded (`>= 664 dp` & `>= 480 dp` height) | Folded / Compact (`< 664 dp`) | Tabletop (horizontal hinge) |
|---|---|---|---|
| At rest (`open == null`) | `[ Home \| Dashboard ]` | `Home` | `Dashboard` above, `Home` below |
| Active only (`detail == null`) | `[ Home \| Active ]` | `Active` | `Home` above, `Active` below |
| Detail open (`detail != null`) | `[ Active \| Detail ]` *(Home collapsed)* | `Detail` *(deepest)* | `Detail` above, `Active` below *(editor stays below hinge)* |

## 2. Chrome & Control Contract

Three controls have distinct, non-overlapping meanings:

| Control | Placement | Effect |
|---|---|---|
| **`<` Up** | Top-left of Detail (when `detail.up != null`, or always when folded) | Pops exactly one Detail level (`detail = detail.up`). When unfolded at Detail root (`detail.up == null`), show only `⇥` Collapse so two adjacent buttons never do the exact same thing. |
| **`⇥` Collapse Detail** | Top-left of Detail (unfolded) | `closeDetail()` — clears entire Detail chain and re-expands Home Context (`[ Home \| Active ]`). Never consumes `cameFrom`. Active has no leading control while Detail is open. |
| **System Back** | Decided at the root, for the deepest pane | Dismisses IME / dialog / full-screen viewer / local edit mode / an open swipe tray → leaves, if this Detail is the one the owner came in at → `detail.up` → closes Detail → `cameFrom` return slot → rest (`open = null`) → Home search, filters, tab → exit. A pane registers for Back only while something transient is open in it. Home's search beside an open destination waits its turn. |

### Divider & Geometry Rules
- Defaults: `[ Home | Dashboard ]` and `[ Active | Detail ]` are **50/50** (on the crease when there is one), `[ Home | Active ]` is **38/62**. The divider is a `1 dp` `outlineVariant` line with a centered `4 × 36 dp` grip.
- On a continuous display, the owner may freely resize within readable minimums (`max(35%, 240 dp)`), and double-tap the grip to go back to that divider's own default. Released within `12 dp` of a flat crease, it goes to the crease.
- Either lane can also be pushed out past its own edge. Under its minimum it keeps its minimum width and slides out under the finger. Let go under 55% of the minimum, or thrown outward, it goes. Otherwise, or thrown back, it returns to its minimum. A haptic marks the threshold each way.
- **Home** is then hidden, and the header's button brings it back as wide as it was.
- **Detail** is then closed, as by `⇥`. While it goes out, Home comes in from the left on the same strip as when Detail closes otherwise. With Home hidden, Active takes the room. It's closed only once it's out of sight, so nothing slides again. With an unsaved edit, it returns to its minimum while **Discard changes?** asks. The drag counts only for the Detail it began on.
- Home's and Detail's widths are two separate preferences. Clamp both to the readable minimums without overwriting either, and write one only when the divider has settled. Only `0` hides Home. Detail never keeps a `0`, and reopens at its last readable width.
- The divider's target is `48 × 72 dp`, but only `8 dp` to either side of the line takes a touch outright. In the rest, taps, holds and scrolls stay the content's, and a sideways drag nobody else wants moves the divider. TalkBack gets the same as actions.
- On a separating/obstructing hinge and in tabletop, the split is fixed at the hinge, and nothing can be pushed out.
- **Resizing never changes navigation.** Anywhere within the readable widths, letting go or throwing the divider only resizes. Closing Detail takes a push past its minimum.

### Motion
- When Detail opens or closes beside the same Active, `[ Home | Active | Detail ]` moves as one opaque strip for `240 ms` (`LayerMotion.Spatial`). Home and Detail only move. Active also changes width.
- Everything else changes places at once: compact and tabletop layouts, fixed hinges, a hidden Home, drilling inside Detail, another Active, restoration, discarding an edit, and anything under a full-screen viewer.
- Active is composed once throughout, and a pane on its way out is drawn from the navigation it had. It takes no touch, focus, accessibility or Back, and its saved state is dropped only when it's out of sight.
- **Predictive Back** drives the same strip from a Detail root, where the strip exists, no editor is dirty, and Back would close the Detail rather than leave (`backClosesDetail`). Navigation changes only when the swipe is completed. Cancelled, the strip goes back.

## 3. Bottom Context Expandables (Zero Auto-Open)

Background runtime events (**swarms, live screens, live previews, background tasks, sync**) **never** call `navigate(...)` or move panes. They light the [Dock](VISUAL_LANGUAGE.md#dock) above the chat composer: the lead item on the bar, the rest in the tray its toggle opens. Only what's live is there, and the browser for as long as the chat has a tab.

| Item | Opens in Detail | Notes |
|---|---|---|
| `2 working · 1 queued` | `Board` | While any agent runs or is queued |
| `Browser · example.org` / `Browser · N tabs` | `Browser(sourceChatId)` | Stays while the chat has open or sleeping tabs, also after a run and a restart. Which tab shows is the browser's own state and not part of the destination: a tapped card's, then a handoff not seen yet, then the last one viewed, then the last one used. A handoff that arrives while the pane is open doesn't change the tab. |
| `Screen live` | `Screen(sourceChatId)` | Follows new sessions of the same chat. If multiple screens exist, opens `Board` |
| `Transcode · 12m` / `Live :8137` / `N tasks` | `Tasks(sourceChatId, focusedId)` | One item for background Linux tasks and previews. Shows elapsed time, live log tails, **Stop**, preview expiry, **Open in browser**, **Close preview** and recent exits. |
| `Watch · …` / `N watches` | `Watches(sourceChatId)` | Everything the chat watches, each with its checks, **Renew**, **Go live** and stop |
| `1/3 · Find flights` | `Plan(sourceChatId)` | The steps, and **Clear** while the chat is idle |

- **Unfolded:** Tapping an item opens that Detail root (collapsing Home) and highlights the item in `surfaceContainerHigh`. Tapping a highlighted item collapses Detail; tapping a different one replaces Detail.
- **Folded:** Tapping an item pushes full-screen Detail over the chat.
- An item that was live while its Detail was open stays until that Detail closes, so `"Last screen"` / `"Cedar Dental · Ended"` remains coherent. Something already over, opened from elsewhere, never enters the dock.
- The open tray takes Back first, and only while it's open.

**Finished and parked things** are at the top of `Files`, each only when there's something: `Agents & board`, `Browser` (with **Close all** unless a tab is in use by a run, waits for the owner or is under their control), `Plan`, `Tasks`, and `Calls` (under way, and those that were answered). `Call`, `Browser`, `Tasks` and `Plan` opened there have `up = Files`, so Back returns to it. `Board` has no `up`, so Back from it closes Detail. Receipts in the thread open `Board` and `Call`, and tab cards open `Browser`, with nothing above them. A tab card is a link and not a toggle: with the browser already open it only changes the tab.

## 4. Typed Navigation State (`Nav.kt`)

Detail is typed by its owning Active destination, and each Detail carries both its navigation ancestry (`up`) and explicit `sourceChatId` ownership so illegal combinations (a Trigger beside a Chat, Detail without Active, or ambiguous worker ownership) cannot be constructed:

```kotlin
internal data class Nav(
    val home: HomeTab = HomeTab.CHATS,
    val open: Open? = null, // null = at rest (Dashboard on unfolded Fold)
) : Serializable

/** Bounded single return target for cross-Active links (never an unbounded history). */
internal data class Open(
    val active: ActiveDest,
    val cameFrom: ActiveDest? = null,
    val entry: DetailDest? = null, // the detail the owner went straight to; Back from it leaves active
    val cameFromEntry: DetailDest? = null, // the same for cameFrom
) : Serializable

internal sealed interface ActiveDest : Serializable {
    val detail: DetailDest?

    data class Chat(
        val rootId: String,
        override val detail: ChatDetail? = null,
        val replyToTriggerId: String? = null, // explicit trigger continuation target
    ) : ActiveDest

    data class Routine(val id: String, override val detail: RoutineDetail? = null) : ActiveDest
    data class Watch(val chatId: String, val id: String) : ActiveDest { override val detail get() = null }
    data class Result(val job: String, val id: String) : ActiveDest { override val detail get() = null }
    data class Skill(val slug: String) : ActiveDest { override val detail get() = null }
    data class NewSkill(val draftId: String) : ActiveDest { override val detail get() = null }
    data object Settings : ActiveDest { override val detail get() = null }
}

internal sealed interface DetailDest : Serializable { val up: DetailDest? }

internal sealed interface ChatDetail : DetailDest {
    override val up: ChatDetail?

    sealed interface OpensArtifact : ChatDetail
    sealed interface OpensScreen : ChatDetail
    sealed interface OpensSide : ChatDetail

    data object Board : OpensScreen { override val up: ChatDetail? get() = null }
    data class Worker(val chatId: String) : OpensArtifact, OpensScreen, OpensSide {
        override val up: ChatDetail get() = Board
    }
    /** folder == null is Files overview; "" is /work/<rootId>; otherwise relative subfolder. */
    data class Files(val folder: String? = null) : OpensArtifact {
        override val up: Files? get() = when {
            folder == null -> null
            folder.isEmpty() -> Files()
            else -> Files(folder.substringBeforeLast('/', ""))
        }
    }
    data class Tasks(
        val sourceChatId: String,
        val focusedId: String? = null,
        override val up: Files? = null,
    ) : ChatDetail
    data object Info : ChatDetail { override val up: ChatDetail? get() = null }
    data class Watches(val sourceChatId: String) : ChatDetail { override val up: ChatDetail? get() = null }
    data class Plan(val sourceChatId: String, override val up: Files? = null) : ChatDetail
    data class SideChats(val sourceChatId: String, override val up: Worker? = null) : OpensSide
    data class SideThread(
        val sourceChatId: String,
        val threadId: String,
        override val up: OpensSide? = null,
    ) : OpensArtifact, OpensScreen
    data class Screen(
        val sourceChatId: String,
        val sessionId: Long? = null, // null = whichever session the chat has now
        override val up: OpensScreen? = null,
    ) : ChatDetail
    data class Artifact(
        val target: ArtifactTarget,
        override val up: OpensArtifact? = null,
    ) : ChatDetail
}

internal sealed interface RoutineDetail : DetailDest {
    override val up: RoutineDetail? get() = null
    data class Trigger(val id: String) : RoutineDetail
    data object Playbook : RoutineDetail
    data class File(val path: String) : RoutineDetail
    data object NewFile : RoutineDetail
}
```

### Pure Reducer Operations (zero posture parameters)

| Operation | Behavior |
|---|---|
| `selectHome(tab)` | Updates `home` tab only. |
| `open(dest)` | Home/Dashboard selection; sets `Open(dest, entry = dest.detail)`, with no `cameFrom`. |
| `deepLink(dest)` | Notification or other outside link; sets `Open(dest)` with no `entry`, so Back steps through the parents. `routineLink(job, run)` is the only place that pairs a routine with one of its runs. |
| `follow(dest)` | Cross-Active link (e.g. `Trigger → Open chat`, `Files → Routine`); saves current `active` and its `entry` in `cameFrom` and `cameFromEntry`, or consumes `cameFrom` when jumping back to it. |
| `replace(dest)` | Sideways, as from a new skill to the saved one: swaps `active` and keeps `cameFrom`. |
| `showDetail(detail)` | Replaces `active.detail` on the current Active. `entry` stays only while it's still on the way back, in `detail`'s own chain. |
| `closeDetail()` | Clears `active.detail = null` and `entry` (preserves `cameFrom`). |
| `leave()` | Out of `active`, whatever detail it has, to `cameFrom` or to rest. Deleting a routine does this. |
| `back(): Nav?` | `leave()` with no detail or at `entry`, otherwise pops to `detail.up`. At rest, `null`. |

## 5. Edge Cases & Implementation Invariants

1. **Two simultaneously visible chats (`[ Coordinator | @worker ]`):**
   - `Board → Worker` opens inside Detail while Coordinator stays Active on the Left.
   - Pin/load all chat IDs referenced by the current destination chain independently (`store.shown` must protect every visible chat from eviction, not just a single `chatId`).
   - Provide `LocalOpenArtifact` and `LocalSideChat` **per column** scoped to that column's `sourceChatId` so quoting a worker message or opening a worker artifact attaches to the worker, never the coordinator.
   - Preserve the three separate draft stores: Coordinator (`agent.drafts[chatId]`), Board broadcast (`BoardDrafts["board/$rootId"]`), and Worker direct instruction (`BoardDrafts["direct/$workerId"]`).
   - Selecting the coordinator from Board reveals/focuses Active rather than mounting a duplicate coordinator `ChatPane` in Detail.
2. **Stable entity-keyed saved state:**
   - Key `SaveableStateHolder` entries purely by entity identity (`chat/{rootId}`, `worker/{rootId}/{workerId}`, `board/{rootId}`, `files/{sourceChatId}/{folder}`, `side/{sourceChatId}/{threadId}`, `artifact/{sourceChatId}/{targetId}`, `routine/{id}/file/{path}`), never by posture, column, or split fraction.
   - Clear non-chat entity state once absent from `active`, its `detail` chain, and `cameFrom`.
3. **Single dirty-editor guard at the navigation boundary:**
   - Route every owner navigation intent (Home tap, pill tap, `⇥`, pushing Detail out, Back, notification, share) through one dispatcher that checks whether an active dirty editor (`Skill`, `NewSkill`, `RoutineDetail.Playbook`, `RoutineDetail.File`, `NewFile`) is being exited, holds the pending intent across confirmation, and commits cleanly once confirmed. Folding and resizing never trigger discard prompts.
4. **Deep links & notifications:**
   - Every deep link goes through `deepLink`, which sets exact parents with `cameFrom = null` and `entry = null`:
     - Chat finished/notice → `Chat(rootId)`
     - Board notification → `Chat(rootId, Board)`
     - Worker notification → `Chat(rootId, Worker(workerId))`
     - Trigger notification → `Routine(jobId, Trigger(triggerId))`
     - `openedByOwner` (one-shot, dropped on next owner nav or missing run) → `Chat(rootId, Screen(chatId))`
5. **Endings stay put:**
   - When a live screen ends, `Screen(sourceChatId)` is titled `"Last screen"` and keeps the last captured picture (`left-<pictureAt>`), with `"Resumes on next step"`. While a run has no screen yet it's `"Screen"`, `"Waiting for screen…"`. It shows the chat's next screen session by itself once one starts; a `Screen` bound to an older `sessionId` lets go of it and follows too. Expired previews, removed workers, or deleted artifacts render `"No longer available"` until the owner leaves.
6. **Virtual display sizing:**
   - `agent.stage` always computes from the Detail pane bounds (even while Detail is closed) so a newly launched screen starts at the exact right aspect ratio.
7. **Reserved seam for Phase 5 — Artifact inline comments:**
   - Markdown/text/code/"View source" Artifact review comments persist while pending in a device-local `artifact_comments` SQLite table (`id, chat_id, target, fingerprint, block, occurrence, quote, comment, created_at`), anchored by visible block + whitespace-insensitive match, with edge badges (and `"From an earlier version"` fallback if the file SHA-256 changes). Generalize `SideToolbar` / `SelectionClipboard` to add `Comment`. Supporting **Send right away** (defaults off) and **Send review** delivers formatted comments via `How.AFTER` / `sendDirectInstruction` without touching the chat composer draft, then deletes the pending rows (the chat message is the permanent record).

## 6. Routines

Home's Routines has five sections, each hidden when it's empty. A routine is in one of them.

| Section | What's in it |
|---|---|
| **Needs you** | Proposals, questions, failed runs (**Retry** on the row), routines that are blocked or paused themselves, handoffs that a routine caused, watches that failed or expired, and delivery issues (**Dismiss** on the row when there's no chat to open). A stuck routine and its failed run are one row. Handoffs of ordinary chats stay in Chats. |
| **Active** | `Next <time> · <last outcome>` or `On notification · <last outcome>`. What runs now is first, with **Stop**, then what's due next, then what listens. The last runs are drawn only when one of the last 8 failed or was missed. |
| **Watching for chats** | `<status> · <chat>`, the first to expire first. |
| **Paused** | Folded, with a count. Open by itself when nothing is active or watching, as after **Pause all**. |
| **Ended** | Folded, with a count. `Ended <date> · <last outcome>`, newest first. A one-time routine that failed is here once its failure is dismissed. |

- **Search** filters the same sections, with Paused and Ended unfolded, and adds **Results**: every run that matches, also of deleted routines, 20 at a time. There's no run log outside of search.
- The dock has **New routine**, which goes to the new chat composer, and **Pause all routines**, which asks first since it discards unanswered proposals and queued notifications.
- On an unfolded Fold, the row of what's open beside the list is highlighted, here and in Skills.

`Routine` has its status, its runs, **Setup** and **Workspace**, in that order. Every run opens its own page, `Trigger(id)`. Only failures in a row unfold in place. A run without a trigger shows what the run log has. While it runs, the card has **Stop run** and the menu **Stop & pause**. A deleted routine still shows the runs it left.

## 7. Acceptance Test Scenario

> Coordinator chat has an unsent draft → tap `Board` → tap `@worker` and type an unsent direct instruction → open worker `SideChat` → open worker `Artifact` → resize divider → fold → unfold → press Back step-by-step through every level → tap `⇥` Collapse Detail.

Both drafts survive untouched, every Back step restores the exact parent and scroll position, and no background swarm/screen/preview/sync event moves a pane.
