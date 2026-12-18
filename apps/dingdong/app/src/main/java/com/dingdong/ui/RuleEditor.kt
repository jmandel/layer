package com.dingdong.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.dingdong.R
import com.dingdong.data.Policy
import com.dingdong.data.PolicyStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

/** Add/edit/delete dialog for one rule, writing straight into the policy. */
object RuleEditor {
  fun show(ctx: Context, rule: Policy.Rule?, onDone: () -> Unit) {
    val form = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), ctx.dp(8))
    }

    /** An outlined field whose label stays put, so the example shows whenever it's empty. */
    fun field(label: String, example: String, value: String, digits: Boolean = false): EditText {
      val box = TextInputLayout(ctx, null, MaterialR.attr.textInputOutlinedStyle).apply {
        hint = label
        isExpandedHintEnabled = false
        placeholderText = example
      }
      val edit = TextInputEditText(box.context).apply {
        setText(value)
        inputType = if (digits) InputType.TYPE_CLASS_PHONE else InputType.TYPE_CLASS_TEXT
      }
      box.addView(edit, LinearLayout.LayoutParams(-1, -2))
      form.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
      return edit
    }

    fun switch(label: String, on: Boolean) = MaterialSwitch(ctx).apply {
      text = label
      isChecked = on
      minHeight = ctx.dp(56)
      setTextColor(ctx.themeColor(MaterialR.attr.colorOnSurface))
      textSize = 16f
      form.addView(this, LinearLayout.LayoutParams(-1, -2))
    }

    fun note(s: String) = form.addView(ctx.styledText(s, R.style.DingDong_Supporting).apply {
      setPadding(0, ctx.dp(16), 0, ctx.dp(4))
    })

    val enabled = switch("On", rule?.enabled ?: true)
    val name = field("Name", "Carrie on Signal", rule?.name.orEmpty())
    note("Fill in what to match. Every filled-in field must match. Lists are comma-separated; " +
      "case, spaces and punctuation are ignored.")
    val app = field("App", "signal", rule?.app.orEmpty())
    val from = field("From (sender, any of)", "carrie, caroline", rule?.from.orEmpty().joinToString(", "))
    val any = field("Mentions any of", "urgent, asap", rule?.textAny.orEmpty().joinToString(", "))
    val all = field("Mentions all of", "prod, down", rule?.textAll.orEmpty().joinToString(", "))
    note("Or leave those empty and match phone calls instead.")
    val call = field("Calls from numbers containing", "47822", rule?.call.orEmpty(), digits = true)
    val evenDuringDnd = switch("Alert even during Do Not Disturb and Bedtime", rule?.evenDuringDnd ?: false)

    val builder = MaterialAlertDialogBuilder(ctx)
      .setTitle(if (rule == null) "New rule" else "Edit rule")
      .setView(ScrollView(ctx).apply { addView(form) })
      .setPositiveButton("Save", null)
      .setNegativeButton("Cancel", null)
    if (rule != null) builder.setNeutralButton("Delete") { _, _ ->
      PolicyStore.update { p -> p.copy(rules = p.rules.filter { it.name != rule.name }) }
      onDone()
    }
    val dialog = builder.create()
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(ctx.themeColor(AppCompatR.attr.colorError))
      // Validate before closing: the same checks a pasted policy gets.
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        fun list(e: EditText) = e.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val edited = Policy.Rule(
          name = name.text.toString().trim(),
          enabled = enabled.isChecked,
          app = app.text.toString().trim().ifEmpty { null },
          from = list(from), textAny = list(any), textAll = list(all),
          call = call.text.toString().trim().ifEmpty { null },
          evenDuringDnd = evenDuringDnd.isChecked,
        )
        val current = PolicyStore.policy
        val rules = if (rule == null) current.rules + edited
          else current.rules.map { if (it.name == rule.name) edited else it }
        try {
          PolicyStore.save(Policy.parse(current.copy(rules = rules).toJsonString()))
          dialog.dismiss()
          onDone()
        } catch (e: IllegalArgumentException) {
          MaterialAlertDialogBuilder(ctx).setMessage(e.message).setPositiveButton("OK", null).show()
        }
      }
    }
    dialog.show()
  }
}
