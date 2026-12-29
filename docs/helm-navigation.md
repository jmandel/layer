# Helm Spatial Navigation & Workspace Design (Model C)

This document specifies Helm's 3-column spatial navigation architecture (**Model C: `Context | Active | Detail`**) implementing [UX_MANIFESTO.md §15](UX_MANIFESTO.md#15-spatial-navigation-discipline).

## 1. Three Semantic Columns

Every screen in Helm belongs to exactly one semantic column:

| Column | Role | Destinations |
|---|---|---|
| **Context** | Persistent top-level browser | `Home` (`Chats`, `Routines`, `Skills`, search, filters) |
| **Active** | Primary working entity | `Dashboard` (at rest when nothing is selected), `Chat(rootId)`, `Routine(id)`, `Skill(slug)`, `NewSkill(draftId)`, `Settings` |
| **Detail** | Secondary inspector / sub-view owned by Active | Under `Chat`: `Board`, `Worker(chatId)`, `Files(folder)`, `Previews`, `Tasks`, `Info`, `SideChats`, `SideThread`, `Screen`, `Artifact`. Under `Routine`: `Trigger(id)`, `Playbook`, `File(path)`, `NewFile`. |

### Window Projection

Navigation state is completely posture-free. Layout projects the exact same state onto the available window:

| State | Unfolded (`>= 664 dp` & `>= 480 dp` height) | Folded / Compact (`< 664 dp`) | Tabletop (horizontal hinge) |
|---|---|---|---|
| At rest (`open == null`) | `[ Home \| Dashboard ]` | `Home` | `Dashboard` above, `Home` below |
| Active only (`detail == null`) | `[ Home \| Active ]` | `Active` | `Home` above, `Active` below |
| Detail open (`detail != null`) | `[ Active \| Detail ]` *(Home collapsed)* | `Detail` *(deepest)* | `Detail` above, `Active` below *(editor stays below hinge)* |

## 2. Chrome & Control Contract

Four controls have distinct, non-overlapping meanings:

| Control | Placement | Effect |
|---|---|---|
| **`◧` Expand Context** | Top-left of Active (unfolded, only when Detail is open) | `closeDetail()` — clears entire Detail chain and re-expands Home Context (`[ Home \| Active ]`). Never consumes `cameFrom`. |
| **`<` Up** | Top-left of Detail (when `detail.up != null`, or always when folded) | Pops exactly one Detail level (`detail = detail.up`). When unfolded at Detail root (`detail.up == null`), show only `⇥` Collapse so two adjacent buttons never do the exact same thing. |
| **`⇥` Collapse Detail** | Top-left of Detail (unfolded) | `closeDetail()` — clears entire Detail chain and re-expands Home Context (`[ Home \| Active ]`). |
| **System Back** | Owned exclusively by the deepest visible pane | Dismisses IME / dialog / full-screen viewer → local pane mode (search/edit) → `detail.up` → `cameFrom` return slot → rest (`open = null`) → Home filters/tab → exit. |

### Divider & Geometry Rules
- Default split is **50/50** across the hinge (`1 dp` `outlineVariant` divider with a subtle centered `5 × 36 dp` grip and generous touch target).
- On a continuous display, the owner may freely resize `[ Active | Detail ]` within readable minimums (e.g., up to ~35/65 when reading wide Markdown/HTML artifacts) and double-tap to equalize.
- Remember the owner's preferred Detail fraction independently of Context width; clamp to available width without overwriting the preference.
- On a separating/obstructing hinge, the split is fixed at the hinge.
- **Resizing never changes navigation** (no drag-to-close side effects that accidentally dismiss an artifact while widening it).

## 3. Bottom Context Expandables (Zero Auto-Open)

Background runtime events (**swarms, live screens, live previews, background tasks, sync**) **never** call `navigate(...)` or move panes. They light compact expandable pills (48 dp touch target) above the chat composer:

| Pill | Opens in Detail | Notes |
|---|---|---|
| `2 working` / `8 agents` | `Board` | Live worker count & board activity |
| `Screen live` | `Screen(sourceChatId, sessionId)` | If multiple screens exist, opens `Board` |
| `Live :8137` / `N previews` | `Previews(sourceChatId, focusedId)` | Title, port, expiry, **Open in browser**, **Stop** (keyed by preview ID, not port) |
| `1 task` / `N tasks` *(reserved)* | `Tasks(sourceChatId, focusedId)` | Background Linux script status, live log tail, **Stop**, wake-on-exit |
| Plan / Watch | Existing bottom sheets | Lightweight transient overlays, not Detail |

- **Unfolded:** Tapping a pill opens that Detail root (collapsing Home) and highlights the pill in `secondaryContainer`. Tapping a highlighted pill collapses Detail; tapping a different pill replaces Detail.
- **Folded:** Tapping a pill pushes full-screen Detail over the chat.
- A selected pill stays visible while its Detail is open even if the underlying screen/task finishes, so `"Screen ended"` / `"Task finished"` remains coherent until dismissed.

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
) : Serializable

internal sealed interface ActiveDest : Serializable {
    val detail: DetailDest?

    data class Chat(
        val rootId: String,
        override val detail: ChatDetail? = null,
        val replyToTriggerId: String? = null, // explicit trigger continuation target
    ) : ActiveDest

    data class Routine(val id: String, override val detail: RoutineDetail? = null) : ActiveDest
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
    data class Previews(
        val sourceChatId: String,
        val focusedPreviewId: String? = null,
        override val up: Files? = null,
    ) : ChatDetail
    data object Info : ChatDetail { override val up: ChatDetail? get() = null }
    data class SideChats(val sourceChatId: String, override val up: Worker? = null) : OpensSide
    data class SideThread(
        val sourceChatId: String,
        val threadId: String,
        override val up: OpensSide? = null,
    ) : OpensArtifact, OpensScreen
    data class Screen(
        val sourceChatId: String,
        val sessionId: Long? = null,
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
| `open(dest)` | Home/Dashboard/notification selection; sets `Open(dest, cameFrom = null)`. |
| `follow(dest)` | Cross-Active link (e.g. `Trigger → Open chat`, `Files → Routine`); saves current `active` in `cameFrom`, or consumes `cameFrom` when jumping back to it. |
| `showDetail(detail)` | Replaces `active.detail` on the current Active. |
| `closeDetail()` | Clears `active.detail = null` (preserves `cameFrom`). |
| `back(): Nav?` | Pops `detail.up` → consumes `cameFrom` → clears `open` to rest → `null`. |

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
   - Route every owner navigation intent (Home tap, pill tap, `◧`/`⇥`, Back, notification, share) through one dispatcher that checks whether an active dirty editor (`Skill`, `NewSkill`, `RoutineDetail.Playbook`, `RoutineDetail.File`, `NewFile`) is being exited, holds the pending intent across confirmation, and commits cleanly once confirmed. Folding and resizing never trigger discard prompts.
4. **Deep links & notifications:**
   - Every deep link sets exact parents with `cameFrom = null`:
     - Chat finished/notice → `Chat(rootId)`
     - Board notification → `Chat(rootId, Board)`
     - Worker notification → `Chat(rootId, Worker(workerId))`
     - Trigger notification → `Routine(jobId, Trigger(triggerId))`
     - `openedByOwner` (one-shot, dropped on next owner nav or missing run) → `Chat(rootId, Screen(chatId, sessionId))`
5. **Endings stay put:**
   - When a live screen ends, `Screen(sourceChatId, sessionId)` renders `"Screen ended"` (and offers an explicit action if a new screen session starts). Expired previews, removed workers, or deleted artifacts render `"No longer available"` until the owner leaves.
6. **Virtual display sizing:**
   - `agent.stage` always computes from the Detail pane bounds (even while Detail is closed) so a newly launched screen starts at the exact right aspect ratio.
7. **Reserved seam for Phase 5 — Artifact inline comments:**
   - Markdown/text/code/"View source" Artifact review comments persist while pending in a device-local `artifact_comments` SQLite table (`id, chat_id, target, fingerprint, block, occurrence, quote, comment, created_at`), anchored by visible block + whitespace-insensitive match, with edge badges (and `"From an earlier version"` fallback if the file SHA-256 changes). Generalize `SideToolbar` / `SelectionClipboard` to add `Comment`. Supporting **Send right away** (defaults off) and **Send review** delivers formatted comments via `How.AFTER` / `sendDirectInstruction` without touching the chat composer draft, then deletes the pending rows (the chat message is the permanent record).

## 6. Acceptance Test Scenario

> Coordinator chat has an unsent draft → tap `Board` → tap `@worker` and type an unsent direct instruction → open worker `SideChat` → open worker `Artifact` → resize divider → fold → unfold → press Back step-by-step through every level → tap `⇥` Collapse Detail.

Both drafts survive untouched, every Back step restores the exact parent and scroll position, and no background swarm/screen/preview/sync event moves a pane.
