package com.dingdong.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.dingdong.R
import com.dingdong.data.Policy
import com.dingdong.data.PolicyStore
import com.dingdong.databinding.ActivityPolicyReviewBinding
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

/**
 * Shows what a proposed policy would change, in plain English, and applies it
 * only on Accept. Opened with pasted text, or from a link:
 * https://dingdong.config.joshuamandel.com/dingdong#<urlencoded JSON> (or ?json=),
 * or dingdong://policy?json=<urlencoded JSON>.
 */
class PolicyReviewActivity : AppCompatActivity() {
  companion object {
    private const val EXTRA_TEXT = "text"
    fun intent(ctx: Context, text: String) = Intent(ctx, PolicyReviewActivity::class.java).putExtra(EXTRA_TEXT, text)

    /** The policy JSON carried by a link, from its fragment or its json= parameter. */
    fun fromLink(uri: Uri): String? =
      uri.getQueryParameter("json") ?: uri.fragment?.takeIf { it.isNotBlank() }
  }

  private lateinit var vb: ActivityPolicyReviewBinding

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    PolicyStore.init(applicationContext)
    vb = ActivityPolicyReviewBinding.inflate(layoutInflater)
    setContentView(vb.root)
    applySafeInsets(vb.root, vb.actions, 0)
    vb.btnClose.setOnClickListener { finish() }
    vb.btnDiscard.setOnClickListener { finish() }

    val raw = intent.getStringExtra(EXTRA_TEXT) ?: intent.data?.let { fromLink(it) }
    val current = PolicyStore.policy
    val proposed = try {
      raw ?: throw IllegalArgumentException("Nothing to review")
      // Pasted text may wrap the JSON in a reply; a link carries only the JSON.
      Policy.find(raw) ?: Policy.parse(raw)
    } catch (e: IllegalArgumentException) {
      showMessage("These aren't valid DingDong settings, so nothing was changed:\n\n${e.message}")
      return
    }

    val changes = current.changesTo(proposed)
    if (changes.isEmpty()) {
      showMessage("These are the same as your current settings.")
      return
    }
    changes.forEach { vb.changesContainer.addView(row(it, null)) }
    if (proposed.rules.isEmpty()) vb.reviewRulesContainer.addView(row("None, so nothing will alert.", null))
    proposed.rules.forEach { vb.reviewRulesContainer.addView(row("${it.name}: ${it.describe()}", it.enabled)) }

    vb.btnAccept.setOnClickListener {
      PolicyStore.save(proposed)
      Toast.makeText(this, "Settings updated", Toast.LENGTH_SHORT).show()
      finish()
    }
  }

  /** Nothing to accept: say why, and leave only a way out. */
  private fun showMessage(message: String) {
    vb.textMessage.text = message
    vb.textMessage.visibility = View.VISIBLE
    vb.sectionChanges.visibility = View.GONE
    vb.sectionRules.visibility = View.GONE
    vb.btnAccept.visibility = View.GONE
    vb.btnDiscard.text = "Close"
  }

  /** One line of a list, led by an on/off mark when [on] is given. */
  private fun row(text: String, on: Boolean?): View = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(48)
    setPadding(dp(16), dp(10), dp(16), dp(10))
    if (on != null) {
      val icon = if (on) R.drawable.pl_check else R.drawable.pl_close
      val tint = themeColor(if (on) AppCompatR.attr.colorPrimary else MaterialR.attr.colorOnSurfaceVariant)
      addView(statusIcon(icon, tint, if (on) "On" else "Off"),
        LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
    }
    addView(styledText(text, R.style.DingDong_Body), LinearLayout.LayoutParams(0, -2, 1f))
  }
}
