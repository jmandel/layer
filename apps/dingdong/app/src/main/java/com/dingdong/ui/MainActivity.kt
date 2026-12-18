package com.dingdong.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.dingdong.R
import com.dingdong.data.Policy
import com.dingdong.data.PolicyStore
import com.dingdong.databinding.ActivityMainBinding
import com.dingdong.media.AlertSound
import com.dingdong.media.SoundManager
import com.dingdong.data.EventLogger
import android.widget.SeekBar
import android.widget.ImageView
import android.widget.TextView
import android.view.View
import android.content.ClipData
import android.content.ClipboardManager
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.appcompat.R as AppCompatR

class MainActivity : AppCompatActivity() {
  private lateinit var vb: ActivityMainBinding
  private var customSoundUri: Uri? = null

  private val requestNotifications =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

  private val requestPhoneState = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (granted) {
      Toast.makeText(this, "Phone state permission granted!", Toast.LENGTH_SHORT).show()
    }
  }

  private val requestCallLog = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (granted) {
      Toast.makeText(this, "Call log permission granted!", Toast.LENGTH_SHORT).show()
    }
  }

  private val requestContacts = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (granted) {
      Toast.makeText(this, "Contacts permission granted!", Toast.LENGTH_SHORT).show()
    }
  }

  private val pickAudioFile = registerForActivityResult(
    ActivityResultContracts.GetContent()
  ) { uri: Uri? ->
    uri?.let {
      contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
      customSoundUri = it
      val customSound = AlertSound("custom", "Custom Sound", customUri = it.toString(), isCustom = true)
      SoundManager.setSelectedSound(this, customSound)
      setupSoundSpinner()
      Toast.makeText(this, "Custom sound selected!", Toast.LENGTH_SHORT).show()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    vb = ActivityMainBinding.inflate(layoutInflater)
    setContentView(vb.root)
    applySafeInsets(vb.root, vb.scroll, dp(24))

    PolicyStore.init(applicationContext)
    setupSoundSpinner()
    setupAdvancedSettings()
    showRules()

    vb.btnAddRule.setOnClickListener { RuleEditor.show(this, null) { showRules() } }
    vb.btnCopyPrompt.setOnClickListener {
      clipboard().setPrimaryClip(ClipData.newPlainText("DingDong prompt", AiPrompt.build(PolicyStore.policy)))
      Toast.makeText(this, "Prompt copied. Paste it into an AI chat app.", Toast.LENGTH_LONG).show()
    }
    vb.btnPastePolicy.setOnClickListener {
      val text = clipboard().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
      if (text.isNullOrBlank()) {
        Toast.makeText(this, "The clipboard is empty", Toast.LENGTH_SHORT).show()
      } else {
        startActivity(PolicyReviewActivity.intent(this, text))
      }
    }
    vb.btnReviewClipboard.setOnClickListener {
      vb.btnReviewClipboard.visibility = android.view.View.GONE
      pendingProposal?.let { startActivity(PolicyReviewActivity.intent(this, it)) }
    }

    vb.btnPreview.setOnClickListener {
      val selectedPosition = vb.spinnerSound.selectedItemPosition
      if (selectedPosition >= 0 && selectedPosition < SoundManager.builtInSounds.size) {
        val sound = SoundManager.builtInSounds[selectedPosition]
        SoundManager.previewSound(this, sound)
      } else if (customSoundUri != null) {
        val customSound = AlertSound("custom", "Custom Sound", customUri = customSoundUri.toString(), isCustom = true)
        SoundManager.previewSound(this, customSound)
      }
    }

    vb.btnCustomSound.setOnClickListener {
      pickAudioFile.launch("audio/*")
    }

    vb.spinnerSound.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
      override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
        if (position < SoundManager.builtInSounds.size) {
          val sound = SoundManager.builtInSounds[position]
          SoundManager.setSelectedSound(this@MainActivity, sound)
        }
      }

      override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
    })

    vb.btnNotificationAccess.setOnClickListener {
      startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    vb.btnCallScreeningRole.setOnClickListener {
      when {
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
          != PackageManager.PERMISSION_GRANTED -> {
          requestPhoneState.launch(Manifest.permission.READ_PHONE_STATE)
        }
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG)
          != PackageManager.PERMISSION_GRANTED -> {
          requestCallLog.launch(Manifest.permission.READ_CALL_LOG)
        }
        else -> {
          Toast.makeText(this, "Phone permissions already granted!", Toast.LENGTH_SHORT).show()
        }
      }
    }

    vb.btnPostNotifications.setOnClickListener {
      if (Build.VERSION.SDK_INT >= 33) {
        requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
      }
    }

    val openLog = View.OnClickListener { startActivity(Intent(this, EventLogActivity::class.java)) }
    vb.btnHeaderLog.setOnClickListener(openLog)
    vb.btnViewLog.setOnClickListener(openLog)

    vb.btnClearLogs.setOnClickListener {
      EventLogger.clearEvents(this)
      Toast.makeText(this, "Event logs cleared", Toast.LENGTH_SHORT).show()
    }
  }

  private fun setupSoundSpinner() {
    val selectedSound = SoundManager.getSelectedSound(this)
    val soundNames = if (selectedSound.isCustom) {
      SoundManager.builtInSounds.map { it.name } + "Custom Sound"
    } else {
      SoundManager.builtInSounds.map { it.name }
    }

    val adapter = ArrayAdapter(this, R.layout.spinner_item, soundNames)
    adapter.setDropDownViewResource(R.layout.spinner_dropdown_item)
    vb.spinnerSound.adapter = adapter

    val selectedIndex = if (selectedSound.isCustom) {
      soundNames.size - 1
    } else {
      SoundManager.builtInSounds.indexOfFirst { it.id == selectedSound.id }.coerceAtLeast(0)
    }
    vb.spinnerSound.setSelection(selectedIndex)
  }

  override fun onResume() {
    super.onResume()
    // Settings may have changed in the review screen.
    showRules()
    setupSoundSpinner()
    setupAdvancedSettings()
    showPermissions()
  }

  /** A check for what's already allowed, a button for what isn't. */
  private fun showPermissions() {
    fun granted(permission: String) =
      ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    fun show(icon: ImageView, summary: TextView, button: View, allowed: Boolean, text: String) {
      icon.setImageResource(if (allowed) R.drawable.pl_check else R.drawable.pl_close)
      ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(
        themeColor(if (allowed) AppCompatR.attr.colorPrimary else AppCompatR.attr.colorError)))
      summary.text = text
      button.visibility = if (allowed) View.GONE else View.VISIBLE
    }

    val listening = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    show(vb.iconNotificationAccess, vb.textNotificationAccess, vb.btnNotificationAccess, listening,
      if (listening) "Allowed" else "Needed for rules to match notifications")

    val phone = granted(Manifest.permission.READ_PHONE_STATE)
    val callLog = granted(Manifest.permission.READ_CALL_LOG)
    show(vb.iconCallAccess, vb.textCallAccess, vb.btnCallScreeningRole, phone && callLog, when {
      phone && callLog -> "Allowed"
      phone -> "Call log access is still needed"
      else -> "Needed for rules to match calls"
    })

    // Before Android 13 there is nothing to ask for.
    val posting = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
    show(vb.iconPostNotifications, vb.textPostNotifications, vb.btnPostNotifications, posting,
      if (posting) "Allowed" else "Needed to show a notification while an alert plays")
  }

  /**
   * Android only lets the focused app read the clipboard. The clip's timestamp
   * is readable without reading the clip itself, so it's only read when new.
   */
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (!hasFocus) return
    val cm = clipboard()
    val stamp = cm.primaryClipDescription?.timestamp ?: return
    val prefs = getSharedPreferences("ui", MODE_PRIVATE)
    if (stamp == prefs.getLong("clip_checked", 0)) return
    prefs.edit().putLong("clip_checked", stamp).apply()
    val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
    val proposed = Policy.find(text) ?: return
    if (proposed == PolicyStore.policy) return
    pendingProposal = text
    vb.btnReviewClipboard.visibility = android.view.View.VISIBLE
  }

  private var pendingProposal: String? = null

  private fun clipboard() = getSystemService(ClipboardManager::class.java)

  /** One row per rule: on/off switch, name and summary; tap to edit. */
  private fun showRules() {
    val box = vb.rulesContainer
    box.removeAllViews()
    val rules = PolicyStore.policy.rules
    if (rules.isEmpty()) {
      box.addView(styledText("No rules yet, so nothing alerts.", R.style.DingDong_Body).apply {
        setPadding(dp(16), dp(12), dp(16), dp(12))
      })
    }
    rules.forEach { rule ->
      val row = layoutInflater.inflate(R.layout.row_rule, box, false)
      row.findViewById<TextView>(R.id.ruleName).text = rule.name
      row.findViewById<TextView>(R.id.ruleSummary).text = rule.describe().replaceFirstChar { it.uppercase() }
      row.findViewById<MaterialSwitch>(R.id.ruleEnabled).apply {
        contentDescription = rule.name
        isChecked = rule.enabled
        setOnCheckedChangeListener { _, on ->
          PolicyStore.update { p -> p.copy(rules = p.rules.map { if (it.name == rule.name) it.copy(enabled = on) else it }) }
        }
      }
      row.setOnClickListener {
        // The switch may have changed the rule since this row was drawn.
        val latest = PolicyStore.policy.rules.firstOrNull { it.name == rule.name } ?: rule
        RuleEditor.show(this, latest) { showRules() }
      }
      box.addView(row)
    }
  }

  /** Each control writes straight into the policy; there's no separate Save. */
  private fun setupAdvancedSettings() {
    // Load saved values
    val p = PolicyStore.policy
    vb.seekAlertVolume.progress = p.alertVolumePercent
    vb.textAlertVolume.text = "${p.alertVolumePercent}%"

    vb.seekVolumeDelay.progress = p.restoreDelay
    vb.textVolumeDelay.text = "${p.restoreDelay}s"

    vb.seekRepeatCount.progress = p.repeat
    vb.textRepeatCount.text = "${p.repeat}x"

    vb.seekWakeDuration.progress = p.wakeDuration
    vb.textWakeDuration.text = "${p.wakeDuration}s"

    vb.checkVibrate.setOnCheckedChangeListener(null)
    vb.checkVibrate.isChecked = p.vibrate
    vb.checkVibrate.setOnCheckedChangeListener { _, on -> PolicyStore.update { it.copy(vibrate = on) } }
    vb.checkRestoreVolume.setOnCheckedChangeListener(null)
    vb.checkRestoreVolume.isChecked = p.restoreVolume
    vb.checkRestoreVolume.setOnCheckedChangeListener { _, on -> PolicyStore.update { it.copy(restoreVolume = on) } }
    vb.checkQuietDuringDnd.setOnCheckedChangeListener(null)
    vb.checkQuietDuringDnd.isChecked = p.quietDuringDnd
    vb.checkQuietDuringDnd.setOnCheckedChangeListener { _, on -> PolicyStore.update { it.copy(quietDuringDnd = on) } }

    // Logging settings
    vb.checkEnableLogging.setOnCheckedChangeListener(null)
    vb.checkEnableLogging.isChecked = p.logging
    vb.checkEnableLogging.setOnCheckedChangeListener { _, on -> PolicyStore.update { it.copy(logging = on) } }
    vb.seekLogRetention.progress = p.logRetentionHours
    updateLogRetentionText(p.logRetentionHours)

    // Set up seekbar listeners
    vb.seekAlertVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        vb.textAlertVolume.text = "$progress%"
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) {}
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        PolicyStore.update { it.copy(alertVolumePercent = seekBar!!.progress) }
      }
    })

    vb.seekVolumeDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        vb.textVolumeDelay.text = "${progress}s"
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) {}
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        PolicyStore.update { it.copy(restoreDelay = seekBar!!.progress) }
      }
    })

    vb.seekRepeatCount.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        vb.textRepeatCount.text = "${progress}x"
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) {}
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        PolicyStore.update { it.copy(repeat = seekBar!!.progress) }
      }
    })

    vb.seekWakeDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        vb.textWakeDuration.text = "${progress}s"
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) {}
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        PolicyStore.update { it.copy(wakeDuration = seekBar!!.progress) }
      }
    })

    vb.seekLogRetention.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        updateLogRetentionText(progress)
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) {}
      override fun onStopTrackingTouch(seekBar: SeekBar?) {
        PolicyStore.update { it.copy(logRetentionHours = seekBar!!.progress) }
      }
    })
  }

  private fun updateLogRetentionText(hours: Int) {
    vb.textLogRetention.text = when {
      hours == 0 -> "Off"
      hours <= 24 -> "${hours}h"
      hours <= 168 -> "${hours / 24}d"
      else -> "7d"
    }
  }
}