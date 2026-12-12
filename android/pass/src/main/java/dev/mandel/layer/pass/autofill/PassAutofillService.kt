package dev.mandel.layer.pass.autofill

import android.app.PendingIntent
import android.content.Intent
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import com.github.androidpasswordstore.autofillparser.FillableForm
import com.github.androidpasswordstore.autofillparser.FormOrigin
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.pass.Colls
import dev.mandel.layer.pass.Entry
import dev.mandel.layer.pass.Match
import java.util.concurrent.Executors

/**
 * Minimal autofill (prototype): APS's autofill-parser finds the username and
 * password fields and the origin (app package or web domain); entries whose
 * url or path match are offered by name without unlocking. Each dataset
 * requires authentication: [AutofillAuthActivity] unlocks the vault with a
 * biometric prompt, decrypts that one entry and returns the filled dataset.
 * Not yet: inline suggestions, "save login", search for an unmatched entry.
 */
class PassAutofillService : AutofillService() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess(null)
        val form = runCatching { FillableForm.parseAssistStructure(this, structure, false, emptySequence()) }.getOrNull()
            ?: return callback.onSuccess(null)
        val (origin, isWeb) = when (val o = form.formOrigin) {
            is FormOrigin.Web -> o.identifier to true
            is FormOrigin.App -> o.identifier to false
        }
        val ids: List<AutofillId> = listOfNotNull(form.scenario.username) + form.scenario.passwordFieldsToSave
        if (ids.isEmpty()) return callback.onSuccess(null)
        io.execute {
            val matches = runCatching {
                val all = LayerClient(this).list(Colls.ENTRY)
                all.keys().asSequence().map { Entry.from(it, all.getJSONObject(it)) }
                    .filter { Match.matches(it, origin, isWeb) }.sortedBy { it.path }.take(MAX).toList()
            }.getOrElse { emptyList() }
            if (cancellationSignal.isCanceled) return@execute
            if (matches.isEmpty()) return@execute callback.onSuccess(null)
            val response = FillResponse.Builder()
            for ((i, e) in matches.withIndex()) {
                val auth = Intent(this, AutofillAuthActivity::class.java)
                    .putExtra(AutofillAuthActivity.EXTRA_ENTRY, e.id)
                    .putExtra(AutofillAuthActivity.EXTRA_FORM, form.toClientState())
                val pi = PendingIntent.getActivity(this, i + 1, auth, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE)
                val ds = Dataset.Builder(presentation(e.path, "Pass (test) · unlock to fill"))
                @Suppress("DEPRECATION") // setField needs API 33; minSdk is 30.
                for (id in ids) ds.setValue(id, null)
                ds.setAuthentication(pi.intentSender)
                response.addDataset(ds.build())
            }
            callback.onSuccess(response.build())
        }
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        callback.onFailure("Saving logins isn't in the Pass prototype yet")
    }

    private fun presentation(title: String, subtitle: String) = RemoteViews(packageName, android.R.layout.simple_list_item_2).apply {
        setTextViewText(android.R.id.text1, title)
        setTextViewText(android.R.id.text2, subtitle)
    }

    companion object {
        private const val MAX = 5
    }
}
