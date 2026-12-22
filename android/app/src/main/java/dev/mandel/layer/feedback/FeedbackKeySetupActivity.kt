package dev.mandel.layer.feedback

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import dev.mandel.layer.Layer
import dev.mandel.layer.R
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.PillShape
import dev.mandel.layer.ui.TileShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How long "Mailbox key saved" stays visible before the dialog closes. */
private const val SAVED_CLOSE_DELAY_MS = 900L

/**
 * Asks the user to trust a feedback mailbox public key passed by intent. Unexported, and nothing
 * is ever saved without a tap on "Trust & save": the extras only choose what is shown.
 *
 * Finishes with `RESULT_OK` once the key is saved, `RESULT_CANCELED` otherwise.
 */
class FeedbackKeySetupActivity : ComponentActivity() {
    private val vm: FeedbackKeySetupViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // The window dims whatever is behind it, so bar icons are light in both themes.
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        super.onCreate(savedInstanceState)
        Layer.init(this)
        vm.bindOnce(readKey(intent))
        setContent {
            LayerTheme {
                val save = vm.save
                LaunchedEffect(save) {
                    if (save == MailboxKeySave.Saved) {
                        setResult(RESULT_OK)
                        delay(SAVED_CLOSE_DELAY_MS)
                        finish()
                    }
                }
                // Saving takes a moment at most; leaving midway would report the wrong result.
                BackHandler(enabled = save == MailboxKeySave.Saving) {}
                KeySetupDialog(
                    key = vm.key,
                    save = save,
                    onTrust = vm::trust,
                    onClose = ::finish,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Never swap the key while the one the user confirmed is being saved.
        if (vm.save == MailboxKeySave.Saving) return
        setIntent(intent)
        setResult(RESULT_CANCELED)
        vm.replace(readKey(intent))
    }

    companion object {
        const val EXTRA_AGE_RECIPIENT = "ageRecipient"
        const val EXTRA_REPLY_PUB = "replyPub"

        /** `layer-feedback-key:v1:<ageRecipient>:<replyPub>` or the JSON `layer feedback init` prints. */
        const val EXTRA_DESCRIPTOR = "descriptor"

        const val EXTRA_SETUP_AGE_RECIPIENT = "dev.mandel.layer.feedback.EXTRA_SETUP_AGE_RECIPIENT"
        const val EXTRA_SETUP_REPLY_PUB = "dev.mandel.layer.feedback.EXTRA_SETUP_REPLY_PUB"

        /**
         * Builds the key to confirm from raw extras, or `null` if anything supplied is missing its
         * other half, malformed, or contradicts the rest. Pure, so it is unit-tested on the JVM.
         */
        fun parseKeyFromExtras(ageRecipient: String?, replyPub: String?, descriptor: String?): FeedbackMailboxKey? {
            val fromParts = if (ageRecipient.isNullOrBlank() && replyPub.isNullOrBlank()) {
                null
            } else {
                FeedbackMailboxKey.validateAndBuild(ageRecipient.orEmpty(), replyPub.orEmpty()).getOrNull() ?: return null
            }
            val fromDescriptor = if (descriptor.isNullOrBlank()) {
                null
            } else {
                FeedbackMailboxKey.parseDescriptor(descriptor) ?: return null
            }
            if (fromParts != null && fromDescriptor != null && fromParts != fromDescriptor) return null
            return fromParts ?: fromDescriptor
        }

        private fun readKey(intent: Intent): FeedbackMailboxKey? = parseKeyFromExtras(
            ageRecipient = intent.firstText(EXTRA_AGE_RECIPIENT, EXTRA_SETUP_AGE_RECIPIENT),
            replyPub = intent.firstText(EXTRA_REPLY_PUB, EXTRA_SETUP_REPLY_PUB),
            descriptor = intent.firstText(EXTRA_DESCRIPTOR),
        )

        private fun Intent.firstText(vararg names: String): String? =
            names.firstNotNullOfOrNull { name -> getStringExtra(name)?.takeIf { it.isNotBlank() } }
    }
}

/** Keeps the key and save progress across fold/unfold, so a save under way is never lost or repeated. */
internal class FeedbackKeySetupViewModel(app: Application) : AndroidViewModel(app) {
    /** The key being confirmed, or `null` when the intent didn't carry a valid one. */
    var key by mutableStateOf<FeedbackMailboxKey?>(null)
        private set
    var save by mutableStateOf<MailboxKeySave>(MailboxKeySave.Idle)
        private set

    private var bound = false

    fun bindOnce(candidate: FeedbackMailboxKey?) {
        if (!bound) replace(candidate)
    }

    fun replace(candidate: FeedbackMailboxKey?) {
        bound = true
        key = candidate
        save = MailboxKeySave.Idle
    }

    fun trust(confirmed: FeedbackMailboxKey) {
        if (save == MailboxKeySave.Saving || save == MailboxKeySave.Saved) return
        save = MailboxKeySave.Saving
        val app = getApplication<Application>()
        FeedbackCommits.scope.launch {
            val result = FeedbackStore.publishMailboxKey(app, confirmed.ageRecipient, confirmed.replyPub)
            withContext(Dispatchers.Main.immediate) {
                save = result.fold(
                    onSuccess = { MailboxKeySave.Saved },
                    onFailure = { MailboxKeySave.Failed(FeedbackUiModel.mailboxKeyErrorMessage(it)) },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Dialog
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeySetupDialog(
    key: FeedbackMailboxKey?,
    save: MailboxKeySave,
    onTrust: (FeedbackMailboxKey) -> Unit,
    onClose: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val title = if (key != null) "Trust feedback mailbox key?" else "This mailbox key isn't valid"
    Box(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = scheme.surfaceContainerLow,
            contentColor = scheme.onSurface,
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .semantics { paneTitle = title },
        ) {
            Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
                // Only the text scrolls; the buttons stay in view even with full keys on the cover screen.
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp),
                ) {
                    KeyBadge()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (key != null) {
                            FeedbackUiModel.MAILBOX_KEY_EXPLANATION
                        } else {
                            "It's incomplete or was changed on the way here, so nothing was saved. " +
                                "Run “layer feedback init” on your desktop again and use exactly what it prints."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    if (key != null) {
                        Spacer(Modifier.height(16.dp))
                        MailboxKeyCard(key)
                        MailboxKeyStatus(save, Modifier.padding(top = 12.dp))
                    }
                }
                Spacer(Modifier.height(16.dp))
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (key != null) {
                        TextButton(
                            onClick = onClose,
                            enabled = save != MailboxKeySave.Saving && save != MailboxKeySave.Saved,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Cancel")
                        }
                        TrustKeyButton(save = save, onClick = { onTrust(key) })
                    } else {
                        Button(
                            onClick = onClose,
                            shape = PillShape,
                            contentPadding = PaddingValues(horizontal = 28.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Close")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyBadge() {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(40.dp)
            .background(scheme.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.pl_key),
            contentDescription = null,
            tint = scheme.onSecondaryContainer,
            modifier = Modifier.size(20.dp),
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Shared with the paste-key sheet in FeedbackActivity
// ---------------------------------------------------------------------------------------------

/** Fingerprints of both public keys, with the full values one quiet tap away. */
@Composable
internal fun MailboxKeyCard(key: FeedbackMailboxKey, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    var showFull by rememberSaveable(key.ageRecipient, key.replyPub) { mutableStateOf(false) }
    Surface(
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shape = TileShape,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(top = 16.dp, bottom = 4.dp)) {
            Column(
                Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                KeyValue("Encryption key", if (showFull) key.ageRecipient else key.ageFingerprint())
                KeyValue("Signing key", if (showFull) key.replyPub else key.replyPubFingerprint())
            }
            // The button's own 12 dp inset lines its text up with the keys above.
            TextButton(
                onClick = { showFull = !showFull },
                modifier = Modifier
                    .padding(start = 4.dp)
                    .heightIn(min = 48.dp),
            ) {
                Text(if (showFull) "Hide full keys" else "Show full keys")
            }
        }
    }
}

@Composable
private fun KeyValue(label: String, value: String) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
        )
    }
}

/** Announced outcome of a save; takes no space until there is something to say. */
@Composable
internal fun MailboxKeyStatus(save: MailboxKeySave, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val (text, color) = when (save) {
        MailboxKeySave.Idle, MailboxKeySave.Saving -> return
        MailboxKeySave.Saved -> "Mailbox key saved" to scheme.primary
        is MailboxKeySave.Failed -> save.message to scheme.error
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun TrustKeyButton(save: MailboxKeySave, onClick: () -> Unit, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled && save != MailboxKeySave.Saving && save != MailboxKeySave.Saved,
        shape = PillShape,
        contentPadding = PaddingValues(horizontal = 28.dp),
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Text(
            when (save) {
                MailboxKeySave.Saving -> "Saving…"
                MailboxKeySave.Saved -> "Saved"
                else -> "Trust & save"
            },
        )
    }
}
