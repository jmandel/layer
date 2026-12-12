package dev.mandel.layer.pass.autofill

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.service.autofill.Dataset
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.github.androidpasswordstore.autofillparser.AutofillScenario
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.pass.GoCrypto
import dev.mandel.layer.pass.PassTexts
import dev.mandel.layer.pass.passIdentity
import dev.mandel.layer.pass.unlockPass
import dev.mandel.layer.vault.Prompt
import dev.mandel.layer.pass.LayerRecords
import dev.mandel.layer.pass.Vault

/**
 * Authentication for an autofill dataset: unlock the vault (biometric prompt,
 * unless the 2-minute window is open), decrypt the chosen entry and hand the
 * filled dataset back to the autofill framework. No UI of its own.
 */
class AutofillAuthActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val id = intent.getStringExtra(EXTRA_ENTRY) ?: return finish()
        val scenario = intent.getBundleExtra(EXTRA_FORM)?.let { AutofillScenario.fromClientState(it) } ?: return finish()
        val identity = passIdentity(this)
        val vault = Vault(LayerRecords(LayerClient(this)), GoCrypto)
        Thread {
            val snap = runCatching { vault.load(identity.memberId) }.getOrElse { return@Thread fail(it.message) }
            val entry = snap.entries.firstOrNull { it.id == id } ?: return@Thread fail("Entry is gone")
            runOnUiThread {
                Prompt(this, identity, PassTexts).unlockPass(vault, snap.access, onDone = { key ->
                    val body = runCatching { vault.reveal(key, entry) }.getOrElse { return@unlockPass fail(it.message) }
                    val ds = Dataset.Builder().apply { fill(this, scenario, body.username, body.password) }.build()
                    setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, ds))
                    finish()
                }, onFail = { fail(it) })
            }
        }.start()
    }

    /**
     * Username into the username field, password into the form's password
     * fields. (The parser's own fillWith extension doesn't resolve from Kotlin
     * 1.9 here; this covers the login-form case. OTP fields: later.)
     */
    @Suppress("DEPRECATION") // setField needs API 33; minSdk is 30.
    private fun fill(b: Dataset.Builder, s: AutofillScenario<AutofillId>, user: String, password: String) {
        s.username?.let { if (user.isNotEmpty()) b.setValue(it, AutofillValue.forText(user)) }
        for (id in s.passwordFieldsToSave) b.setValue(id, AutofillValue.forText(password))
    }

    private fun fail(msg: String?) = runOnUiThread {
        Toast.makeText(this, msg ?: "Couldn't fill", Toast.LENGTH_LONG).show()
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    companion object {
        const val EXTRA_ENTRY = "entry"
        const val EXTRA_FORM = "form"
    }
}
