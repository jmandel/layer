package dev.mandel.layer.vault

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.client.LayerClient

/** What an app's vault screens say; see Pass's and Codes' MainActivity for the two sets. */
data class VaultTexts(
    val app: String,
    val setupPromptTitle: String,
    val setupPromptSubtitle: String,
    val unlockPromptTitle: String,
    val unlockPromptSubtitle: String,
    /** Access card, before this phone has a key. */
    val setUpBody: String,
    val noVaultTitle: String,
    val noVaultBody: String,
    val createLabel: String,
    /** Waiting card; the key code follows on its own line. */
    val waitingBody: String,
    val removedBody: String,
    /** Allow dialog: "<name> (<kind>) " + this. */
    val allowWhat: String,
    val denyHint: String,
    /** Devices screen, after "Vault <id> · N with access. " */
    val devicesIntro: String,
    val removeBody: String,
    val created: String,
)

/**
 * Compose state of the vault UI. The app keeps it in a ViewModel so a
 * font-size change, fold/unfold or rotation keeps the dialog and requests
 * put off with Later; the key itself is process-scoped ([KeySession]).
 */
class VaultState(unlocked: Boolean) {
    var access by mutableStateOf<Access?>(null)
    var hasIdentity by mutableStateOf(false)
    var unlocked by mutableStateOf(unlocked)
    var asking by mutableStateOf<Member?>(null) // the device whose "Allow?" dialog is up
    val later = mutableSetOf<String>() // requests the user put off this session
    var wanted: String? = null // member whose Allow dialog the layer app asked for ([VaultController.EXTRA_ALLOW])
    var wantedPrompted = false
    var askedAgain = false
}

/**
 * The request → key code → Allow / Deny / Later flow and revoke-with-rotation,
 * the same in every app with a vault. The app supplies [background] (run off
 * the main thread, report errors, then reload, which calls [afterLoad]),
 * [post] (to the main thread), [message] and [onLock] (forget decrypted data).
 */
class VaultController(
    private val act: FragmentActivity,
    val state: VaultState,
    val membership: Membership,
    val identity: Identity,
    val session: KeySession,
    val texts: VaultTexts,
    private val background: (() -> Unit) -> Unit,
    private val post: (() -> Unit) -> Unit,
    private val message: (String) -> Unit,
    private val onLock: () -> Unit = {},
    /** Unlock for a request the layer app sent ([allowFrom]); Codes passes its startup unlock. */
    private val requestUnlock: (() -> Unit)? = null,
) {
    val prompt = Prompt(act, identity, texts)
    val access get() = state.access

    init {
        state.hasIdentity = identity.exists
    }

    fun deviceName(): String =
        Settings.Global.getString(act.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    fun me() = Member(identity.memberId, deviceName(), "phone", identity.recipient)

    fun load(): Access = membership.load(identity.memberId)

    fun lock() {
        session.lock()
        state.unlocked = false
        state.asking = null
        onLock()
    }

    /** Call on the main thread after every reload. */
    fun afterLoad(a: Access) {
        state.access = a
        state.hasIdentity = identity.exists
        // Our member record is gone entirely (a wipe), and a vault exists again: ask again
        // automatically. A removed or denied phone keeps its record (removed = true) and
        // waits for the person to tap "Ask for access".
        if (state.hasIdentity && !a.noVault && a.mine == null && a.myRecord == null && !state.askedAgain) {
            state.askedAgain = true
            requestAccess()
        }
        state.wanted?.let { id ->
            when (classifyWanted(id, identity.memberId, a, state.unlocked)) {
                WantedDecision.SELF_WAITING -> {
                    state.wanted = null
                    message("This phone is waiting for access — approve it from another device that already has access")
                }
                WantedDecision.SELF_ALLOWED -> {
                    state.wanted = null
                    message("This phone already has access to the vault")
                }
                WantedDecision.ALREADY_ANSWERED -> {
                    state.wanted = null
                    message("That request was already answered")
                }
                WantedDecision.NOT_IN_VAULT -> {
                    state.wanted = null
                    message("This phone can't allow others: it isn't in the vault")
                }
                WantedDecision.PROMPT_UNLOCK -> if (!state.wantedPrompted) {
                    state.wantedPrompted = true
                    (requestUnlock ?: ::unlock)()
                }
                WantedDecision.READY -> Unit
            }
        }
        if (state.unlocked && (state.asking == null || state.wanted != null)) state.asking = nextAsking(a)
        if (session.key() != null && a.mine == null) lock() // revoked or rotated away
    }

    /** The request to show: the one the layer app asked for, else the oldest not put off. */
    private fun nextAsking(a: Access): Member? {
        val w = state.wanted?.let { id -> a.pending.firstOrNull { it.id == id } }
        if (w != null) state.wanted = null
        return w ?: a.pending.firstOrNull { it.id !in state.later }
    }

    /**
     * The layer app's "Waiting for you" opens the app with [EXTRA_ALLOW] =
     * a member id: unlock as usual, then show that member's Allow dialog.
     * Call from onCreate (first creation) and onNewIntent, before the next
     * reload. It only picks which pending request's dialog to show; allowing
     * still needs this phone's vault key and the person's Allow.
     */
    fun allowFrom(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_ALLOW)?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(EXTRA_ALLOW)
        state.wanted = id
        state.wantedPrompted = false
        state.later -= id
        access?.let(::afterLoad)
    }

    companion object {
        const val EXTRA_ALLOW = "dev.mandel.layer.vault.ALLOW"
    }

    fun setUp() = prompt.setup(onDone = { state.hasIdentity = true; requestAccess() }, onFail = message)

    fun requestAccess() = background { membership.join(me()) }

    /**
     * Create the vault here. [prepare] runs first in the background and may
     * refuse by throwing (Codes syncs first); [after] gets the new key, still
     * in the background (Codes seals its accounts then).
     */
    fun createVault(prepare: () -> Unit = {}, after: (ByteArray) -> Unit = {}) {
        background {
            prepare()
            val a = load()
            val key = membership.create(me(), a)
            session.open(key)
            post { state.unlocked = true; message(texts.created) }
            after(key)
        }
    }

    /**
     * Run [then] with the vault key, prompting if the window has closed.
     * [others] gets keys of other vaults this phone also holds (see
     * [Membership.unlockOthers]) when it isn't null; it must zero them.
     */
    fun withKey(others: ((Map<String, ByteArray>) -> Unit)? = null, onCancel: () -> Unit = {}, then: (ByteArray) -> Unit) {
        val a = access ?: return
        session.key()?.let { return then(it) }
        if (a.mine == null) {
            message(if (a.noVault) "Create the vault first" else "This phone isn't allowed to open the vault yet")
            return
        }
        open(others, onCancel) { key -> if (key != null) then(key) else message("This phone isn't allowed to open the vault yet") }
    }

    private val opener = Opener(membership, session) { access }

    /**
     * One identity prompt for a phone that has an identity, in the vault or
     * still waiting. What it opens is decided when it succeeds, from the
     * access loaded by then (see [Opener]), so a phone allowed while the
     * prompt is up gets the vault from that same prompt. [then] gets the
     * key, or null when this phone still has no wrap. Codes' startup unlock.
     */
    fun open(
        others: ((Map<String, ByteArray>) -> Unit)? = null,
        onCancel: () -> Unit = {},
        onFail: (String) -> Unit = message,
        then: (ByteArray?) -> Unit,
    ) {
        session.key()?.let { return then(it) }
        prompt.unlock(use = { id ->
            completeIdentityOpen(
                id = id,
                currentAccess = access,
                opener = opener,
                wantOthers = others != null,
                loadAccess = ::load,
                background = background,
                post = post,
                onLoadedAccess = { a -> if (state.access == null) state.access = a },
                onOpened = { o ->
                    if (o == null) {
                        then(null)
                    } else {
                        state.unlocked = true
                        if (state.asking == null || state.wanted != null) access?.let { state.asking = nextAsking(it) }
                        if (others != null && o.others.isNotEmpty()) others(o.others)
                        then(o.key)
                    }
                },
                onFail = onFail,
            )
        }, onFail = onFail, onCancel = onCancel)
    }

    fun unlock() = withKey { }

    fun approve(m: Member) = withKey { k ->
        state.asking = null
        background {
            membership.approve(k, m, identity.memberId)
            identity.pinRecipient(m.id, m.recipient)
        }
        message("Allowed ${m.name}")
    }

    fun deny(m: Member) {
        state.asking = null
        background { membership.deny(m) }
    }

    fun later(m: Member) {
        state.later += m.id
        state.asking = null
    }

    /** "Review" on the asking card: reopen the dialog, even for requests put off with Later. */
    fun review() = withKey { state.asking = access?.pending?.firstOrNull() }

    /** Remove [w]'s device and rotate; [reseal] gives the app's re-sealing writes. */
    fun revoke(w: Wrap, reseal: (ByteArray, ByteArray) -> List<LayerClient.Write>, done: (ByteArray) -> Unit = {}) = withKey { k ->
        val a = access ?: return@withKey
        background {
            val (newKey, dropped) = membership.revokeAndRotate(
                oldKey = k,
                revoke = w.member,
                access = a,
                pinnedRecipients = identity.pinnedRecipients(),
                reseal = reseal,
            )
            session.open(newKey)
            done(newKey)
            post {
                message("Removed ${w.name}; vault key rotated" + if (dropped.isNotEmpty()) " (YubiKey wraps removed: ${dropped.joinToString()})" else "")
            }
        }
    }

    fun fingerprint(recipient: String): String = runCatching { membership.crypto.fingerprint(recipient) }.getOrDefault("?")
}

internal enum class WantedDecision {
    SELF_WAITING,
    SELF_ALLOWED,
    ALREADY_ANSWERED,
    NOT_IN_VAULT,
    PROMPT_UNLOCK,
    READY,
}

internal fun classifyWanted(id: String, me: String, access: Access, unlocked: Boolean): WantedDecision {
    if (id == me) return if (access.mine != null) WantedDecision.SELF_ALLOWED else WantedDecision.SELF_WAITING
    val m = access.pending.firstOrNull { it.id == id } ?: return WantedDecision.ALREADY_ANSWERED
    if (access.mine == null) return WantedDecision.NOT_IN_VAULT
    return if (unlocked) WantedDecision.READY else WantedDecision.PROMPT_UNLOCK
}

/**
 * Completes an identity unlock after BiometricPrompt succeeds.
 * - If [currentAccess] is already loaded, unwraps synchronously on the spot (zero IPC).
 * - If [currentAccess] is null (prompt succeeded before initial load finished), copies [id],
 *   zeroes the original immediately, loads access on [background], unwraps, zeroes the copy
 *   in `finally` (even on exceptions), and delivers the result via [post].
 */
internal fun completeIdentityOpen(
    id: ByteArray,
    currentAccess: Access?,
    opener: Opener,
    wantOthers: Boolean,
    loadAccess: () -> Access,
    background: (() -> Unit) -> Unit,
    post: (() -> Unit) -> Unit,
    onLoadedAccess: (Access) -> Unit,
    onOpened: (Opener.Opened?) -> Unit,
    onFail: (String) -> Unit,
) {
    if (currentAccess != null) {
        onOpened(opener.open(id, currentAccess, wantOthers))
        return
    }
    val idCopy = id.copyOf()
    id.fill(0)
    try {
        background {
            var opened: Opener.Opened? = null
            var loaded: Access? = null
            var err: Throwable? = null
            try {
                val a = loadAccess()
                loaded = a
                opened = opener.open(idCopy, a, wantOthers)
            } catch (t: Throwable) {
                err = t
            } finally {
                idCopy.fill(0)
            }
            post {
                if (err != null) {
                    onFail(err.message ?: err.toString())
                } else {
                    loaded?.let(onLoadedAccess)
                    onOpened(opened)
                }
            }
        }
    } catch (t: Throwable) {
        idCopy.fill(0)
        throw t
    }
}
