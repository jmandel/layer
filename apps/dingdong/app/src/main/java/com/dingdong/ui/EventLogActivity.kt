package com.dingdong.ui

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.dingdong.R
import com.dingdong.data.EventLog
import com.dingdong.data.EventLogger
import com.dingdong.databinding.ActivityEventLogBinding
import com.google.android.material.card.MaterialCardView
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

class EventLogActivity : AppCompatActivity() {
    private lateinit var vb: ActivityEventLogBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        vb = ActivityEventLogBinding.inflate(layoutInflater)
        setContentView(vb.root)
        applySafeInsets(vb.root, vb.scroll, dp(24))

        loadEvents()

        vb.btnBack.setOnClickListener { finish() }
        vb.btnClearLog.setOnClickListener {
            EventLogger.clearEvents(this)
            loadEvents()
        }
    }

    private fun loadEvents() {
        val events = EventLogger.getEvents(this)
        vb.logContainer.removeAllViews()
        vb.btnClearLog.isEnabled = events.isNotEmpty()

        if (events.isEmpty()) {
            vb.textNoEvents.visibility = View.VISIBLE
            vb.logContainer.addView(vb.textNoEvents)
        } else {
            vb.textNoEvents.visibility = View.GONE
            events.forEach { vb.logContainer.addView(createEventView(it)) }
        }
    }

    private fun createEventView(event: EventLog): View {
        val card = MaterialCardView(this, null, MaterialR.attr.materialCardViewFilledStyle).apply {
            setCardBackgroundColor(themeColor(MaterialR.attr.colorSurfaceContainer))
            radius = dp(16).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        card.addView(body)

        // When it happened, and whether it was a call or a notification
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(
            styledText(EventLogger.formatTimestamp(event.timestamp), R.style.DingDong_Supporting).apply {
                fontFeatureSettings = "tnum"
            },
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(typeBadge(event.type))
        body.addView(header)

        body.addView(styledText(event.source, R.style.DingDong_Body).apply { setPadding(0, dp(4), 0, 0) })
        if (event.content.isNotEmpty()) body.addView(styledText(event.content, R.style.DingDong_Supporting))
        body.addView(statusRow(event))
        if (event.matchDetails.isNotEmpty()) {
            body.addView(styledText(event.matchDetails, R.style.DingDong_Supporting).apply {
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        return card
    }

    private fun typeBadge(type: String): TextView {
        val call = type == "call"
        val fill = if (call) MaterialR.attr.colorSecondaryContainer else MaterialR.attr.colorSurfaceContainerHighest
        val content = if (call) MaterialR.attr.colorOnSecondaryContainer else MaterialR.attr.colorOnSurfaceVariant
        return styledText(type.replaceFirstChar { it.uppercase() }, R.style.DingDong_Supporting).apply {
            textSize = 12f
            setTextColor(themeColor(content))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(themeColor(fill))
                cornerRadius = dp(100).toFloat()
            }
        }
    }

    /** What DingDong did about the event; only a real alert gets the check and the primary color. */
    private fun statusRow(event: EventLog): View {
        val color = themeColor(when {
            event.triggered -> AppCompatR.attr.colorPrimary
            event.matched -> MaterialR.attr.colorTertiary
            else -> MaterialR.attr.colorOnSurfaceVariant
        })
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            if (event.triggered) {
                addView(statusIcon(R.drawable.pl_check, color, null),
                    LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            }
            addView(styledText(when {
                event.triggered -> "Triggered alert"
                event.matched -> "Matched filters (no alert)"
                else -> "No match"
            }, R.style.DingDong_Supporting).apply { setTextColor(color) })
        }
    }
}
